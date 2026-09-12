package io.legado.app.data.repository

import com.script.ScriptException
import io.legado.app.constant.BookSourceType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.dao.BookSourceCheckRecordDao
import io.legado.app.utils.GSON
import splitties.init.appCtx
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.BookSourceCheckFailure
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckStage
import io.legado.app.domain.gateway.BookSourceCheckState
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.gateway.DownloadCacheSettingsGateway
import io.legado.app.exception.ContentEmptyException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.exception.TocEmptyException
import io.legado.app.help.source.exploreKinds
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import org.mozilla.javascript.WrappedException
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext

class BookSourceCheckRepository(
    private val bookSourceRepository: BookSourceRepository,
    private val settingsGateway: CheckSourceSettingsGateway,
    private val downloadCacheSettingsGateway: DownloadCacheSettingsGateway,
    private val recordDao: BookSourceCheckRecordDao,
) : BookSourceCheckGateway {
    private val _state = MutableStateFlow(BookSourceCheckState())
    override val state = _state.asStateFlow()
    /** 删除指定书源的历史检测结果，不影响其他书源的检测记录。 */
    override suspend fun clearResults(sourceIds: Set<String>) {
        sourceIds.forEach { recordDao.delete(it) }
        _state.update { state -> state.copy(results = state.results - sourceIds) }
    }

    init {
        CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            val records = recordDao.flowAll().first()
            _state.update { state ->
                val persisted = records.associate { record -> record.sourceUrl to record.toDomain() }
                state.copy(results = persisted + state.results)
            }
        }
    }
    /** 按请求批次检测书源；取消时保存已完成结果，并将未完成项标记为取消。 */
    override suspend fun check(sourceIds: Set<String>, keyword: String) {
        if (sourceIds.isEmpty() || _state.value.isRunning) return
        val previousResults = _state.value.results
        _state.value = _state.value.copy(
            isRunning = true,
            total = sourceIds.size,
            completed = 0,
            currentSourceName = "",
            checkedSourceIds = sourceIds,
            // 仅重置本次选中的书源，未选中的结果继续保留。
            results = previousResults + sourceIds.associateWith {
                BookSourceCheckResult(BookSourceCheckStatus.Pending)
            },
        )
        val dispatcher = Executors.newFixedThreadPool(
            downloadCacheSettingsGateway.currentSettings.threadCount.coerceAtLeast(1)
        ).asCoroutineDispatcher()
        var completedNormally = false
        try {
            coroutineScope {
                sourceIds.map { id ->
                    async(dispatcher) {
                        runCatching { checkOne(id, keyword.ifBlank { "我的" }) }
                            .onFailure { error ->
                                coroutineContext.ensureActive()
                                updateResult(
                                    id = id,
                                    name = "",
                                    status = BookSourceCheckStatus.Failed,
                                    failure = BookSourceCheckFailure.CheckFailed,
                                    detail = error.displayMessage(),
                                )
                            }
                    }
                }.awaitAll()
            }
            completedNormally = true
        } finally {
            dispatcher.close()
            val unfinishedStatus = if (completedNormally) {
                BookSourceCheckStatus.Failed
            } else {
                BookSourceCheckStatus.Cancelled
            }
            _state.update { state ->
                val results = state.results.mapValues { (id, result) ->
                    if (id !in sourceIds || result.status.isTerminal) result
                    else BookSourceCheckResult(
                        status = unfinishedStatus,
                        failure = BookSourceCheckFailure.Incomplete
                            .takeIf { completedNormally },
                        stageStatuses = result.stageStatuses,
                    )
                }
                state.copy(
                    isRunning = false,
                    completed = sourceIds.count { results[it]?.status?.isTerminal == true },
                    currentSourceName = "",
                    results = results,
                )
            }
            // 取消时也保存本批次已完成和已取消结果，避免进程重启后状态丢失。
            withContext(NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
                sourceIds.forEach { id ->
                    val source = bookSourceRepository.getBookSource(id)
                    val result = _state.value.results[id]
                    if (source != null && result != null && result.status.isTerminal) {
                        recordDao.upsert(
                            result.toRecord(
                                source = source,
                                keyword = keyword,
                                settingsJson = GSON.toJson(settingsGateway.currentSettings),
                            )
                        )
                    }
                }
            }
        }
    }

    /** 执行单个书源检查，并将每个阶段结果持久化到检查记录。 */
    /** 检测单个书源并持久化阶段状态、最终响应地址和行为指纹。 */
    private suspend fun checkOne(sourceId: String, keyword: String) {
        val effectiveKeyword = keyword.ifBlank { "我的" }
        val settingsFingerprint = GSON.toJson(settingsGateway.currentSettings)
        val source = bookSourceRepository.getBookSource(sourceId)
        if (source == null) {
            updateResult(
                id = sourceId,
                name = "",
                status = BookSourceCheckStatus.Failed,
                failure = BookSourceCheckFailure.SourceMissing,
            )
            return
        }
        val startedAt = System.currentTimeMillis()
        val stageStatuses = mutableMapOf<BookSourceCheckStage, BookSourceCheckStatus>()
        var resolvedUrl: String? = null
        updateResult(
            sourceId,
            source.bookSourceName,
            BookSourceCheckStatus.Running,
        )
        val result = runCatching {
            withTimeout(settingsGateway.currentSettings.timeoutMillis) {
                checkSource(source, effectiveKeyword, stageStatuses) { resolvedUrl = it }
            }
        }
        result.onSuccess {
            source.respondTime = System.currentTimeMillis() - startedAt
        }.onFailure { error ->
            coroutineContext.ensureActive()
            when (error) {
                is TimeoutCancellationException -> source.addGroup(appCtx.getString(io.legado.app.R.string.check_timeout))
                is ScriptException, is WrappedException -> source.addGroup(appCtx.getString(io.legado.app.R.string.js_disabled))
                !is NoStackTraceException -> source.addGroup(appCtx.getString(io.legado.app.R.string.website_disabled))
            }
            source.addErrorComment(error)
            source.respondTime =
                settingsGateway.currentSettings.timeoutMillis + System.currentTimeMillis() - startedAt
        }
        val saveResult = runCatching { bookSourceRepository.updateSources(source) }
        coroutineContext.ensureActive()
        when {
            result.isFailure -> updateResult(
                sourceId,
                source.bookSourceName,
                BookSourceCheckStatus.Failed,
                BookSourceCheckFailure.CheckFailed,
                result.exceptionOrNull().displayMessage(),
                stageStatuses = stageStatuses.toMap(),
                resolvedUrl = resolvedUrl,
                keyword = effectiveKeyword,
                settingsFingerprint = settingsFingerprint,
            )

            saveResult.isFailure -> updateResult(
                sourceId,
                source.bookSourceName,
                BookSourceCheckStatus.Failed,
                BookSourceCheckFailure.SaveFailed,
                saveResult.exceptionOrNull().displayMessage(),
                stageStatuses = stageStatuses.toMap(),
                resolvedUrl = resolvedUrl,
                keyword = effectiveKeyword,
                settingsFingerprint = settingsFingerprint,
            )

            else -> updateResult(
                sourceId,
                source.bookSourceName,
                BookSourceCheckStatus.Succeeded,
                stageStatuses = stageStatuses.toMap(),
                resolvedUrl = resolvedUrl,
                keyword = effectiveKeyword,
                settingsFingerprint = settingsFingerprint,
            )
        }
        val checkedAt = System.currentTimeMillis()
        _state.update { state ->
            state.results[sourceId]?.let { result ->
                state.copy(
                    results = state.results + (sourceId to result.copy(
                        sourceFingerprint = source.behaviorFingerprint(),
                        checkedAt = checkedAt,
                    ))
                )
            } ?: state
        }
        val persisted = _state.value.results[sourceId]
        if (persisted != null) {
            recordDao.upsert(
                persisted.toRecord(
                    source = source,
                    keyword = keyword,
                    settingsJson = GSON.toJson(settingsGateway.currentSettings),
                )
            )
        }
    }

    /** 原子更新单个书源结果和批次进度，保留已有阶段状态与最终地址。 */
    private fun updateResult(
        id: String,
        name: String,
        status: BookSourceCheckStatus,
        failure: BookSourceCheckFailure? = null,
        detail: String? = null,
        stageStatuses: Map<BookSourceCheckStage, BookSourceCheckStatus> = emptyMap(),
        resolvedUrl: String? = null,
        keyword: String? = null,
        settingsFingerprint: String? = null,
    ) {
        _state.update { state ->
            val previous = state.results[id]
            val completed = when {
                previous?.status?.isTerminal == true -> state.completed
                status.isTerminal -> state.completed + 1
                else -> state.completed
            }
            state.copy(
                completed = completed,
                currentSourceName = name.ifBlank { state.currentSourceName },
                results = state.results + (
                    id to BookSourceCheckResult(
                        status = status,
                        failure = failure,
                        detail = detail,
                        stageStatuses = stageStatuses.ifEmpty { previous?.stageStatuses.orEmpty() },
                        resolvedUrl = resolvedUrl ?: previous?.resolvedUrl,
                        keyword = keyword ?: previous?.keyword.orEmpty(),
                        settingsFingerprint = settingsFingerprint ?: previous?.settingsFingerprint.orEmpty(),
                    )
                ),
            )
        }
    }

    /** 运行搜索、发现、详情、目录和正文等检查阶段，复用已有检查记录。 */
    private suspend fun checkSource(
        source: BookSource,
        keyword: String,
        stageStatuses: MutableMap<BookSourceCheckStage, BookSourceCheckStatus>,
        onResolvedUrl: (String) -> Unit,
    ) {
        val settings = settingsGateway.currentSettings
        source.removeInvalidGroups()
        source.removeErrorComment()
        if (settings.checkSearch) {
            val word = source.getCheckKeyword(keyword)
            if (source.searchUrl.isNullOrBlank()) {
                if (source.ruleSearch != null) {
                    stageStatuses[BookSourceCheckStage.Search] = BookSourceCheckStatus.Failed
                }
                source.addGroup(appCtx.getString(io.legado.app.R.string.search_rule_empty))
            } else {
                source.removeGroup(appCtx.getString(io.legado.app.R.string.search_rule_empty))
                val books = try {
                    WebBook.searchBookAwait(source, word, onResponseUrl = onResolvedUrl)
                } catch (error: Throwable) {
                    stageStatuses[BookSourceCheckStage.Search] = BookSourceCheckStatus.Failed
                    throw error
                }
                if (books.isEmpty()) {
                    stageStatuses[BookSourceCheckStage.Search] = BookSourceCheckStatus.Failed
                    source.addGroup(appCtx.getString(io.legado.app.R.string.search_disabled))
                } else {
                    stageStatuses[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
                    source.removeGroup(appCtx.getString(io.legado.app.R.string.search_disabled))
                    checkBook(books.first().toBook(), source, true, stageStatuses, onResolvedUrl)
                }
            }
        }
        if (settings.checkDiscovery && !source.exploreUrl.isNullOrBlank()) {
            val url = source.exploreKinds().firstOrNull { !it.url.isNullOrBlank() }?.url
            if (url.isNullOrBlank()) {
                if (source.ruleExplore != null) {
                    stageStatuses[BookSourceCheckStage.Explore] = BookSourceCheckStatus.Failed
                }
                source.addGroup(appCtx.getString(io.legado.app.R.string.explore_rule_empty))
            } else {
                source.removeGroup(appCtx.getString(io.legado.app.R.string.explore_rule_empty))
                val books = try {
                    WebBook.exploreBookAwait(source, url, onResponseUrl = onResolvedUrl)
                } catch (error: Throwable) {
                    stageStatuses[BookSourceCheckStage.Explore] = BookSourceCheckStatus.Failed
                    throw error
                }
                if (books.isEmpty()) {
                    stageStatuses[BookSourceCheckStage.Explore] = BookSourceCheckStatus.Failed
                    source.addGroup(appCtx.getString(io.legado.app.R.string.explore_disabled))
                } else {
                    stageStatuses[BookSourceCheckStage.Explore] = BookSourceCheckStatus.Succeeded
                    source.removeGroup(appCtx.getString(io.legado.app.R.string.explore_disabled))
                    checkBook(books.first().toBook(), source, false, stageStatuses, onResolvedUrl)
                }
            }
        }
        source.getInvalidGroupNames().takeIf { it.isNotBlank() }
            ?.let { throw NoStackTraceException(it) }
    }

    /** 按检测设置检查详情、目录和正文；阶段结果独立记录，不代表重复关系。 */
    private suspend fun checkBook(
        book: Book,
        source: BookSource,
        searchBook: Boolean,
        stageStatuses: MutableMap<BookSourceCheckStage, BookSourceCheckStatus>,
        onResolvedUrl: (String) -> Unit,
    ) {
        val settings = settingsGateway.currentSettings
        fun operationStage(stage: BookSourceCheckStage) = when (stage) {
            BookSourceCheckStage.Info -> if (searchBook) BookSourceCheckStage.SearchInfo else BookSourceCheckStage.ExploreInfo
            BookSourceCheckStage.Toc -> if (searchBook) BookSourceCheckStage.SearchToc else BookSourceCheckStage.ExploreToc
            BookSourceCheckStage.Content -> if (searchBook) BookSourceCheckStage.SearchContent else BookSourceCheckStage.ExploreContent
            else -> stage
        }
        if (!settings.checkInfo) return
        try {
            if (book.tocUrl.isBlank()) WebBook.getBookInfoAwait(source, book, onResponseUrl = onResolvedUrl)
            stageStatuses[operationStage(BookSourceCheckStage.Info)] = BookSourceCheckStatus.Succeeded
        } catch (error: Throwable) {
            stageStatuses[operationStage(BookSourceCheckStage.Info)] = BookSourceCheckStatus.Failed
            throw error
        }
        if (!settings.checkCategory || source.bookSourceType == BookSourceType.file) return
        val type = appCtx.getString(
            if (searchBook) io.legado.app.R.string.book_source_check_search_label
            else io.legado.app.R.string.book_source_check_explore_label,
        )
        val toc = try {
            WebBook.getChapterListAwait(source, book, onResponseUrl = onResolvedUrl).getOrThrow().asSequence()
                .filter { !(it.isVolume && it.url.startsWith(it.title)) }.take(2).toList()
        } catch (error: Throwable) {
            stageStatuses[operationStage(BookSourceCheckStage.Toc)] = BookSourceCheckStatus.Failed
            if (error is TocEmptyException) {
                source.addGroup(appCtx.getString(io.legado.app.R.string.toc_disabled_format, type))
                return
            }
            throw error
        }
        if (toc.isEmpty()) {
            stageStatuses[operationStage(BookSourceCheckStage.Toc)] = BookSourceCheckStatus.Failed
            source.addGroup(appCtx.getString(io.legado.app.R.string.toc_disabled_format, type))
            return
        }
        stageStatuses[operationStage(BookSourceCheckStage.Toc)] = BookSourceCheckStatus.Succeeded
        source.removeGroup(appCtx.getString(io.legado.app.R.string.toc_disabled_format, type))
        if (!settings.checkContent) return
        try {
            val nextUrl = toc.getOrNull(1)?.url ?: toc.first().url
            WebBook.getContentAwait(source, book, toc.first(), nextUrl, false, onResolvedUrl)
            stageStatuses[operationStage(BookSourceCheckStage.Content)] = BookSourceCheckStatus.Succeeded
            source.removeGroup(appCtx.getString(io.legado.app.R.string.content_disabled_format, type))
        } catch (error: Throwable) {
            stageStatuses[operationStage(BookSourceCheckStage.Content)] = BookSourceCheckStatus.Failed
            if (error is ContentEmptyException) {
                source.addGroup(appCtx.getString(io.legado.app.R.string.content_disabled_format, type))
                return
            }
            throw error
        }
    }
}

private fun Throwable?.displayMessage(): String? =
    this?.localizedMessage?.takeIf { it.isNotBlank() }
        ?: this?.javaClass?.simpleName?.takeIf { it.isNotBlank() }
