package io.legado.app.data.repository

import com.script.ScriptException
import io.legado.app.constant.BookSourceType
import io.legado.app.data.dao.BookSourceCheckRecordDao
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.BookSourceCheckFailure
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckState
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.usecase.BookSourceCheckStage
import io.legado.app.domain.usecase.behaviorFingerprint
import io.legado.app.exception.ContentEmptyException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.exception.TocEmptyException
import io.legado.app.help.source.exploreKinds
import io.legado.app.help.source.SourceCheckMode
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.mozilla.javascript.WrappedException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

internal typealias BookSourceCheckExecutor = suspend (
    source: BookSource,
    keyword: String,
    settings: CheckSourceSettings,
    stageStatuses: MutableMap<BookSourceCheckStage, BookSourceCheckStatus>,
    onResolvedUrl: (String) -> Unit,
) -> Unit

class BookSourceCheckRepository(
    private val bookSourceRepository: BookSourceRepository,
    private val settingsGateway: CheckSourceSettingsGateway,
    private val recordDao: BookSourceCheckRecordDao,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    restoreScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    observeSourceChanges: Boolean = true,
    private val governancePreferences: BookSourceGovernancePreferencesRepository? = null,
    private val sourceChecker: BookSourceCheckExecutor? = null,
) : BookSourceCheckGateway {
    private val _state = MutableStateFlow(BookSourceCheckState())
    override val state = _state.asStateFlow()
    private val activeChecks = ConcurrentHashMap<String, Job>()
    private val removedDuringCheck = ConcurrentHashMap.newKeySet<String>()
    private val isChecking = AtomicBoolean(false)
    private val stateGeneration = AtomicLong(0L)

    private val restoreJob = restoreScope.launch {
        val records = withContext(ioDispatcher) { recordDao.getAll() }
        if (records.isEmpty()) return@launch
        val sourcesByUrl = loadSourcesByUrl(records.map { it.sourceUrl })
        val restored = buildMap {
            records.forEach { record ->
                val source = sourcesByUrl[record.sourceUrl] ?: return@forEach
                put(record.sourceUrl, resolveEffectiveCheckResult(record.toGatewayResult(), source))
            }
        }
        if (restored.isNotEmpty()) {
            _state.update { state ->
                state.copy(results = restored + state.results)
            }
        }
    }

    init {
        if (observeSourceChanges) {
            restoreScope.launch {
                restoreJob.join()
                bookSourceRepository.flowAll()
                    .conflate()
                    .collect {
                        if (!_state.value.isRunning && _state.value.results.isNotEmpty()) {
                            refreshExpiration()
                        }
                    }
            }
        }
    }

    override suspend fun clearResults(sourceIds: Set<String>) {
        if (sourceIds.isEmpty()) return
        if (isChecking.get()) {
            removedDuringCheck.addAll(sourceIds)
            val caller = coroutineContext.job
            sourceIds.forEach { id -> activeChecks[id]?.takeUnless { it === caller }?.cancel() }
        }
        restoreJob.join()
        stateGeneration.incrementAndGet()
        withContext(ioDispatcher) {
            sourceIds.chunked(500).forEach { batch ->
                recordDao.deleteByUrls(batch)
            }
        }
        _state.update { state ->
            state.copy(
                results = state.results - sourceIds,
                checkedSourceIds = state.checkedSourceIds - sourceIds,
                total = (state.checkedSourceIds - sourceIds).size,
                completed = state.completed - sourceIds.count {
                    it in state.checkedSourceIds && state.results[it]?.status?.isTerminal == true
                },
            )
        }
        governancePreferences?.removePendingSources(sourceIds)
    }

    override suspend fun refreshExpiration(sourceIds: Set<String>) {
        restoreJob.join()
        if (isChecking.get()) return
        val observedGen = stateGeneration.get()
        val records = withContext(ioDispatcher) {
            if (sourceIds.isEmpty()) {
                recordDao.getAll()
            } else {
                sourceIds.mapNotNull { recordDao.get(it) }
            }
        }
        val targetUrls = if (sourceIds.isEmpty()) {
            records.map { it.sourceUrl }
        } else {
            sourceIds.toList()
        }
        val sourcesByUrl = loadSourcesByUrl(targetUrls)
        val resolvedByUrl = buildMap {
            records.forEach { record ->
                val source = sourcesByUrl[record.sourceUrl] ?: return@forEach
                put(record.sourceUrl, resolveEffectiveCheckResult(record.toGatewayResult(), source))
            }
        }
        _state.update { state ->
            if (isChecking.get() || stateGeneration.get() != observedGen) {
                return@update state
            }
            val updated = if (sourceIds.isEmpty()) {
                buildMap {
                    resolvedByUrl.forEach { (url, resolved) ->
                        val live = state.results[url]
                        put(url, if (live != null && !live.status.isTerminal) live else resolved)
                    }
                    state.results.forEach { (url, live) ->
                        if (!live.status.isTerminal && url !in this) {
                            put(url, live)
                        }
                    }
                }
            } else {
                state.results.toMutableMap().apply {
                    sourceIds.forEach { id ->
                        val live = this[id]
                        if (live != null && !live.status.isTerminal) return@forEach
                        val resolved = resolvedByUrl[id]
                        if (resolved != null) {
                            put(id, resolved)
                        } else {
                            remove(id)
                        }
                    }
                }
            }
            state.copy(results = updated)
        }
    }

    override suspend fun check(
        sourceIds: Set<String>,
        keyword: String,
        settingsOverride: CheckSourceSettings?,
    ) {
        if (sourceIds.isEmpty() || !isChecking.compareAndSet(false, true)) return
        try {
            removedDuringCheck.clear()
            restoreJob.join()
            val settings = (settingsOverride ?: settingsGateway.currentSettings).normalized()
            val effectiveKeyword = keyword.ifBlank { DEFAULT_CHECK_KEYWORD }
            val settingsFingerprint = settings.toSettingsFingerprint()
            stateGeneration.incrementAndGet()
            _state.update { state ->
                state.copy(
                    isRunning = true,
                    total = sourceIds.size,
                    completed = 0,
                    currentSourceName = "",
                    checkedSourceIds = sourceIds,
                    results = state.results + sourceIds.associateWith {
                        BookSourceCheckResult(BookSourceCheckStatus.Pending)
                    },
                )
            }
            val dispatcher = Executors.newFixedThreadPool(settings.threadCount)
                .asCoroutineDispatcher()
            var completedNormally = false
            try {
                coroutineScope {
                    sourceIds.map { id ->
                        launch(dispatcher) {
                            val task = coroutineContext.job
                            activeChecks[id] = task
                            task.invokeOnCompletion { activeChecks.remove(id, task) }
                            if (id in removedDuringCheck) return@launch
                            runCatching {
                                checkOne(
                                    sourceId = id,
                                    keyword = effectiveKeyword,
                                    settings = settings,
                                    settingsFingerprint = settingsFingerprint,
                                )
                            }.onFailure { error ->
                                coroutineContext.ensureActive()
                                val checkedAt = System.currentTimeMillis()
                                updateResult(
                                    id = id,
                                    name = "",
                                    status = BookSourceCheckStatus.Failed,
                                    failure = BookSourceCheckFailure.CheckFailed,
                                    detail = error.displayMessage(),
                                    keyword = effectiveKeyword,
                                    settingsFingerprint = settingsFingerprint,
                                    checkedAt = checkedAt,
                                )
                                withContext(NonCancellable + ioDispatcher) {
                                    val source = bookSourceRepository.getBookSource(id) ?: return@withContext
                                    val persisted = _state.value.results[id] ?: return@withContext
                                    recordDao.saveCurrent(
                                        persisted.toRecord(
                                            source = source,
                                            keyword = effectiveKeyword,
                                            settingsJson = settingsFingerprint,
                                        )
                                    )
                                }
                            }
                        }
                    }.joinAll()
                }
                completedNormally = true
            } finally {
                dispatcher.close()
                val unfinishedStatus = if (completedNormally) {
                    BookSourceCheckStatus.Failed
                } else {
                    BookSourceCheckStatus.Cancelled
                }
                val finishedAt = System.currentTimeMillis()
                val newlyFinalizedIds = mutableSetOf<String>()
                stateGeneration.incrementAndGet()
                _state.update { state ->
                    newlyFinalizedIds.clear()
                    val results = state.results.mapValues { (id, result) ->
                        if (id !in sourceIds || result.status.isTerminal) {
                            result
                        } else {
                            newlyFinalizedIds += id
                            result.copy(
                                status = unfinishedStatus,
                                failure = BookSourceCheckFailure.Incomplete
                                    .takeIf { completedNormally },
                                keyword = effectiveKeyword,
                                settingsFingerprint = settingsFingerprint,
                                checkedAt = finishedAt,
                            )
                        }
                    }
                    state.copy(
                        isRunning = false,
                        completed = sourceIds.count { results[it]?.status?.isTerminal == true },
                        currentSourceName = "",
                        results = results,
                    )
                }
                if (newlyFinalizedIds.isNotEmpty()) {
                    withContext(NonCancellable + ioDispatcher) {
                        val sourcesByUrl = loadSourcesByUrl(newlyFinalizedIds.toList())
                        val recordsToUpsert = newlyFinalizedIds.mapNotNull { id ->
                            val source = sourcesByUrl[id] ?: return@mapNotNull null
                            val result = _state.value.results[id] ?: return@mapNotNull null
                            if (!result.status.isTerminal) return@mapNotNull null
                            result.toRecord(
                                source = source,
                                keyword = effectiveKeyword,
                                settingsJson = settingsFingerprint,
                            )
                        }
                        if (recordsToUpsert.isNotEmpty()) {
                            recordsToUpsert.forEach { recordDao.saveCurrent(it) }
                        }
                    }
                }
            }
        } finally {
            isChecking.set(false)
            withContext(NonCancellable + ioDispatcher) {
                refreshExpiration(sourceIds)
            }
        }
    }

    private suspend fun loadSourcesByUrl(urls: List<String>): Map<String, BookSource> {
        val distinct = urls.distinct()
        if (distinct.isEmpty()) return emptyMap()
        return if (distinct.size <= DIRECT_SOURCE_LOOKUP_THRESHOLD) {
            distinct.mapNotNull { url ->
                bookSourceRepository.getBookSource(url)?.let { url to it }
            }.toMap()
        } else {
            bookSourceRepository.getAll().associateBy { it.bookSourceUrl }
        }
    }

    private suspend fun checkOne(
        sourceId: String,
        keyword: String,
        settings: CheckSourceSettings,
        settingsFingerprint: String,
    ) {
        val source = bookSourceRepository.getBookSource(sourceId)
        if (source == null) {
            updateResult(
                id = sourceId,
                name = "",
                status = BookSourceCheckStatus.Failed,
                failure = BookSourceCheckFailure.SourceMissing,
                keyword = keyword,
                settingsFingerprint = settingsFingerprint,
                checkedAt = System.currentTimeMillis(),
            )
            return
        }
        val initialFingerprint = source.behaviorFingerprint()
        val initialGroup = source.bookSourceGroup
        val initialComment = source.bookSourceComment
        val startedAt = System.currentTimeMillis()
        val stageStatuses = ConcurrentHashMap<BookSourceCheckStage, BookSourceCheckStatus>()
        val resolvedUrlRef = AtomicReference<String?>(null)
        updateResult(
            id = sourceId,
            name = source.bookSourceName,
            status = BookSourceCheckStatus.Running,
            keyword = keyword,
            settingsFingerprint = settingsFingerprint,
        )
        val result = runCatching {
            withTimeout(settings.timeoutMillis) {
                val executor = sourceChecker
                if (executor != null) {
                    executor(source, keyword, settings, stageStatuses) { url ->
                        if (url.isNotBlank()) resolvedUrlRef.compareAndSet(null, url)
                    }
                } else {
                    withContext(SourceCheckMode) {
                        checkSource(source, keyword, settings, stageStatuses) { url ->
                            if (url.isNotBlank()) resolvedUrlRef.set(url)
                        }
                    }
                }
            }
        }
        result.onSuccess {
            source.respondTime = System.currentTimeMillis() - startedAt
        }.onFailure { error ->
            coroutineContext.ensureActive()
            checkFailureGroup(error)?.let { source.addGroupSafe(it) }
            if (settings.writeSourceComment) source.addErrorComment(error)
            source.respondTime = settings.timeoutMillis + System.currentTimeMillis() - startedAt
        }
        val current = bookSourceRepository.getBookSource(sourceId)
        if (sourceId in removedDuringCheck || current == null) {
            clearResults(setOf(sourceId))
            return
        }
        if (current.behaviorFingerprint() != initialFingerprint) {
            updateResult(sourceId, current.bookSourceName, BookSourceCheckStatus.Expired)
            return
        }
        val saveResult = runCatching {
            bookSourceRepository.updateCheckResult(source, initialGroup, initialComment)
        }
        coroutineContext.ensureActive()
        val checkedAt = System.currentTimeMillis()
        val fingerprint = initialFingerprint
        val stageSnapshot = stageStatuses.toMap()
        val resolvedUrl = resolvedUrlRef.get()
        when {
            result.isFailure -> updateResult(
                id = sourceId,
                name = source.bookSourceName,
                status = BookSourceCheckStatus.Failed,
                failure = BookSourceCheckFailure.CheckFailed,
                detail = result.exceptionOrNull().displayMessage(),
                stageStatuses = stageSnapshot,
                sourceFingerprint = fingerprint,
                resolvedUrl = resolvedUrl,
                keyword = keyword,
                settingsFingerprint = settingsFingerprint,
                checkedAt = checkedAt,
            )

            saveResult.isFailure -> updateResult(
                id = sourceId,
                name = source.bookSourceName,
                status = BookSourceCheckStatus.Failed,
                failure = BookSourceCheckFailure.SaveFailed,
                detail = saveResult.exceptionOrNull().displayMessage(),
                stageStatuses = stageSnapshot,
                sourceFingerprint = fingerprint,
                resolvedUrl = resolvedUrl,
                keyword = keyword,
                settingsFingerprint = settingsFingerprint,
                checkedAt = checkedAt,
            )

            else -> updateResult(
                id = sourceId,
                name = source.bookSourceName,
                status = BookSourceCheckStatus.Succeeded,
                stageStatuses = stageSnapshot,
                sourceFingerprint = fingerprint,
                resolvedUrl = resolvedUrl,
                keyword = keyword,
                settingsFingerprint = settingsFingerprint,
                checkedAt = checkedAt,
            )
        }
        val persisted = _state.value.results[sourceId]
        if (persisted != null && persisted.status.isTerminal) {
            withContext(NonCancellable + ioDispatcher) {
                recordDao.saveCurrent(
                    persisted.toRecord(
                        source = source,
                        keyword = keyword,
                        settingsJson = settingsFingerprint,
                    )
                )
            }
        }
    }

    private fun updateResult(
        id: String,
        name: String,
        status: BookSourceCheckStatus,
        failure: BookSourceCheckFailure? = null,
        detail: String? = null,
        stageStatuses: Map<BookSourceCheckStage, BookSourceCheckStatus> = emptyMap(),
        sourceFingerprint: String? = null,
        resolvedUrl: String? = null,
        keyword: String? = null,
        settingsFingerprint: String? = null,
        checkedAt: Long? = null,
    ) {
        stateGeneration.incrementAndGet()
        _state.update { state ->
            if (id in removedDuringCheck) return@update state
            val previous = state.results[id]
            val completed = when {
                previous?.status?.isTerminal == true -> state.completed
                status.isTerminal -> state.completed + 1
                else -> state.completed
            }
            state.copy(
                completed = completed,
                currentSourceName = if (status.isTerminal) name.ifBlank { state.currentSourceName } else state.currentSourceName,
                results = state.results + (
                    id to BookSourceCheckResult(
                        status = status,
                        failure = failure,
                        detail = detail,
                        stageStatuses = stageStatuses.ifEmpty { previous?.stageStatuses.orEmpty() },
                        sourceFingerprint = sourceFingerprint ?: previous?.sourceFingerprint,
                        resolvedUrl = resolvedUrl ?: previous?.resolvedUrl,
                        keyword = keyword ?: previous?.keyword.orEmpty(),
                        settingsFingerprint = settingsFingerprint
                            ?: previous?.settingsFingerprint.orEmpty(),
                        checkedAt = checkedAt ?: previous?.checkedAt ?: 0L,
                    )
                    ),
            )
        }
    }

    private suspend fun checkSource(
        source: BookSource,
        keyword: String,
        settings: CheckSourceSettings,
        stageStatuses: MutableMap<BookSourceCheckStage, BookSourceCheckStatus>,
        onResolvedUrl: (String) -> Unit,
    ) {
        source.updateGroups { removeInvalidGroups() }
        if (settings.writeSourceComment) source.updateGroups { removeErrorComment() }
        if (settings.checkDomain) checkDomainReachable(source)
        if (settings.quickMode) {
            checkBranchesConcurrently(source, keyword, settings, stageStatuses, onResolvedUrl)
        } else {
            checkSearchBranch(source, keyword, settings, stageStatuses, onResolvedUrl)
            checkDiscoveryBranch(source, settings, stageStatuses)
        }
        source.getInvalidGroupNames().takeIf { it.isNotBlank() }
            ?.let { throw NoStackTraceException(it) }
    }

    /**
     * 快速模式：搜索与发现并发执行，任一分支失败即整体判失败。
     */
    private suspend fun checkBranchesConcurrently(
        source: BookSource,
        keyword: String,
        settings: CheckSourceSettings,
        stageStatuses: MutableMap<BookSourceCheckStage, BookSourceCheckStatus>,
        onResolvedUrl: (String) -> Unit,
    ) = supervisorScope {
        listOf(
            async {
                runCatching {
                    checkSearchBranch(source, keyword, settings, stageStatuses, onResolvedUrl)
                }
            },
            async {
                runCatching {
                    checkDiscoveryBranch(source, settings, stageStatuses)
                }
            },
        ).awaitAll().firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
    }

    /**
     * 校验源地址端口连通性，避免对已下线的域名跑完整规则。
     */
    private suspend fun checkDomainReachable(source: BookSource) {
        val domain = source.bookSourceUrl
        if (!domain.startsWith("http", ignoreCase = true)) {
            throw NoStackTraceException("源地址不是http链接")
        }
        if (isDomainReachable(domain)) {
            source.removeGroupSafe(GROUP_DOMAIN_INVALID)
        } else {
            source.addGroupSafe(GROUP_DOMAIN_INVALID)
            throw NoStackTraceException("源地址不可访问")
        }
    }

    private suspend fun isDomainReachable(domain: String): Boolean {
        val reachable = runCatching {
            withTimeout(DOMAIN_PROBE_TIMEOUT_MILLIS) {
                val uri = URI(domain.substringBefore("#"))
                val host = uri.host ?: return@withTimeout false
                val port = resolveProbePort(uri.scheme, uri.port)
                Socket().use { socket ->
                    socket.connect(
                        InetSocketAddress(host, port),
                        DOMAIN_PROBE_CONNECT_TIMEOUT_MILLIS,
                    )
                    true
                }
            }
        }.getOrDefault(false)
        // 取消时不能把源判成域名失效
        coroutineContext.ensureActive()
        return reachable
    }

    private suspend fun checkSearchBranch(
        source: BookSource,
        keyword: String,
        settings: CheckSourceSettings,
        stageStatuses: MutableMap<BookSourceCheckStage, BookSourceCheckStatus>,
        onResolvedUrl: (String) -> Unit,
    ) {
        if (!settings.checkSearch) return
        val word = source.getCheckKeyword(keyword)
        if (source.searchUrl.isNullOrBlank()) {
            if (source.ruleSearch != null) {
                stageStatuses[BookSourceCheckStage.Search] = BookSourceCheckStatus.Failed
            }
            source.addGroupSafe(GROUP_SEARCH_URL_EMPTY)
            return
        }
        source.removeGroupSafe(GROUP_SEARCH_URL_EMPTY)
        // 拿到第一条就停：批量校验只需要判定可用性，不必解析整页结果
        val books = try {
            WebBook.searchBookAwait(
                bookSource = source,
                key = word,
                shouldBreak = { it > 0 },
                onResponseUrl = onResolvedUrl,
            )
        } catch (error: Throwable) {
            stageStatuses[BookSourceCheckStage.Search] = BookSourceCheckStatus.Failed
            throw error
        }
        if (books.isEmpty()) {
            stageStatuses[BookSourceCheckStage.Search] = BookSourceCheckStatus.Failed
            source.addGroupSafe(GROUP_SEARCH_INVALID)
            return
        }
        stageStatuses[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
        source.removeGroupSafe(GROUP_SEARCH_INVALID)
        checkBook(books.first().toBook(), source, true, settings, stageStatuses)
    }

    private suspend fun checkDiscoveryBranch(
        source: BookSource,
        settings: CheckSourceSettings,
        stageStatuses: MutableMap<BookSourceCheckStage, BookSourceCheckStatus>,
    ) {
        if (!settings.checkDiscovery || source.exploreUrl.isNullOrBlank()) return
        val url = source.exploreKinds().firstOrNull { !it.url.isNullOrBlank() }?.url
        if (url.isNullOrBlank()) {
            if (source.ruleExplore != null) {
                stageStatuses[BookSourceCheckStage.Explore] = BookSourceCheckStatus.Failed
            }
            source.addGroupSafe(GROUP_DISCOVERY_URL_EMPTY)
            return
        }
        source.removeGroupSafe(GROUP_DISCOVERY_URL_EMPTY)
        val books = try {
            WebBook.exploreBookAwait(
                bookSource = source,
                url = url,
                shouldBreak = { it > 0 },
            )
        } catch (error: Throwable) {
            stageStatuses[BookSourceCheckStage.Explore] = BookSourceCheckStatus.Failed
            throw error
        }
        if (books.isEmpty()) {
            stageStatuses[BookSourceCheckStage.Explore] = BookSourceCheckStatus.Failed
            source.addGroupSafe(GROUP_DISCOVERY_INVALID)
            return
        }
        stageStatuses[BookSourceCheckStage.Explore] = BookSourceCheckStatus.Succeeded
        source.removeGroupSafe(GROUP_DISCOVERY_INVALID)
        checkBook(books.first().toBook(), source, false, settings, stageStatuses)
    }

    private suspend fun checkBook(
        book: Book,
        source: BookSource,
        searchBook: Boolean,
        settings: CheckSourceSettings,
        stageStatuses: MutableMap<BookSourceCheckStage, BookSourceCheckStatus>,
    ) {
        fun operationStage(stage: BookSourceCheckStage): BookSourceCheckStage = when (stage) {
            BookSourceCheckStage.Info -> if (searchBook) BookSourceCheckStage.SearchInfo else BookSourceCheckStage.ExploreInfo
            BookSourceCheckStage.Toc -> if (searchBook) BookSourceCheckStage.SearchToc else BookSourceCheckStage.ExploreToc
            BookSourceCheckStage.Content -> if (searchBook) BookSourceCheckStage.SearchContent else BookSourceCheckStage.ExploreContent
            else -> stage
        }

        val type = if (searchBook) TYPE_SEARCH else TYPE_DISCOVERY
        runCatching {
            if (!settings.checkInfo) return
            try {
                if (book.tocUrl.isBlank()) {
                    WebBook.getBookInfoAwait(source, book)
                }
                stageStatuses[operationStage(BookSourceCheckStage.Info)] =
                    BookSourceCheckStatus.Succeeded
            } catch (error: Throwable) {
                stageStatuses[operationStage(BookSourceCheckStage.Info)] =
                    BookSourceCheckStatus.Failed
                throw error
            }
            if (!settings.checkCategory || source.bookSourceType == BookSourceType.file) return
            val toc = try {
                WebBook.getChapterListAwait(source, book)
                    .getOrThrow()
                    .asSequence()
                    .filter { !(it.isVolume && it.url.startsWith(it.title)) }
                    .take(2)
                    .toList()
            } catch (error: Throwable) {
                stageStatuses[operationStage(BookSourceCheckStage.Toc)] =
                    BookSourceCheckStatus.Failed
                throw error
            }
            if (toc.isEmpty()) {
                stageStatuses[operationStage(BookSourceCheckStage.Toc)] =
                    BookSourceCheckStatus.Failed
                source.addGroupSafe("${type}目录失效")
                return
            }
            stageStatuses[operationStage(BookSourceCheckStage.Toc)] =
                BookSourceCheckStatus.Succeeded
            val nextUrl = toc.getOrNull(1)?.url ?: toc.first().url
            if (settings.checkContent) {
                try {
                    WebBook.getContentAwait(
                        bookSource = source,
                        book = book,
                        bookChapter = toc.first(),
                        nextChapterUrl = nextUrl,
                        needSave = false,
                    )
                    stageStatuses[operationStage(BookSourceCheckStage.Content)] =
                        BookSourceCheckStatus.Succeeded
                } catch (error: Throwable) {
                    stageStatuses[operationStage(BookSourceCheckStage.Content)] =
                        BookSourceCheckStatus.Failed
                    throw error
                }
            }
        }.onFailure { error ->
            bookFailureGroup(type, error)?.let { source.addGroupSafe(it) } ?: throw error
        }.onSuccess {
            source.removeGroupSafe("${type}目录失效")
            source.removeGroupSafe("${type}正文失效")
        }
    }

    /**
     * 快速模式下两个分支并发改写同一个源的分组与注释，字符串字段的读改写必须串行。
     */
    private inline fun BookSource.updateGroups(block: BookSource.() -> Unit) {
        synchronized(this) { block() }
    }

    private fun BookSource.addGroupSafe(group: String) {
        updateGroups { addGroup(group) }
    }

    private fun BookSource.removeGroupSafe(group: String) {
        updateGroups { removeGroup(group) }
    }
}

internal const val DEFAULT_CHECK_KEYWORD = "我的"
internal const val TYPE_SEARCH = "搜索"
internal const val TYPE_DISCOVERY = "发现"
internal const val GROUP_TIMEOUT = "校验超时"
internal const val GROUP_JS_INVALID = "js失效"
internal const val GROUP_SITE_INVALID = "网站失效"
internal const val GROUP_DOMAIN_INVALID = "域名失效"
internal const val GROUP_SEARCH_INVALID = "${TYPE_SEARCH}失效"
internal const val GROUP_DISCOVERY_INVALID = "${TYPE_DISCOVERY}失效"
internal const val GROUP_SEARCH_URL_EMPTY = "${TYPE_SEARCH}链接规则为空"
internal const val GROUP_DISCOVERY_URL_EMPTY = "${TYPE_DISCOVERY}规则为空"

private const val DIRECT_SOURCE_LOOKUP_THRESHOLD = 32
private const val DOMAIN_PROBE_TIMEOUT_MILLIS = 2_000L
private const val DOMAIN_PROBE_CONNECT_TIMEOUT_MILLIS = 1_600

/**
 * 域名探测端口：显式端口优先，否则按 scheme 取默认端口。
 * 必须识别 https，否则 443-only 的站点会被误判成「域名失效」。
 */
internal fun resolveProbePort(scheme: String?, port: Int): Int =
    port.takeIf { it > 0 } ?: if (scheme.equals("https", ignoreCase = true)) 443 else 80

/**
 * 单个书源校验失败后的分组判定。`null` 表示不额外标记分组
 * （`NoStackTraceException` 已经携带具体失效分组）。
 */
internal fun checkFailureGroup(error: Throwable): String? = when (val cause = error.unwrapRhino()) {
    is TimeoutCancellationException -> GROUP_TIMEOUT
    is NoStackTraceException -> null
    is ScriptException, is WrappedException -> GROUP_JS_INVALID
    else -> GROUP_SITE_INVALID
}

/**
 * Rhino 会把 JS 里抛出的 Java 异常再包一层 [WrappedException]（[ScriptException] 还可能再包一层）。
 * 只还原明确的业务信号，避免普通 JS 运行错误或网络异常被改判；否则校验时跳过人工验证等
 * [NoStackTraceException] 会被误标成「js失效」。
 */
private fun Throwable.unwrapRhino(): Throwable {
    if (this !is WrappedException && this !is ScriptException) return this
    val wrapped = when (this) {
        is WrappedException -> this
        is ScriptException -> cause as? WrappedException
        else -> null
    } ?: return this
    val inner = wrapped.wrappedException
    return if (inner is NoStackTraceException || inner is TimeoutCancellationException) inner else this
}

/**
 * 详情/目录/正文校验失败后的分组判定。`null` 表示向上抛出，交给外层归类。
 */
internal fun bookFailureGroup(type: String, error: Throwable): String? = when (error) {
    is ContentEmptyException -> "${type}正文失效"
    is TocEmptyException -> "${type}目录失效"
    else -> null
}

private fun Throwable?.displayMessage(): String? =
    this?.localizedMessage?.takeIf { it.isNotBlank() }
        ?: this?.javaClass?.simpleName?.takeIf { it.isNotBlank() }
