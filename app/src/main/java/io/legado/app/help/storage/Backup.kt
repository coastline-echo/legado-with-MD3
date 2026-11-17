package io.legado.app.help.storage

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.repository.HttpTtsRepository
import io.legado.app.domain.gateway.BackupSettingsGateway
import io.legado.app.domain.gateway.BookshelfSettingsGateway
import io.legado.app.domain.gateway.MangaSettingsGateway
import io.legado.app.domain.gateway.ReadStyleGateway
import io.legado.app.domain.gateway.ThemeSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.BackupSensitiveCategory
import io.legado.app.domain.model.BackupRestoreStage
import io.legado.app.domain.model.BackupRestoreOutcome
import io.legado.app.domain.model.BackupRestoreResult
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDav
import io.legado.app.help.DirectLinkUpload
import io.legado.app.help.book.isLocal
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ThemeConfigStore
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.model.BookCover
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.LogUtils
import io.legado.app.utils.createFolderIfNotExist
import io.legado.app.utils.externalFiles
import io.legado.app.utils.getFile
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.normalizeFileName
import io.legado.app.utils.openOutputStream
import io.legado.app.utils.outputStream
import io.legado.app.utils.writeToOutputStream
import io.legado.app.BuildConfig
import io.legado.app.R
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import splitties.init.appCtx
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.BufferedInputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 备份
 */
object Backup {

/** 提供用户可读的敏感项目名称，严禁返回密码、Cookie、Token 等原文。 */
    fun sensitiveItemIdentifiers(category: BackupSensitiveCategory): List<String> = when (category) {
        BackupSensitiveCategory.SERVER_CREDENTIALS -> appDb.serverDao.all.map { "服务器 #${it.id}" }
        BackupSensitiveCategory.BOOK_SOURCE_AUTH -> appDb.bookSourceDao.all
            .filter { !it.loginUrl.isNullOrBlank() || !it.loginUi.isNullOrBlank() || !it.loginCheckJs.isNullOrBlank() }
            .map { "书源 #${it.bookSourceUrl} (${it.bookSourceName.ifBlank { "无名" }})" }
        BackupSensitiveCategory.REQUEST_HEADERS -> appDb.bookSourceDao.all
            .filter { !it.header.isNullOrBlank() }
            .map { "书源 #${it.bookSourceUrl} (${it.bookSourceName.ifBlank { "无名" }})" }
        BackupSensitiveCategory.RSS_AUTH -> appDb.rssSourceDao.all.map { "RSS #${it.sourceUrl} (${it.sourceName.ifBlank { it.sourceUrl }})" }
        BackupSensitiveCategory.TTS_API_KEYS -> appDb.httpTTSDao.all.map { "HTTP TTS #${it.id}" }
        BackupSensitiveCategory.WEBDAV_CREDENTIALS -> listOf("WebDAV 登录凭据")
        BackupSensitiveCategory.DIRECT_LINK_CREDENTIALS -> listOf("直链上传规则中的凭据")
        BackupSensitiveCategory.OTHER -> emptyList()
    }

    private val readStyleGateway: ReadStyleGateway
        get() = GlobalContext.get().get()

    private val backupSettingsGateway: BackupSettingsGateway
        get() = GlobalContext.get().get()

    private val themeSettingsGateway: ThemeSettingsGateway
        get() = GlobalContext.get().get()

    val backupPath: String by lazy {
        appCtx.filesDir.getFile("backup").createFolderIfNotExist().absolutePath
    }
    val zipFilePath = "${appCtx.externalFiles.absolutePath}${File.separator}tmp_backup.zip"

    private const val TAG = "Backup"

    /** 备份完整性报告中必须关注的应用壳和导航键。 */
    private val requiredConfigKeys = setOf(
        PreferKey.mainNavigationOrder,
        PreferKey.showBottomView,
        PreferKey.navExtended,
        PreferKey.navIconHome,
        PreferKey.navIconBookshelf,
        PreferKey.navIconExplore,
        PreferKey.navIconRss,
        PreferKey.navIconMy,
        // 主题、书架和阅读器关键设置
        PreferKey.appTheme,
        PreferKey.themeMode,
        PreferKey.bookshelfLayout,
        PreferKey.bookshelfSort,
        PreferKey.readStyleSelect,
        PreferKey.comicStyleSelect,
        // 该键来自 ReadSettings DataStore，必须和 AppConfigStore 键一样纳入完整性检查。
        PreferKey.textSelectMenuConfig,
        // 网络、TTS 与服务关键设置
        PreferKey.webService,
        PreferKey.webPort,
        PreferKey.ttsEngine,
        PreferKey.ttsSpeechRate,
        PreferKey.webDavUrl,
        PreferKey.webDavDir,
    )

    /** 运行时有稳定默认值但未必落盘的配置；不应在清单中误报为“未设置”。 */
    private val defaultConfigKeys = setOf(
        PreferKey.webDavUrl,
        PreferKey.webDavDir,
    )

    private val backupFileNames by lazy {
        arrayOf(
            "bookshelf.json",
            "bookmark.json",
            "bookMarking.json",
            "bookGroup.json",
            "bookSource.json",
            "bookSourceSensitive.json",
            "rssSources.json",
            "rssSourcesSensitive.json",
            "rssStar.json",
            "replaceRule.json",
            "readRecord.json",
            "readRecordDetail.json",
            "readRecordSession.json",
            "searchHistory.json",
            "sourceSub.json",
            "txtTocRule.json",
            "httpTTS.json",
            "httpTTSSensitive.json",
            "httpTtsVoices.json",
            "keyboardAssists.json",
            "dictRule.json",
            "homepageModules.json",
            "homepageCustomSets.json",
            "highlightRule.json",
            "highlightTagRule.json",
"tagGroupRule.json",
            "servers.json",
            "serversSensitive.json",
            DirectLinkUpload.ruleFileName,
            "readSettings.json",
            "themePreferences.xml",
            "bookshelfSettings.json",
            "mangaSettings.json",
            "coverPreferences.xml",
            ReadBookConfig.configFileName,
            ReadBookConfig.shareConfigFileName,
            ThemeConfigStore.configFileName,
            BookCover.configFileName,
            "config.xml",
            "sensitiveConfig.xml",
            "manifest.json",
            "integrity.json"
        )
    }

    private fun getNowZipFileName(): String {
        val backupDate = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            .format(Date(System.currentTimeMillis()))
        val deviceName = backupSettingsGateway.currentSettings.webDavDeviceName
        return if (deviceName.isNotBlank()) {
            "backup${backupDate}-${deviceName}.zip"
        } else {
            "backup${backupDate}.zip"
        }.normalizeFileName()
    }

    private fun shouldBackup(): Boolean {
        val lastBackup = LocalConfig.lastBackup
        return lastBackup + TimeUnit.DAYS.toMillis(1) < System.currentTimeMillis()
    }

    fun autoBack(context: Context) {
        if (shouldBackup()) {
            Coroutine.async {
                BackupRestoreLock.withLock {
                    if (shouldBackup()) {
                        val backupZipFileName = getNowZipFileName()
                        if (!AppWebDav.hasBackUp(backupZipFileName)) {
                            backup(context, backupSettingsGateway.currentSettings.backupPath)
                        } else {
                            LocalConfig.lastBackup = System.currentTimeMillis()
                        }
                    }
                }
            }.onError {
                AppLog.put("自动备份失败\n${it.localizedMessage}")
            }
        }
    }

suspend fun backupLocked(context: Context, path: String?, mode: String = "both"): String {
        val operationId = java.util.UUID.randomUUID().toString()
        return BackupRestoreLock.withLock {
            withContext(IO) {
                runCatching { backup(context, path, mode, operationId) }
                    .getOrElse { error ->
                        if (error is CancellationException) throw error
                        // 本地写入、ZIP 生成等前置异常也必须形成可关联的失败结果。
                        BackupRestoreResultBus.emit(
                            BackupRestoreResult(
                                operationId = operationId,
                                outcome = if (mode == "webdav") {
                                    BackupRestoreOutcome.PRECONDITION_FAILED
                                } else {
                                    BackupRestoreOutcome.FAILED
                                },
                                failures = 1,
                                webDavUploadAttempted = mode == "webdav",
                                webDavUploadFailed = mode == "webdav",
                                parseFailed = true,
                            ),
                        )
                        AppLog.put("备份流程失败\n${error.localizedMessage}", error)
                        operationId
                    }
            }
        }
    }

    private suspend fun backup(
        context: Context,
        path: String?,
        mode: String = "both",
        operationId: String = java.util.UUID.randomUUID().toString(),
    ): String {
        var warningCount = 0
        var webDavUploadFailed = false
        var localBackupAttempted = false
        var localBackupCreated = false
        var localBackupFailed = false
        var webDavUploadAttempted = false
        val sensitiveWarnings = mutableListOf<String>()
        val sensitiveEncryptionFailures = mutableSetOf<BackupSensitiveCategory>()
        if (mode == "both" || mode == "webdav") {
            // WebDAV 配置必须在本次操作前同步，失败时不能继续复用旧认证状态。
            val syncResult = AppWebDav.upConfig()
            if (syncResult.isFailure) {
                if (mode == "webdav") {
                    throw syncResult.exceptionOrNull() ?: NoStackTraceException("WebDAV 配置同步失败")
                }
                webDavUploadFailed = true
                warningCount++
                AppLog.put("WebDAV 配置同步失败，本地备份继续执行", syncResult.exceptionOrNull())
            }
        }
        BackupRestoreProgressBus.emit(BackupRestoreProgress(operationId, BackupRestoreStage.PREPARE))
        LogUtils.d(TAG, "开始备份 path:$path")
        val aes = BackupAES()
        FileUtils.delete(backupPath)
        writeListToJson(
            appDb.bookDao.all.filterNot { BackupConfig.backupIgnoreLocalBook && it.isLocal },
            "bookshelf.json",
            backupPath,
        )
        BackupRestoreProgressBus.emit(BackupRestoreProgress(operationId, BackupRestoreStage.PREPARE))
        // 书签与划线/想法笔记（book_marks）视为一体，统一受既有 bookmark 忽略项控制
        if (BackupConfig.dbIsNotIgnored("bookmark", true)) {
            writeListToJson(appDb.bookmarkDao.all, "bookmark.json", backupPath)
            writeListToJson(appDb.bookMarkingDao.all, "bookMarking.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("bookGroup", true)) {
            writeListToJson(appDb.bookGroupDao.all, "bookGroup.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("bookSource", true)) {
            val sources = appDb.bookSourceDao.all
            // 普通书源载荷始终可读取；登录信息、请求头等进入独立加密侧载荷。
            writeListToJson(sources.map(::sanitizeBookSourceBase), "bookSource.json", backupPath)
            val sensitivePayload = sources.mapNotNull(::bookSourceSensitivePayload)
            if (sensitivePayload.isNotEmpty()) {
                GSON.toJson(sensitivePayload).let { json ->
                    runCatching { BackupSensitiveEnvelope.encrypt(aes, json) }
                        .onSuccess { encrypted ->
                            FileUtils.createFileIfNotExist(backupPath + File.separator + "bookSourceSensitive.json")
                                .writeText(encrypted)
                        }
                        .onFailure {
                            sensitiveEncryptionFailures += BackupSensitiveCategory.BOOK_SOURCE_AUTH
                            sensitiveEncryptionFailures += BackupSensitiveCategory.REQUEST_HEADERS
                            sensitiveWarnings += "备份书源敏感信息加密失败，已跳过敏感数据"
                            AppLog.put("备份书源敏感信息加密失败，已跳过敏感数据", it)
                        }
                }
            }
        }
        if (BackupConfig.dbIsNotIgnored("rssSource", true)) {
            val sources = appDb.rssSourceDao.all
            writeListToJson(sources.map(::sanitizeRssSourceBase), "rssSources.json", backupPath)
            val sensitivePayload = sources.mapNotNull(::rssSourceSensitivePayload)
            if (sensitivePayload.isNotEmpty()) {
                GSON.toJson(sensitivePayload).let { json ->
                    runCatching { BackupSensitiveEnvelope.encrypt(aes, json) }
                        .onSuccess { encrypted ->
                            FileUtils.createFileIfNotExist(backupPath + File.separator + "rssSourcesSensitive.json")
                                .writeText(encrypted)
                        }
                        .onFailure {
                            sensitiveEncryptionFailures += BackupSensitiveCategory.RSS_AUTH
                            sensitiveEncryptionFailures += BackupSensitiveCategory.REQUEST_HEADERS
                            sensitiveWarnings += "备份 RSS 敏感信息加密失败，已跳过敏感数据"
                            AppLog.put("备份 RSS 敏感信息加密失败，已跳过敏感数据", it)
                        }
                }
            }
        }
        if (BackupConfig.dbIsNotIgnored("rssStar", true)) {
            writeListToJson(appDb.rssStarDao.all, "rssStar.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("replaceRule", true)) {
            writeListToJson(appDb.replaceRuleDao.all, "replaceRule.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("readRecord", true)) {
            writeListToJson(appDb.readRecordDao.all, "readRecord.json", backupPath)
            writeListToJson(appDb.readRecordDao.allDetail, "readRecordDetail.json", backupPath)
            writeListToJson(appDb.readRecordDao.allSession, "readRecordSession.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("searchHistory", true)) {
            writeListToJson(appDb.searchKeywordDao.all, "searchHistory.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("sourceSub", true)) {
            writeListToJson(appDb.ruleSubDao.all, "sourceSub.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("txtTocRule", true)) {
            writeListToJson(appDb.txtTocRuleDao.all, "txtTocRule.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("httpTTS", true)) {
            // Main 将 HTTP 语音视为独立的权威表：在一个事务中对两者进行快照。
            val snapshot = GlobalContext.get().get<HttpTtsRepository>().backupSnapshot()
            writeListToJson(snapshot.sources.map(::sanitizeHttpTtsBase), "httpTTS.json", backupPath)
            val sensitivePayload = snapshot.sources.mapNotNull(::httpTtsSensitivePayload)
            if (sensitivePayload.isNotEmpty()) {
                GSON.toJson(sensitivePayload).let { json ->
                    runCatching { BackupSensitiveEnvelope.encrypt(aes, json) }
                        .onSuccess { encrypted ->
                            FileUtils.createFileIfNotExist(backupPath + File.separator + "httpTTSSensitive.json")
                                .writeText(encrypted)
                        }
                        .onFailure {
                            sensitiveEncryptionFailures += BackupSensitiveCategory.TTS_API_KEYS
                            sensitiveWarnings += "备份 HTTP TTS 敏感信息加密失败，已跳过敏感数据"
                            AppLog.put("备份 HTTP TTS 敏感信息加密失败，已跳过敏感数据", it)
                        }
                }
            }
            // 一个明确的空数组可以区分新备份和从未存储语音的备份。
            File(backupPath, "httpTtsVoices.json").writeText(GSON.toJson(snapshot.voices))
        }
        if (BackupConfig.dbIsNotIgnored("keyboardAssists", true)) {
            writeListToJson(appDb.keyboardAssistsDao.all, "keyboardAssists.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("dictRule", true)) {
            writeListToJson(appDb.dictRuleDao.all, "dictRule.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("homepageModules", true)) {
            writeListToJson(appDb.homepageModuleDao.getAll(), "homepageModules.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("homepageCustomSets", true)) {
            writeListToJson(
                appDb.homepageCustomSetDao.getAll(),
                "homepageCustomSets.json",
                backupPath
            )
        }
        if (BackupConfig.dbIsNotIgnored("highlightRule", true)) {
            writeListToJson(appDb.highlightRuleDao.getAll(), "highlightRule.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("highlightTagRule", true)) {
            writeListToJson(appDb.highlightTagRuleDao.getAll(), "highlightTagRule.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("tagGroupRule", true)) {
            writeListToJson(appDb.tagGroupRuleDao.getAll(), "tagGroupRule.json", backupPath)
        }
        if (BackupConfig.dbIsNotIgnored("server", true)) {
            val servers = appDb.serverDao.all
            writeListToJson(servers.map { it.copy(config = null) }, "servers.json", backupPath)
            if (BackupConfig.sensitiveSelection.includes(BackupSensitiveCategory.SERVER_CREDENTIALS)) {
                val sensitivePayload = servers.mapNotNull { server ->
                    server.config?.takeIf { it.isNotBlank() }?.let { ServerSensitivePayload(server.id, it) }
                }
                if (sensitivePayload.isNotEmpty()) {
                    GSON.toJson(sensitivePayload).let { json ->
                        runCatching { BackupSensitiveEnvelope.encrypt(aes, json) }
                            .onSuccess { encrypted ->
                                FileUtils.createFileIfNotExist(backupPath + File.separator + "serversSensitive.json")
                                    .writeText(encrypted)
                            }
                            .onFailure {
                                sensitiveEncryptionFailures += BackupSensitiveCategory.SERVER_CREDENTIALS
                                sensitiveWarnings += "备份服务器敏感信息加密失败，已跳过敏感数据"
                                AppLog.put("备份服务器敏感信息加密失败，已跳过敏感数据", it)
                            }
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (!BackupConfig.backupIgnoreReadConfig) {
            readStyleGateway.exportConfigsJson().let {
                FileUtils.createFileIfNotExist(backupPath + File.separator + ReadBookConfig.configFileName)
                    .writeText(it)
            }
            readStyleGateway.exportShareConfigJson().let {
                FileUtils.createFileIfNotExist(backupPath + File.separator + ReadBookConfig.shareConfigFileName)
                    .writeText(it)
            }
            // 导出完整 ReadSettings（文本选择菜单、阅读器 UI 设置等）
            readStyleGateway.readSettingsGateway?.exportJson()?.let { json ->
                FileUtils.createFileIfNotExist(backupPath + File.separator + "readSettings.json")
                    .writeText(json)
            }
        }
        if (!BackupConfig.backupIgnoreThemeConfig) {
            GSON.toJson(ThemeConfigStore.configList).let {
                FileUtils.createFileIfNotExist(backupPath + File.separator + ThemeConfigStore.configFileName)
                    .writeText(it)
            }
        }
        if (BackupConfig.sensitiveSelection.includes(BackupSensitiveCategory.DIRECT_LINK_CREDENTIALS)) {
            DirectLinkUpload.getConfig()?.let {
                GSON.toJson(it).let { json ->
                    runCatching { BackupSensitiveEnvelope.encrypt(aes, json) }
                        .onSuccess { encrypted ->
                            FileUtils.createFileIfNotExist(backupPath + File.separator + DirectLinkUpload.ruleFileName)
                                .writeText(encrypted)
                        }
                        .onFailure {
                            sensitiveEncryptionFailures += BackupSensitiveCategory.DIRECT_LINK_CREDENTIALS
                            sensitiveWarnings += "备份直链上传配置加密失败，已跳过敏感数据"
                            AppLog.put("备份直链上传配置加密失败，已跳过敏感数据", it)
                        }
                }
            }
        }
        if (!BackupConfig.backupIgnoreCoverConfig) {
            BookCover.getConfig()?.let {
                FileUtils.createFileIfNotExist(backupPath + File.separator + BookCover.configFileName)
                    .writeText(GSON.toJson(it))
            }
        }
        currentCoroutineContext().ensureActive()
        BackupRestoreProgressBus.emit(BackupRestoreProgress(operationId, BackupRestoreStage.PROCESS_RESOURCES))
        // 永久排除项必须在备份快照入口就移除，后续完整性、清单、统计和恢复定位
        // 都只能看到可备份配置；不能先进入 configMap 再依赖下游多次过滤。
        val excludedConfigKeys = alwaysIgnoredPreferenceKeys
        val rawConfigMap = AppConfigStore.preferences.asMap()
            .mapKeys { it.key.name }
        val specializedConfigKeys = BackupConfig.specializedPreferenceKeys + setOf(
            PreferKey.textSelectMenuConfig,
            PreferKey.saveTabPosition,
            PreferKey.bookshelfSelectedGroupId,
            PreferKey.showBrightnessView,
            PreferKey.brightnessVwPos,
            // WebDAV 账号和密码属于同一组敏感凭据，不能把账号单独写入 config.xml。
            PreferKey.webDavAccount,
            PreferKey.webDavPassword,
        )
        val configMap = rawConfigMap
            .filterKeys { it !in excludedConfigKeys && it !in specializedConfigKeys }
            .toMutableMap()
            .also { values ->
                // 空 WebDAV 地址在运行时代表坚果云默认地址，不应作为空字符串写入并显示为“已写入/未设置”。
                if (values[PreferKey.webDavUrl]?.toString().isNullOrBlank()) {
                    values.remove(PreferKey.webDavUrl)
                }
            }
        // 专项偏好使用独立载荷，避免再次混入普通 config.xml。
        fun writePreferenceSubset(fileName: String, keys: Set<String>, enabled: Boolean = true) {
            if (!enabled) return
            val values = rawConfigMap.filterKeys { it in keys }
            if (values.isNotEmpty()) {
                FileUtils.createFileIfNotExist(backupPath + File.separator + fileName)
                    .writeText(BackupConfigCodec.encode(values).xml)
            }
        }
        writePreferenceSubset(
            "themePreferences.xml",
            BackupConfig.themePreferenceKeys,
            !BackupConfig.backupIgnoreThemeConfig,
        )
        if (!BackupConfig.backupIgnoreBookshelfLayout) {
            GSON.toJson(GlobalContext.get().get<BookshelfSettingsGateway>().currentSettings).let { json ->
                FileUtils.createFileIfNotExist(backupPath + File.separator + "bookshelfSettings.json")
                    .writeText(json)
            }
        }
        if (!BackupConfig.backupIgnoreManga) {
            GSON.toJson(GlobalContext.get().get<MangaSettingsGateway>().currentSettings).let { json ->
                FileUtils.createFileIfNotExist(backupPath + File.separator + "mangaSettings.json")
                    .writeText(json)
            }
        }
        writePreferenceSubset(
            "coverPreferences.xml",
            BackupConfig.coverPreferenceKeys,
            !BackupConfig.backupIgnoreCoverConfig,
        )
        val sensitiveConfigToEncode = linkedMapOf<String, Any?>()
        if (BackupConfig.sensitiveSelection.includes(BackupSensitiveCategory.WEBDAV_CREDENTIALS)) {
            val webDavAccount = rawConfigMap[PreferKey.webDavAccount]
                ?.toString()
                ?.takeIf { it.isNotBlank() }
            val webDavPassword = rawConfigMap[PreferKey.webDavPassword]
                ?.toString()
                ?.takeIf { it.isNotBlank() }
            if (webDavAccount != null || webDavPassword != null) {
                runCatching {
                    webDavAccount?.let { account ->
                        sensitiveConfigToEncode[PreferKey.webDavAccount] =
                            BackupSensitiveEnvelope.encrypt(aes, account)
                    }
                    webDavPassword?.let { password ->
                        sensitiveConfigToEncode[PreferKey.webDavPassword] =
                            BackupSensitiveEnvelope.encrypt(aes, password)
                    }
                    FileUtils.createFileIfNotExist(backupPath + File.separator + "sensitiveConfig.xml")
                        .writeText(BackupConfigCodec.encode(sensitiveConfigToEncode).xml)
                }.onFailure {
                    sensitiveEncryptionFailures += BackupSensitiveCategory.WEBDAV_CREDENTIALS
                    sensitiveConfigToEncode.clear()
                    sensitiveWarnings += "备份配置加密失败，已跳过 WebDAV 账号与密码"
                    AppLog.put("备份配置加密失败，已跳过 WebDAV 账号与密码", it)
                }
            }
        }
        val writtenConfigKeys = mutableSetOf<String>()
        val ignoredConfigKeys = mutableSetOf<String>()
        val unsupportedConfigKeys = mutableSetOf<String>()
        val configToEncode = linkedMapOf<String, Any?>()
        configMap.forEach { (key, value) ->
            // Main将这些别名替换为独立的键;永远不要导出它们的不明确类型。
            if (key == PreferKey.saveTabPosition || key == PreferKey.showBrightnessView ||
                key == PreferKey.brightnessVwPos) {
                ignoredConfigKeys += key
                return@forEach
            }
            val shouldEncode = BackupConfig.keyIsNotIgnore(key, true)
            if (!shouldEncode) {
                ignoredConfigKeys += key
                return@forEach
            }
            configToEncode[key] = value
        }
        val configEncoding = BackupConfigCodec.encode(configToEncode)
        writtenConfigKeys += configEncoding.writtenKeys
        unsupportedConfigKeys += configEncoding.unsupportedKeys
        unsupportedConfigKeys.forEach { key ->
            AppLog.put("备份配置类型不支持，已跳过：$key")
        }
        FileUtils.createFileIfNotExist(backupPath + File.separator + "config.xml")
            .writeText(configEncoding.xml)

        val (backgroundFiles, backgroundAliases, backgroundWarnings) = copyBackgroundResources(backupPath)
        val (menuIconFiles, menuIconAliases, menuIconWarnings) = copyReaderMenuIconResources(backupPath)
        val resourceFiles = backgroundFiles + menuIconFiles
        val originalResourceAliases = backgroundAliases + menuIconAliases
        val resourceWarnings = backgroundWarnings + menuIconWarnings
        val resourceAliases = redactResourceAliases(File(backupPath), originalResourceAliases)
        val manifestWarnings = resourceWarnings + sensitiveWarnings
        BackupRestoreProgressBus.emit(BackupRestoreProgress(operationId, BackupRestoreStage.PROCESS_RESOURCES, resourceFiles.size, resourceFiles.size))

        val filesForManifest = backupFileNames
            .filter { it != "manifest.json" && it != "integrity.json" }
            .map { File(backupPath, it) }
            .filter(File::isFile)
        val manifestCategoryByFile = filesForManifest.associateWith { manifestCategory(it.name) }
        val manifestCategories = manifestCategoryByFile.values.toSet()
        val ignoredManifestCategories = BackupConfig.backupIgnoreConfig
            .filterValues { it }
            .keys
        val manifestCounts = manifestCategoryCounts(filesForManifest)
        val categoryStatus = BackupRestoreCategoryCatalog.allCategories.associateWith { category ->
            when {
                category in ignoredManifestCategories -> "已忽略"
                category == "resources" && resourceFiles.isNotEmpty() -> "已备份"
                category == "settings" && writtenConfigKeys.isNotEmpty() -> "已备份"
                category in manifestCategories && (manifestCounts[category] ?: 0) > 0 -> "已备份"
                category in manifestCategories -> "无内容"
                else -> "未备份"
            }
        }
        val categoryLabels = mapOf(
            "bookshelf" to "书架", "bookmark" to "书签与划线", "bookGroup" to "书籍分组",
            "bookSource" to "书源", "rssSource" to "RSS 源", "rssStar" to "RSS 收藏",
            "replaceRule" to "替换规则", "searchHistory" to "搜索历史", "readRecord" to "阅读记录",
            "server" to "Web 服务配置", "sourceSub" to "书源订阅规则", "txtTocRule" to "文本目录规则",
            "httpTTS" to "在线朗读引擎（HTTP TTS）", "keyboardAssists" to "键盘辅助按键", "dictRule" to "字典规则",
            "homepageModules" to "主页模块", "homepageCustomSets" to "主页自定义布局",
            "highlightRule" to "高亮规则", "highlightTagRule" to "高亮标签规则", "tagGroupRule" to "标签分组规则",
            "settings" to "应用设置", "sensitiveConfig" to "敏感配置", "readConfig" to "阅读器内容、字体与排版", "themeConfig" to "主题与外观设置",
            "coverConfig" to "封面生成与缓存规则", "bookshelfSettings" to "书架设置", "mangaSettings" to "漫画阅读设置",
            "directLinkUploadRule" to "直链上传规则", "resources" to "背景图片与界面资源",
            "readSettings" to "阅读界面、翻页与操作",
        )
        val categoryStatusDetails = categoryStatus.mapValues { (category, status) ->
            when (status) {
                "已备份" -> ""
                "无内容" -> "本次没有可写入内容"
                "已忽略" -> "已按备份忽略设置跳过"
                else -> when {
                    category == "bookSource" && sensitiveEncryptionFailures.any {
                        it == BackupSensitiveCategory.BOOK_SOURCE_AUTH || it == BackupSensitiveCategory.REQUEST_HEADERS
                    } -> appCtx.getString(R.string.backup_sensitive_encrypt_failed)
                    category == "rssSource" && sensitiveEncryptionFailures.any {
                        it == BackupSensitiveCategory.RSS_AUTH || it == BackupSensitiveCategory.REQUEST_HEADERS
                    } -> appCtx.getString(R.string.backup_sensitive_encrypt_failed)
                    category == "httpTTS" && BackupSensitiveCategory.TTS_API_KEYS in sensitiveEncryptionFailures ->
                        appCtx.getString(R.string.backup_sensitive_encrypt_failed)
                    category == "server" && BackupSensitiveCategory.SERVER_CREDENTIALS in sensitiveEncryptionFailures ->
                        appCtx.getString(R.string.backup_sensitive_encrypt_failed)
                    category == "directLinkUploadRule" &&
                        BackupSensitiveCategory.DIRECT_LINK_CREDENTIALS in sensitiveEncryptionFailures ->
                        appCtx.getString(R.string.backup_sensitive_encrypt_failed)
                    category in setOf("server", "directLinkUploadRule") -> "未选择对应敏感信息"
                    else -> "本次没有可写入内容"
                }
            }
        }
        fun sensitiveStatus(category: BackupSensitiveCategory, hasValue: Boolean, vararg fileNames: String): String = when {
            !BackupConfig.sensitiveSelection.includes(category) -> "未选择"
            category in sensitiveEncryptionFailures -> appCtx.getString(R.string.backup_sensitive_encrypt_failed)
            !hasValue -> "无可写入内容"
            fileNames.none { fileName -> filesForManifest.any { it.name == fileName } } -> "无可写入内容"
            else -> "已加密写入"
        }
        val bookSources = appDb.bookSourceDao.all
        val rssSources = appDb.rssSourceDao.all
        val httpTtsSources = appDb.httpTTSDao.all
        val sensitiveStatus = mapOf(
            "WEBDAV_CREDENTIALS" to sensitiveStatus(
                BackupSensitiveCategory.WEBDAV_CREDENTIALS,
                sensitiveConfigToEncode.containsKey(PreferKey.webDavAccount) ||
                    sensitiveConfigToEncode.containsKey(PreferKey.webDavPassword),
                "sensitiveConfig.xml",
            ),
            "SERVER_CREDENTIALS" to sensitiveStatus(
                BackupSensitiveCategory.SERVER_CREDENTIALS,
                appDb.serverDao.all.isNotEmpty(),
                "serversSensitive.json",
            ),
            "BOOK_SOURCE_AUTH" to sensitiveStatus(
                BackupSensitiveCategory.BOOK_SOURCE_AUTH,
                bookSources.any { !it.loginUrl.isNullOrBlank() || !it.loginUi.isNullOrBlank() || !it.loginCheckJs.isNullOrBlank() },
                "bookSourceSensitive.json",
            ),
            "REQUEST_HEADERS" to sensitiveStatus(
                BackupSensitiveCategory.REQUEST_HEADERS,
                bookSources.any { !it.header.isNullOrBlank() } || rssSources.any { !it.header.isNullOrBlank() },
                "bookSourceSensitive.json", "rssSourcesSensitive.json",
            ),
            "RSS_AUTH" to sensitiveStatus(
                BackupSensitiveCategory.RSS_AUTH,
                rssSources.any { !it.loginUrl.isNullOrBlank() || !it.loginUi.isNullOrBlank() || !it.loginCheckJs.isNullOrBlank() },
                "rssSourcesSensitive.json",
            ),
            "TTS_API_KEYS" to sensitiveStatus(
                BackupSensitiveCategory.TTS_API_KEYS,
                httpTtsSources.any { !it.header.isNullOrBlank() || !it.loginUrl.isNullOrBlank() ||
                    !it.loginUi.isNullOrBlank() || !it.loginCheckJs.isNullOrBlank() },
                "httpTTSSensitive.json",
            ),
            "DIRECT_LINK_CREDENTIALS" to sensitiveStatus(
                BackupSensitiveCategory.DIRECT_LINK_CREDENTIALS,
                filesForManifest.any { it.name == DirectLinkUpload.ruleFileName },
                DirectLinkUpload.ruleFileName,
            ),
        )
        // 永久排除项不是“备份失败/用户忽略项”，不进入清单、统计或恢复配置项集合。
        val configIntegrity = BackupConfigIntegrityChecker.check(
            snapshotKeys = configMap.keys,
            written = writtenConfigKeys,
            ignored = ignoredConfigKeys,
            unsupported = unsupportedConfigKeys,
            requiredKeys = requiredConfigKeys - excludedConfigKeys - specializedConfigKeys,
            defaultKeys = defaultConfigKeys - excludedConfigKeys - specializedConfigKeys,
        )
        warningCount += configIntegrity.unsupported.size +
            configIntegrity.failed.size + manifestWarnings.size
        val manifestFileNamesByCategory = manifestCategoryByFile.entries
            .groupBy({ it.value }, { it.key.name })
        // 清单只登记实际参与本次备份的类别；没有载荷的目录类别不能先写成“未备份”
        // 再交给 UI 隐藏，否则会被统计、警告和恢复预览误认为备份项目。
        // 明确存在但内容为空的文件仍保留（状态为“无内容”），用户配置的忽略类别也保留。
        val manifestCategoryOrder = (
            listOf("settings", "sensitiveConfig", "readSettings", "themeConfig", "readConfig", "coverConfig", "bookshelfSettings", "mangaSettings", "resources") +
                BackupRestoreCategoryCatalog.allCategories + manifestCategories
            ).distinct()
                .filter { category -> categoryStatus[category] != "未备份" }
        val manifest = BackupManifestBuilder.build(
            root = File(backupPath),
            files = filesForManifest,
            categories = manifestCategoryOrder.map { category ->
                BackupRecoveryCategory(
                    id = category,
                    name = categoryLabels[category] ?: appCtx.getString(R.string.restore_category_other),
                    status = categoryStatus[category] ?: "未备份",
                    detail = categoryStatusDetails[category].orEmpty(),
                    count = when (category) {
                        "settings" -> configIntegrity.written.size
                        "sensitiveConfig" -> sensitiveConfigToEncode.size
                        "bookshelfSettings", "mangaSettings" -> manifestCounts[category] ?: 0
                        "resources" -> resourceFiles.size
                        else -> manifestCounts[category] ?: 0
                    },
                    files = if (category == "resources") {
                        resourceFiles.map { resourceRelativeName(File(backupPath), it) }.sorted()
                    } else {
                        manifestFileNamesByCategory[category].orEmpty().sorted()
                    },
                )
            },
            sensitiveCategories = sensitiveStatus.map { (category, status) ->
                BackupRecoverySensitiveCategory(
                    id = category,
                    name = appCtx.getString(
                        when (category) {
                            "WEBDAV_CREDENTIALS" -> R.string.backup_sensitive_webdav
                            "SERVER_CREDENTIALS" -> R.string.backup_sensitive_server
                            "BOOK_SOURCE_AUTH" -> R.string.backup_sensitive_source
                            "REQUEST_HEADERS" -> R.string.backup_sensitive_headers
                            "RSS_AUTH" -> R.string.backup_sensitive_rss
                            "TTS_API_KEYS" -> R.string.backup_sensitive_tts
                            else -> R.string.backup_sensitive_direct_link
                        }
                    ),
                    status = status,
                )
            },
            ignoredCategories = buildSet {
                addAll(BackupConfig.backupIgnoreConfig.filterValues { it }.keys)
                if (BackupConfig.backupIgnoreBookshelfLayout) add("bookshelfSettings")
                if (BackupConfig.backupIgnoreManga) add("mangaSettings")
            },
            restoreIgnoredCategories = buildSet {
                addAll(BackupConfig.dbIgnoreConfig.filterValues { it }.keys)
                if (BackupConfig.ignoreReadConfig) add("readConfig")
                if (BackupConfig.ignoreThemeConfig) add("themeConfig")
                if (BackupConfig.ignoreCoverConfig) add("coverConfig")
                if (BackupConfig.ignoreBookshelfLayout) add("bookshelfSettings")
                if (BackupConfig.ignoreManga) add("mangaSettings")
            },
            // configMap 在快照入口已经移除了永久排除项；用户主动设置的忽略键仍保留在清单，
            // 以便显示“已忽略”，只有永久排除项和专项配置不进入用户层清单。
            configItems = (configMap.keys + configIntegrity.defaulted + configIntegrity.notSet)
                .distinct()
                .filterNot { key ->
                    key in alwaysIgnoredPreferenceKeys ||
                        key in specializedConfigKeys
                }
                .map { key ->
                    BackupConfigSnapshotItem(
                        key = key,
                        name = configKeyLabel(key),
                        status = configKeyStatusLabel(configIntegrity.status(key)),
                        detail = configKeyDetail(key),
                    )
                },
            appVersion = BuildConfig.VERSION_NAME,
            resources = resourceFiles,
            resourceAliases = resourceAliases,
            warnings = manifestWarnings,
sensitiveIncluded = sensitiveStatus.values.any { it == "已加密写入" },
sensitiveItems = buildSet {
                if (sensitiveStatus["SERVER_CREDENTIALS"] == "已加密写入") {
                    add(BackupSensitiveCategory.SERVER_CREDENTIALS.name)
                    appDb.serverDao.all.forEach { server -> add("server:${server.id}") }
                }
                if (sensitiveStatus["WEBDAV_CREDENTIALS"] == "已加密写入") {
                    add(BackupSensitiveCategory.WEBDAV_CREDENTIALS.name)
                }
                if (sensitiveStatus["BOOK_SOURCE_AUTH"] == "已加密写入") {
                    add(BackupSensitiveCategory.BOOK_SOURCE_AUTH.name)
                    bookSources.filter { !it.loginUrl.isNullOrBlank() || !it.loginUi.isNullOrBlank() ||
                        !it.loginCheckJs.isNullOrBlank() }.forEach { source ->
                        add("bookSource:${stableSensitiveIdentifier(source.bookSourceUrl)}")
                    }
                }
                if (sensitiveStatus["REQUEST_HEADERS"] == "已加密写入") {
                    add(BackupSensitiveCategory.REQUEST_HEADERS.name)
                    bookSources.filter { !it.header.isNullOrBlank() }.forEach { source ->
                        add("bookSourceHeader:${stableSensitiveIdentifier(source.bookSourceUrl)}")
                    }
                    rssSources.filter { !it.header.isNullOrBlank() }.forEach { source ->
                        add("rssSourceHeader:${stableSensitiveIdentifier(source.sourceUrl)}")
                    }
                }
                if (sensitiveStatus["RSS_AUTH"] == "已加密写入") {
                    add(BackupSensitiveCategory.RSS_AUTH.name)
                    rssSources.filter { !it.loginUrl.isNullOrBlank() || !it.loginUi.isNullOrBlank() ||
                        !it.loginCheckJs.isNullOrBlank() }.forEach { source ->
                        add("rssSource:${stableSensitiveIdentifier(source.sourceUrl)}")
                    }
                }
                if (sensitiveStatus["TTS_API_KEYS"] == "已加密写入") {
                    add(BackupSensitiveCategory.TTS_API_KEYS.name)
                    httpTtsSources.filter { !it.header.isNullOrBlank() || !it.loginUrl.isNullOrBlank() ||
                        !it.loginUi.isNullOrBlank() || !it.loginCheckJs.isNullOrBlank() }.forEach { source ->
                        add("httpTTS:${source.id}")
                    }
                }
                if (sensitiveStatus["DIRECT_LINK_CREDENTIALS"] == "已加密写入") {
                    add(BackupSensitiveCategory.DIRECT_LINK_CREDENTIALS.name)
                }
            },
            weakProtection = BackupPasswordPolicyResolver.resolve(LocalConfig.password).weakProtection,
        )
        val readableManifest = BackupManifestJsonWriter.toJson(manifest.document)
        val manifestFile = FileUtils.createFileIfNotExist(backupPath + File.separator + "manifest.json")
        manifestFile.writeText(GSON.toJson(readableManifest))
        val integrity = manifest.integrity.copy(
            manifestSha256 = manifestFile.sha256(),
            recovery = manifest.recovery,
        )
        FileUtils.createFileIfNotExist(backupPath + File.separator + "integrity.json")
            .writeText(GSON.toJson(integrity))
        BackupRestoreProgressBus.emit(BackupRestoreProgress(operationId, BackupRestoreStage.GENERATE_MANIFEST, filesForManifest.size, filesForManifest.size))

        currentCoroutineContext().ensureActive()
        val zipFileName = getNowZipFileName()
        FileUtils.delete(zipFilePath)
        FileUtils.delete(zipFilePath.replace("tmp_", ""))
        val backupFileName = if (backupSettingsGateway.currentSettings.onlyLatestBackup) {
            "backup.zip"
        } else {
            zipFileName
        }
        if (zipBackupDirectory(File(backupPath), File(zipFilePath))) {
            BackupRestoreProgressBus.emit(BackupRestoreProgress(operationId, BackupRestoreStage.GENERATE_ZIP))
            if (mode == "both" || mode == "local") {
                localBackupAttempted = true
                BackupRestoreProgressBus.emit(BackupRestoreProgress(operationId, BackupRestoreStage.WRITE_LOCAL))
                try {
                    when {
                        path.isNullOrBlank() -> copyBackup(context.getExternalFilesDir(null)!!, backupFileName)
                        path.isContentScheme() -> copyBackup(context, path.toUri(), backupFileName)
                        else -> copyBackup(File(path), backupFileName)
                    }
                    localBackupCreated = true
                } catch (error: Exception) {
                    localBackupFailed = true
                    warningCount++
                    AppLog.put("写入本地备份失败", error)
                    if (mode == "local") throw error
                }
            }
            if ((mode == "both" || mode == "webdav") && !webDavUploadFailed) {
                webDavUploadAttempted = true
                BackupRestoreProgressBus.emit(BackupRestoreProgress(operationId, BackupRestoreStage.UPLOAD_WEBDAV))
                try {
                    AppWebDav.backUpWebDav(zipFileName)
} catch (e: Exception) {
                    warningCount++
                    webDavUploadFailed = true
                    BackupRestoreProgressBus.emit(
                        BackupRestoreProgress(
                            operationId,
                            stage = BackupRestoreStage.UPLOAD_WEBDAV,
                            warnings = 1,
                        )
                    )
                    AppLog.put("上传备份至webdav失败\n$e", e)
                }
            }
        } else {
            throw NoStackTraceException("生成备份 ZIP 失败")
        }
        FileUtils.delete(backupPath)
        FileUtils.delete(zipFilePath)
        currentCoroutineContext().ensureActive()
        BackupRestoreProgressBus.emit(BackupRestoreProgress(operationId, BackupRestoreStage.COMPLETE))
BackupRestoreResultBus.emit(
            BackupRestoreResult(
                operationId = operationId,
                outcome = classifyBackupOutcome(
                    localBackupCreated,
                    webDavUploadAttempted,
                    webDavUploadFailed,
                    warningCount,
                ),
                warnings = warningCount,
                failures = (if (localBackupFailed) 1 else 0) + (if (webDavUploadFailed) 1 else 0),
                writtenConfigKeys = configIntegrity.written.size,
                ignoredConfigKeys = configIntegrity.ignored.size,
                unsupportedConfigKeys = configIntegrity.unsupported.size,
                failedConfigKeys = configIntegrity.failed.size,
                notSetConfigKeys = configIntegrity.notSet.size,
                ignoredConfigKeyNames = configIntegrity.ignored,
                unsupportedConfigKeyNames = configIntegrity.unsupported,
                failedConfigKeyNames = configIntegrity.failed,
                notSetConfigKeyNames = configIntegrity.notSet,
                backupCategoryStatus = manifest.recoveryCategories.associate { it.id to it.status },
                backupCategoryLabels = manifest.recoveryCategories.associate { it.id to it.name },
                backupCategoryCounts = manifest.recoveryCategories.associate { it.id to it.count },
                backupCategoryStatusDetails = manifest.recoveryCategories.associate { it.id to it.detail },
                backupEmptyCategories = manifest.recoveryCategories.filter { it.files.isNotEmpty() && it.count == 0 }
                    .mapTo(linkedSetOf<String>()) { it.id },
                backupSensitiveStatus = manifest.recoverySensitiveCategories.associate { it.id to it.status },
                backupConfigKeyStatus = manifest.recoveryConfigItems
                    .associate { item -> item.key to manifest.configItems[item.manifestIndex].status },
                backupConfigKeyLabels = manifest.recoveryConfigItems
                    .associate { item -> item.key to manifest.configItems[item.manifestIndex].name },
                backupConfigKeyDetails = manifest.recoveryConfigItems
                    .associate { item -> item.key to manifest.configItems[item.manifestIndex].detail },
                backupFileNames = manifest.files.map { it.name } + manifest.resources.map { it.name },
webDavUploadFailed = webDavUploadFailed,
localBackupAttempted = localBackupAttempted,
localBackupCreated = localBackupCreated,
localBackupFailed = localBackupFailed,
webDavUploadAttempted = webDavUploadAttempted,
            )
        )
        // WebDAV 上传失败时，即使本地备份成功，也不能把本次任务记为自动备份成功。
        if (!webDavUploadFailed) {
            LocalConfig.lastBackup = System.currentTimeMillis()
        }
        return operationId
    }

    private fun manifestCategory(fileName: String): String = when (fileName) {
        "config.xml" -> "settings"
        "sensitiveConfig.xml" -> "sensitiveConfig"
        "readConfig.json", "shareReadConfig.json" -> "readConfig"
        "readSettings.json" -> "readSettings"
        "themeConfig.json", "themePreferences.xml" -> "themeConfig"
        "coverRule.json", "coverPreferences.xml" -> "coverConfig"
        "bookshelfSettings.json" -> "bookshelfSettings"
        "mangaSettings.json" -> "mangaSettings"
        "directLinkUploadRule.json" -> "directLinkUploadRule"
        "bookshelf.json" -> "bookshelf"
        "bookmark.json", "bookMarking.json" -> "bookmark"
        "bookGroup.json" -> "bookGroup"
        "bookSource.json", "bookSourceSensitive.json" -> "bookSource"
        "rssSources.json", "rssSourcesSensitive.json" -> "rssSource"
        "rssStar.json" -> "rssStar"
        "replaceRule.json" -> "replaceRule"
        "readRecord.json", "readRecordDetail.json", "readRecordSession.json" -> "readRecord"
        "searchHistory.json" -> "searchHistory"
        "sourceSub.json" -> "sourceSub"
        "txtTocRule.json" -> "txtTocRule"
        "httpTTS.json", "httpTTSSensitive.json", "httpTtsVoices.json" -> "httpTTS"
        "keyboardAssists.json" -> "keyboardAssists"
        "dictRule.json" -> "dictRule"
        "homepageModules.json" -> "homepageModules"
        "homepageCustomSets.json" -> "homepageCustomSets"
        "highlightRule.json" -> "highlightRule"
        "highlightTagRule.json" -> "highlightTagRule"
        "tagGroupRule.json" -> "tagGroupRule"
        "servers.json", "serversSensitive.json" -> "server"
        else -> "other"
    }

    /** 清单面向人工核对，状态使用中文；稳定配置键仅写入恢复索引供恢复定位。 */
    private fun configKeyStatusLabel(status: BackupConfigKeyStatus): String = when (status) {
        BackupConfigKeyStatus.WRITTEN -> "已写入"
        BackupConfigKeyStatus.IGNORED -> "已忽略"
        BackupConfigKeyStatus.UNSUPPORTED -> "不支持"
        BackupConfigKeyStatus.WRITE_FAILED -> "写入失败"
        BackupConfigKeyStatus.DEFAULT -> "默认值"
        BackupConfigKeyStatus.NOT_SET -> "未设置"
    }

    /** 用户层只写名称和状态；稳定内部键写入恢复索引供恢复使用。 */
    private fun configKeyLabel(key: String): String = when {
        key == PreferKey.webDavUrl -> "WebDAV 地址"
        key == "enableCustomTagColors" -> "书架标签自定义颜色"
        key == PreferKey.showBookIntro -> "书架显示简介"
        key == "privacy_policy_ok" -> "隐私政策确认"
        key == PreferKey.webDavDir -> "WebDAV 目录"
        key == PreferKey.webDavAccount -> "WebDAV 账号"
        key == PreferKey.webDavPassword -> "WebDAV 密码"
        key == PreferKey.backupPath -> "备份路径"
        key == PreferKey.appTheme -> "应用主题"
        key == PreferKey.themeMode -> "主题模式"
        key == PreferKey.language -> "语言"
        key == PreferKey.fontScale -> "字体缩放"
        key == PreferKey.ttsEngine -> "朗读引擎"
        key == PreferKey.ttsSpeechRate -> "朗读语速"
        key == PreferKey.webService -> "Web 服务"
        key == PreferKey.webPort -> "Web 服务端口"
        key == PreferKey.saveTabPosition -> "书架上次选中的分组"
        key == PreferKey.textSelectMenuConfig -> "文本选择菜单配置"
        key == PreferKey.readMenuIconShowText -> "阅读菜单显示图标文字"
        key == PreferKey.readMenuIconStyle -> "阅读菜单图标样式"
        key == "backgroundImage" -> "阅读背景图片"
        key == "bottomBarButtons" -> "阅读底栏按钮"
        key == "readBarStyle" -> "阅读栏样式"
        key == "readMenuBgColorNight" -> "阅读菜单夜间背景色"
        key == "readMenuBlurColor" -> "阅读菜单模糊颜色"
        key == "readMenuCustomIcons" -> "阅读菜单自定义图标"
        key == "readMenuIconItemsPerRow" -> "阅读菜单每行图标数"
        key == "readMenuIconRowCount" -> "阅读菜单图标行数"
        key == "readMenuTextColor" -> "阅读菜单文字颜色"
        key == "readMenuTopBarBlurMode" -> "阅读顶部栏模糊模式"
        key == "readMenuTopBarBlurStyle" -> "阅读顶部栏模糊样式"
        key == "readMenuTopBarMergeButtons" -> "阅读顶部栏合并按钮"
        key == "readMenuTopBarTitleCapsule" -> "阅读顶部栏标题胶囊"
        key == "showBookshelfFastScroller" -> "显示书架快速滚动条"
        key == PreferKey.bgImageN -> "阅读背景图片（夜间）"
        key == PreferKey.bookshelfGridLayout -> "书架网格布局"
        key == PreferKey.bookshelfLayoutGridPortrait -> "书架网格布局（竖屏）"
        key == PreferKey.enableItemDivider -> "显示设置项分隔线"
        key == PreferKey.labelVisibilityMode -> "底部导航标签显示方式"
        key == PreferKey.shouldShowExpandButton -> "显示展开按钮"
        key == "showLastUpdateTime" -> "显示最后更新时间"
        key == "showTitleBarIcons" -> "显示标题栏图标"
        key == "showWaitUpCount" -> "显示待更新数量"
        key == "titleBarCompact" -> "标题栏紧凑模式"
        key == "titleBarIconStyle" -> "标题栏图标样式"
        key == "titleBarMode" -> "标题栏模式"
        key == "topBarButtonStyle" -> "顶栏按钮样式"
        key == "bookshelfLayout" -> "书架布局"
        key == "bookshelfSort" -> "书架排序方式"
        key == "comicStyleSelect" -> "漫画阅读样式"
        key == "last_backup" -> "上次备份时间"
        key == "mainNavigationOrder" -> "主导航顺序"
        key == "navExtended" -> "扩展导航栏"
        key == "navIconBookshelf" -> "书架导航图标"
        key == "navIconExplore" -> "发现导航图标"
        key == "navIconHome" -> "首页导航图标"
        key == "navIconMy" -> "我的导航图标"
        key == "navIconRss" -> "RSS 导航图标"
        key == "readStyleSelect" -> "阅读样式"
        key == "showBottomView" -> "显示阅读底栏"
        key == "backupUri" -> "备份位置"
        key == "app_theme" -> "应用主题"
        key == "textSelectMenuConfig" -> "文本选择菜单配置"
        key == "appTtsEngine" -> "朗读引擎"
        key == PreferKey.defaultCover -> "默认封面"
        key == PreferKey.defaultCoverDark -> "夜间默认封面"
        key == "cover_album_migrated" -> "封面相册迁移状态"
        key == "selected_cover_album_id" -> "当前封面相册"
        key == "__local_ui_status_migrated_to_settings" -> "界面状态迁移标记"
        else -> "未映射配置"
    }

    private fun configKeyDetail(key: String): String = when {
        key in alwaysIgnoredPreferenceKeys -> "按设计永久排除"
        key in BackupConfig.specializedPreferenceKeys -> "由专项配置单独备份"
        else -> "尚未建立该配置项的用户名称映射"
    }

    /** 记录类别中的数据项数量；加密文件无法解析时回退到当前数据库快照。 */
    private fun manifestCategoryCounts(files: List<File>): Map<String, Int> = buildMap {
        files.groupBy { manifestCategory(it.name) }.forEach { (category, categoryFiles) ->
            // 音色快照是引擎的附属文件；类别数量与恢复预览一样只统计引擎。
            val countFiles = if (category == "httpTTS") {
                categoryFiles.filter { it.name == "httpTTS.json" }
            } else {
                categoryFiles
            }
            val parsed = countFiles.mapNotNull { file ->
                if (file.extension.equals("xml", ignoreCase = true)) {
                    BackupConfigCodec.decodeWithReport(file.readText()).values.size
                } else {
                    GSON.fromJsonArray<Any>(file.readText()).getOrNull()?.size
                }
            }
            val count = if (parsed.size == countFiles.size) {
                parsed.sum()
            } else {
                when (category) {
                    "bookshelf" -> appDb.bookDao.all.size
                    "bookmark" -> appDb.bookmarkDao.all.size + appDb.bookMarkingDao.all.size
                    "bookGroup" -> appDb.bookGroupDao.all.size
                    "bookSource" -> appDb.bookSourceDao.all.size
                    "rssSource" -> appDb.rssSourceDao.all.size
                    "rssStar" -> appDb.rssStarDao.all.size
                    "replaceRule" -> appDb.replaceRuleDao.all.size
                    "searchHistory" -> appDb.searchKeywordDao.all.size
                    "readRecord" -> appDb.readRecordDao.all.size
                    "server" -> appDb.serverDao.all.size
                    "sourceSub" -> appDb.ruleSubDao.all.size
                    "txtTocRule" -> appDb.txtTocRuleDao.all.size
                    "httpTTS" -> appDb.httpTTSDao.all.size
                    "keyboardAssists" -> appDb.keyboardAssistsDao.all.size
                    "dictRule" -> appDb.dictRuleDao.all.size
                    else -> categoryFiles.size
                }
            }
            put(category, count)
        }
    }

    /** 按备份根目录保留相对路径，确保 assets 等嵌套资源与 manifest 一致。 */
    private fun zipBackupDirectory(root: File, target: File): Boolean = runCatching {
        val rootPath = root.canonicalFile.toPath()
        ZipOutputStream(FileOutputStream(target)).use { output ->
            root.walkTopDown().filter(File::isFile).forEach { file ->
                val name = rootPath.relativize(file.canonicalFile.toPath()).toString()
                    .replace(File.separatorChar, '/')
                output.putNextEntry(ZipEntry(name))
                BufferedInputStream(FileInputStream(file)).use { input -> input.copyTo(output) }
                output.closeEntry()
            }
        }
        true
    }.getOrDefault(false)

    private fun sanitizeBookSourceBase(source: io.legado.app.data.entities.BookSource) = source.copy(
        header = null,
        loginUrl = null,
        loginUi = null,
        loginCheckJs = null,
    )

    private fun bookSourceSensitivePayload(source: io.legado.app.data.entities.BookSource): BookSourceSensitivePayload? {
        val includeAuth = BackupConfig.sensitiveSelection.includes(BackupSensitiveCategory.BOOK_SOURCE_AUTH)
        val includeHeaders = BackupConfig.sensitiveSelection.includes(BackupSensitiveCategory.REQUEST_HEADERS)
        val payload = BookSourceSensitivePayload(
            bookSourceUrl = source.bookSourceUrl,
            header = source.header.takeIf { includeHeaders && !it.isNullOrBlank() },
            loginUrl = source.loginUrl.takeIf { includeAuth && !it.isNullOrBlank() },
            loginUi = source.loginUi.takeIf { includeAuth && !it.isNullOrBlank() },
            loginCheckJs = source.loginCheckJs.takeIf { includeAuth && !it.isNullOrBlank() },
        )
        return payload.takeIf {
            !it.header.isNullOrBlank() || !it.loginUrl.isNullOrBlank() ||
                !it.loginUi.isNullOrBlank() || !it.loginCheckJs.isNullOrBlank()
        }
    }

    private fun sanitizeRssSourceBase(source: io.legado.app.data.entities.RssSource) = source.copy(
        header = null,
        loginUrl = null,
        loginUi = null,
        loginCheckJs = null,
    )

    private fun rssSourceSensitivePayload(source: io.legado.app.data.entities.RssSource): RssSourceSensitivePayload? {
        val includeAuth = BackupConfig.sensitiveSelection.includes(BackupSensitiveCategory.RSS_AUTH)
        val includeHeaders = BackupConfig.sensitiveSelection.includes(BackupSensitiveCategory.REQUEST_HEADERS)
        val payload = RssSourceSensitivePayload(
            sourceUrl = source.sourceUrl,
            header = source.header.takeIf { includeHeaders && !it.isNullOrBlank() },
            loginUrl = source.loginUrl.takeIf { includeAuth && !it.isNullOrBlank() },
            loginUi = source.loginUi.takeIf { includeAuth && !it.isNullOrBlank() },
            loginCheckJs = source.loginCheckJs.takeIf { includeAuth && !it.isNullOrBlank() },
        )
        return payload.takeIf {
            !it.header.isNullOrBlank() || !it.loginUrl.isNullOrBlank() ||
                !it.loginUi.isNullOrBlank() || !it.loginCheckJs.isNullOrBlank()
        }
    }

    private fun sanitizeHttpTtsBase(source: io.legado.app.data.entities.HttpTTS) = source.copy(
        header = null,
        loginUrl = null,
        loginUi = null,
        loginCheckJs = null,
    )

    private fun httpTtsSensitivePayload(source: io.legado.app.data.entities.HttpTTS): HttpTtsSensitivePayload? {
        if (!BackupConfig.sensitiveSelection.includes(BackupSensitiveCategory.TTS_API_KEYS)) return null
        val payload = HttpTtsSensitivePayload(
            id = source.id,
            header = source.header?.takeIf { it.isNotBlank() },
            loginUrl = source.loginUrl?.takeIf { it.isNotBlank() },
            loginUi = source.loginUi?.takeIf { it.isNotBlank() },
            loginCheckJs = source.loginCheckJs?.takeIf { it.isNotBlank() },
        )
        return payload.takeIf {
            !it.header.isNullOrBlank() || !it.loginUrl.isNullOrBlank() ||
                !it.loginUi.isNullOrBlank() || !it.loginCheckJs.isNullOrBlank()
        }
    }

/** 将配置引用的背景图片复制进 ZIP，避免依赖设备绝对路径或独立 WebDAV 目录。 */
    private fun copyBackgroundResources(rootPath: String): Triple<List<File>, Map<String, String>, List<String>> {
        val targetDir = File(rootPath, "assets/background").apply { mkdirs() }
        val aliases = linkedMapOf<String, String>()
        val configuredPaths = listOf(
            themeSettingsGateway.currentSettings.backgroundImageLight,
            themeSettingsGateway.currentSettings.backgroundImageDark,
            themeSettingsGateway.currentSettings.largeContainerBackgroundImageLight,
            themeSettingsGateway.currentSettings.largeContainerBackgroundImageDark,
            themeSettingsGateway.currentSettings.itemBackgroundImageLight,
            themeSettingsGateway.currentSettings.itemBackgroundImageDark,
        ).filterNotNull()
        val themePackagePaths = ThemeConfigStore.configList.mapNotNull { it.backgroundImgPath }
        val files = mutableListOf<File>()
        val warnings = mutableListOf<String>()
        val failedReferences = linkedSetOf<String>()
        fun copyPath(path: String) {
            val normalizedPath = path.trim()
            if (normalizedPath.startsWith("content://", ignoreCase = true)) {
                // content:// URI 需要通过 ContentResolver 流式复制
                try {
                    val uri = Uri.parse(normalizedPath)
                    val resolver = appCtx.contentResolver
                    resolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        val digest = MessageDigest.getInstance("SHA-256")
                        val tempFile = File.createTempFile("bg_", ".tmp", appCtx.cacheDir)
                        tempFile.outputStream().buffered().use { output ->
                            var count = input.read(buffer)
                            while (count >= 0) {
                                if (count > 0) {
                                    digest.update(buffer, 0, count)
                                    output.write(buffer, 0, count)
                                }
                                count = input.read(buffer)
                            }
                        }
                        val hash = digest.digest().joinToString("") { "%02x".format(it) }
                        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(resolver.getType(uri))
                            ?.takeIf { it.isNotBlank() }
                            ?.let { ".${it.lowercase(Locale.ROOT)}" } ?: ".jpg"
                        val target = File(targetDir, "$hash$extension")
                        if (!target.exists()) tempFile.copyTo(target, overwrite = false)
                        tempFile.delete()
                        aliases[path] = "assets/background/${target.name}"
                        if (files.none { it.name == target.name }) files += target
                    } ?: run {
                        val warning = "备份背景图片失败：无法读取 content:// 资源"
                        warnings += warning
                        failedReferences += normalizedPath
                        AppLog.put(warning)
                    }
                } catch (e: Exception) {
                    val warning = "备份背景图片失败：content:// 资源处理异常"
                    warnings += warning
                    failedReferences += normalizedPath
                    AppLog.put(warning, e)
                }
                return
            }
            val isAbsolutePath = normalizedPath.startsWith("/") ||
                normalizedPath.matches(Regex("^[A-Za-z]:[\\\\/].*"))
            val source = if (isAbsolutePath) {
                File(normalizedPath)
            } else {
                appCtx.externalFiles.getFile("bg", normalizedPath)
            }
            if (!source.isFile) {
                warnings += "备份背景图片失败：背景文件不存在"
                failedReferences += normalizedPath
                return
            }
            val hash = source.sha256()
            val extension = source.extension.takeIf { it.isNotBlank() }
                ?.let { ".${it.lowercase(Locale.ROOT)}" } ?: ""
            val target = File(targetDir, "$hash$extension")
            if (!target.exists()) source.copyTo(target, overwrite = false)
            // 配置中可能保存完整绝对路径，不能只用文件名作为别名，
            // 否则恢复替换后会残留旧目录前缀，导致设置仍指向不存在的路径。
            aliases[normalizedPath] = "assets/background/${target.name}"
            if (files.none { it.name == target.name }) files += target
        }
        (readStyleGateway.allBackgroundImagePaths() + configuredPaths + themePackagePaths)
            .distinct().forEach(::copyPath)
        clearResourceReferences(File(rootPath), failedReferences)
        return Triple(files, aliases, warnings)
    }

    /** 将阅读页私有资源复制进 ZIP，避免恢复后配置指向失效的旧绝对路径。 */
    private fun copyReaderMenuIconResources(
        rootPath: String,
    ): Triple<List<File>, Map<String, String>, List<String>> {
        val targets: List<Pair<String, Collection<String>>> = listOf(
            "readMenuCustomIcons" to ReadBookConfig.readMenuCustomIcons.values.toList(),
            "titleBarCustomIcons" to ReadBookConfig.titleBarCustomIcons.values.toList(),
            "bookmarkBadge" to listOfNotNull(
                GlobalContext.get().get<ReadSettingsGateway>().currentSettings.bookmarkBadgeImage
                    .takeIf { it.isNotBlank() }
            ),
            "highlightResources" to appDb.highlightRuleDao.getAll().flatMap {
                listOfNotNull(it.bgImage, it.fontPath)
            },
        )
        val files = mutableListOf<File>()
        val aliases = linkedMapOf<String, String>()
        val warnings = mutableListOf<String>()
        val failedReferences = linkedSetOf<String>()
        targets.forEach { (kind, paths) ->
            val targetDir = File(rootPath, "assets/$kind").apply { mkdirs() }
            paths.distinct().forEach { path ->
                val normalized = path.trim()
                val isContentUri = normalized.startsWith("content://", ignoreCase = true)
                val source = if (isContentUri) null else File(normalized)
                if (source != null && !source.isFile) {
                    warnings += "备份阅读页资源失败：文件不存在"
                    failedReferences += normalized
                    return@forEach
                }
                runCatching {
                    if (isContentUri) {
                        val uri = Uri.parse(normalized)
                        val resolver = appCtx.contentResolver
                        val temp = File.createTempFile("reader_resource_", ".tmp", appCtx.cacheDir)
                        try {
                            resolver.openInputStream(uri)?.use { input ->
                                temp.outputStream().use { output -> input.copyTo(output) }
                            } ?: error("无法读取 content:// 资源")
                            val hash = temp.sha256()
                            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(resolver.getType(uri))
                                ?.takeIf { it.isNotBlank() }?.let { ".${it.lowercase(Locale.ROOT)}" }.orEmpty()
                            val target = File(targetDir, "$hash$extension")
                            if (!target.exists()) temp.copyTo(target, overwrite = false)
                            aliases[normalized] = resourceRelativeName(File(rootPath), target)
                            if (files.none { it.name == target.name && it.parentFile == target.parentFile }) files += target
                        } finally {
                            temp.delete()
                        }
                    } else {
                        val local = requireNotNull(source)
                        val hash = local.sha256()
                        val extension = local.extension.takeIf { it.isNotBlank() }
                            ?.let { ".${it.lowercase(Locale.ROOT)}" }.orEmpty()
                        val target = File(targetDir, "$hash$extension")
                        if (!target.exists()) local.copyTo(target, overwrite = false)
                        aliases[normalized] = resourceRelativeName(File(rootPath), target)
                        if (files.none { it.name == target.name && it.parentFile == target.parentFile }) files += target
                    }
                }.onFailure {
                    warnings += "备份阅读页资源失败：无法复制文件"
                    failedReferences += normalized
                    AppLog.put("备份阅读页资源失败：$path\n${it.localizedMessage}", it)
                }
            }
        }
        clearResourceReferences(File(rootPath), failedReferences)
        return Triple(files, aliases, warnings)
    }

    /** 只清理备份暂存副本中的失效引用，不修改用户设备上的原始配置。 */
    private fun clearResourceReferences(root: File, references: Set<String>) {
        if (references.isEmpty()) return
        val configFileNames = setOf(
            "config.xml", ReadBookConfig.configFileName, ReadBookConfig.shareConfigFileName,
            ThemeConfigStore.configFileName, "readSettings.json", "themePreferences.xml",
            "bookshelfSettings.json", "mangaSettings.json", "coverPreferences.xml",
            "highlightRule.json",
            "highlightTagRule.json", "tagGroupRule.json",
        )
        configFileNames.map { File(root, it) }.filter(File::isFile).forEach { file ->
            var text = file.readText()
            references.forEach { reference ->
                val escapedXml = reference.replace("&", "&amp;")
                    .replace("<", "&lt;").replace(">", "&gt;")
                    .replace("\"", "&quot;").replace("'", "&apos;")
                text = text.replace(reference, "")
                    .let { value -> if (file.extension == "xml") value.replace(escapedXml, "") else value }
            }
            file.writeText(text)
        }
    }

    private fun resourceRelativeName(root: File, file: File): String =
        root.canonicalFile.toPath().relativize(file.canonicalFile.toPath()).toString()
            .replace(File.separatorChar, '/')

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var count = input.read(buffer)
            while (count >= 0) {
                if (count > 0) digest.update(buffer, 0, count)
                count = input.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun writeListToJson(list: List<Any>, fileName: String, path: String) {
        currentCoroutineContext().ensureActive()
        withContext(IO) {
            LogUtils.d(TAG, "阅读备份 $fileName 列表大小 ${list.size}")
            // 空列表也必须写入，恢复时才能区分“明确为空”和“备份未包含此类别”。
            val file = FileUtils.createFileIfNotExist(path + File.separator + fileName)
            file.outputStream().buffered().use {
                GSON.writeToOutputStream(it, list)
            }
            LogUtils.d(TAG, "阅读备份 $fileName 写入大小 ${file.length()}")
        }
    }

    @Throws(Exception::class)
    @Suppress("SameParameterValue")
    private fun copyBackup(context: Context, uri: Uri, fileName: String) {
        val treeDoc = DocumentFile.fromTreeUri(context, uri)!!
        treeDoc.findFile(fileName)?.delete()
        val fileDoc = treeDoc.createFile("", fileName)
            ?: throw NoStackTraceException("创建文件失败")
        val outputS = fileDoc.openOutputStream()
            ?: throw NoStackTraceException("打开OutputStream失败")
        outputS.use {
            FileInputStream(zipFilePath).use { inputS ->
                inputS.copyTo(outputS)
            }
        }
    }

    @Throws(Exception::class)
    @Suppress("SameParameterValue")
    private fun copyBackup(rootFile: File, fileName: String) {
        FileInputStream(File(zipFilePath)).use { inputS ->
            val file = FileUtils.createFileIfNotExist(rootFile, fileName)
            FileOutputStream(file).use { outputS ->
                inputS.copyTo(outputS)
            }
        }
    }

    fun clearCache() {
        FileUtils.delete(backupPath)
        FileUtils.delete(zipFilePath)
    }
}

/** 只有实际写入至少一个目标，备份才能报告成功。 */
internal fun classifyBackupOutcome(
    localCreated: Boolean,
    webDavAttempted: Boolean,
    webDavFailed: Boolean,
    warnings: Int,
): BackupRestoreOutcome = when {
    !localCreated && (!webDavAttempted || webDavFailed) -> BackupRestoreOutcome.FAILED
    warnings > 0 -> BackupRestoreOutcome.SUCCESS_WITH_WARNINGS
    else -> BackupRestoreOutcome.SUCCESS
}

/** 清单不保存完整 content URI；备份配置改用稳定占位符，恢复时仍可映射到本机路径。 */
internal fun redactResourceAliases(root: File, aliases: Map<String, String>): Map<String, String> {
    val safeAliases = linkedMapOf<String, String>()
    val configFileNames = setOf(
        "config.xml", ReadBookConfig.configFileName, ReadBookConfig.shareConfigFileName,
        ThemeConfigStore.configFileName, "readSettings.json", "themePreferences.xml",
            "bookshelfSettings.json", "mangaSettings.json", "coverPreferences.xml",
            "highlightRule.json",
        "highlightTagRule.json", "tagGroupRule.json",
    )
    val configFiles = configFileNames.map { File(root, it) }.filter(File::isFile)
    aliases.forEach { (original, relative) ->
        val isAbsolutePath = original.startsWith("/" ) || original.matches(Regex("^[A-Za-z]:[\\\\/].*"))
        if (!original.startsWith("content://", ignoreCase = true) && !isAbsolutePath) {
            safeAliases[original] = relative
            return@forEach
        }
        val marker = "legado-backup-resource:${stableSensitiveIdentifier(original)}"
        val escapedXml = original.replace("&", "&amp;")
            .replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")
        configFiles.forEach { file ->
            val text = file.readText()
            val replaced = text.replace(original, marker)
                .let { value -> if (file.extension == "xml") value.replace(escapedXml, marker) else value }
            if (replaced != text) file.writeText(replaced)
        }
        safeAliases[marker] = relative
    }
    return safeAliases
}

/** 将可能包含凭据的来源地址转换为不可逆但稳定的清单标识。 */
internal fun stableSensitiveIdentifier(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    return digest.digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }
        .take(16)
}
