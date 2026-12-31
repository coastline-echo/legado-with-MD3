package io.legado.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.data.repository.BookSourceGovernancePreferencesRepository
import io.legado.app.data.repository.toSettingsFingerprint
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.usecase.StartBookSourceCheckUseCase
import io.legado.app.help.IntentData
import io.legado.app.ui.main.MainActivity
import io.legado.app.utils.GSON
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.startForegroundServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import splitties.systemservices.notificationManager
import splitties.systemservices.powerManager
import java.util.UUID

class BookSourceCheckService : BaseService() {

    companion object {
        private const val EXTRA_REQUEST_KEY = "bookSourceCheckRequestKey"

        /** 提交带检测设置快照的任务；设置随任务保存，避免排队后被全局设置覆盖。 */
        fun start(
            context: Context,
            ids: Set<String>,
            keyword: String,
            settings: CheckSourceSettings,
        ) {
            val requestKey = IntentData.put(
                "book_source_check_${UUID.randomUUID()}",
                CheckRequest(
                    ids = ids,
                    keyword = keyword,
                    settingsJson = settings.toSettingsFingerprint(),
                ),
            )
            val intent = Intent(context, BookSourceCheckService::class.java).apply {
                action = IntentAction.start
                putExtra(EXTRA_REQUEST_KEY, requestKey)
            }
            context.startForegroundServiceCompat(intent)
        }

        /** 管理页兼容入口：使用当前检测设置提交任务。 */
        fun start(context: Context, ids: Set<String>, keyword: String) {
            val requestKey = IntentData.put(
                "book_source_check_${UUID.randomUUID()}",
                CheckRequest(ids, keyword),
            )
            val intent = Intent(context, BookSourceCheckService::class.java).apply {
                action = IntentAction.start
                putExtra(EXTRA_REQUEST_KEY, requestKey)
            }
            context.startForegroundServiceCompat(intent)
        }

        /** 取消当前运行任务，但保留等待队列。 */
        fun stop(context: Context) {
            context.startService(
                Intent(context, BookSourceCheckService::class.java).apply {
                    action = IntentAction.stop
                }
            )
        }

        /** 取消当前任务并清空等待队列。 */
        fun stopAll(context: Context) {
            context.startService(
                Intent(context, BookSourceCheckService::class.java).apply {
                    action = IntentAction.stopAll
                }
            )
        }

        /** 用户确认后恢复持久化的等待任务；不会在恢复检查时自动联网。 */
        fun resume(context: Context) {
            val intent = Intent(context, BookSourceCheckService::class.java).apply {
                action = IntentAction.resume
            }
            context.startForegroundServiceCompat(intent)
        }
    }

    private data class CheckRequest(
        val ids: Set<String>,
        val keyword: String,
        val settingsJson: String? = null,
    )

    private val checkGateway by inject<BookSourceCheckGateway>()
    private val governancePreferences by inject<BookSourceGovernancePreferencesRepository>()
    private val startBookSourceCheck by inject<StartBookSourceCheckUseCase>()

    private val queueMutex = Mutex()
    private var queueRestored = false
    private var queueSnapshot = BookSourceCheckQueueSnapshot()
    private var deferredUnconfirmedEntries: List<BookSourceCheckQueueEntry> = emptyList()
    private var cancelActiveRequested = false
    private var cancelAllRequested = false

    private var checkJob: Job? = null
    private var activeCheckJob: Job? = null
    private var finishedNotificationShown = false
    private var wakeLockAcquired = false

    private val wakeLock: PowerManager.WakeLock by lazy {
        powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "legado:BookSourceCheckService",
        ).apply { setReferenceCounted(false) }
    }

    private val notificationBuilder by lazy {
        NotificationCompat.Builder(this, AppConst.channelIdBookSourceCheck)
            .setSmallIcon(R.drawable.ic_network_check)
            .setContentTitle(getString(R.string.check_book_source))
            .setContentIntent(
                activityPendingIntent(
                    MainActivity.createBookSourceManageIntent(this),
                    "bookSourceCheck",
                )
            )
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.cancel),
                servicePendingIntent<BookSourceCheckService>(IntentAction.stop),
            )
            .addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.book_source_check_cancel_all),
                servicePendingIntent<BookSourceCheckService>(IntentAction.stopAll),
            )
    }

    override fun onCreate() {
        super.onCreate()
        if (foregroundStartRejected) return
        lifecycleScope.launch {
            governancePreferences.removedSources.collect { ids ->
                queueMutex.withLock {
                    if (!queueRestored) return@withLock
                    queueSnapshot = queueSnapshot.withoutSources(ids)
                    deferredUnconfirmedEntries = BookSourceCheckQueueSnapshot(queued = deferredUnconfirmedEntries)
                        .withoutSources(ids).queued
                    persistQueueLocked()
                }
            }
        }
        lifecycleScope.launch {
            checkGateway.state.collectLatest { state ->
                if (state.isRunning) {
                    notificationBuilder
                        .setContentText(
                            getString(
                                R.string.progress_show,
                                state.currentSourceName,
                                state.completed,
                                state.total,
                            )
                        )
                        .setProgress(state.total, state.completed, false)
                    notificationManager.notify(
                        NotificationId.BookSourceCheckService,
                        notificationBuilder.build(),
                    )
                }
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (foregroundStartRejected) return START_NOT_STICKY
        when (intent?.action) {
            IntentAction.start -> {
                val request = IntentData.get<CheckRequest>(
                    intent.getStringExtra(EXTRA_REQUEST_KEY)
                )
                if (request == null) {
                    lifecycleScope.launch {
                        val idle = queueMutex.withLock { checkJob?.isActive != true }
                        if (idle) stopWithoutResultNotification()
                    }
                } else {
                    lifecycleScope.launch {
                        queueMutex.withLock {
                            ensureHistoryLoadedForStartLocked()
                            cancelAllRequested = false
                            queueSnapshot = enqueueBookSourceCheckEntry(
                                snapshot = queueSnapshot,
                                incoming = BookSourceCheckQueueEntry(
                                    ids = request.ids,
                                    keyword = request.keyword,
                                    settingsJson = request.settingsJson,
                                ),
                                isGatewayRunning = checkGateway.state.value.isRunning,
                                activeGatewayIds = checkGateway.state.value.checkedSourceIds,
                            )
                            persistQueueLocked()
                            startQueuedChecksLocked()
                        }
                    }
                }
            }

            IntentAction.resume -> {
                lifecycleScope.launch {
                    queueMutex.withLock {
                        restorePersistedQueueForResumeLocked()
                        cancelAllRequested = false
                        startQueuedChecksLocked()
                    }
                }
            }

            IntentAction.stop -> {
                lifecycleScope.launch {
                    var shouldStopSelf = false
                    queueMutex.withLock {
                        cancelActiveRequested = true
                        activeCheckJob?.cancel()
                        shouldStopSelf = checkJob?.isActive != true
                    }
                    if (shouldStopSelf) stopWithoutResultNotification()
                }
            }

            IntentAction.stopAll -> {
                lifecycleScope.launch {
                    var shouldStopSelf = false
                    queueMutex.withLock {
                        ensureHistoryLoadedForStartLocked()
                        cancelAllRequested = true
                        cancelActiveRequested = true
                        queueSnapshot = queueSnapshot.copy(queued = emptyList())
                        deferredUnconfirmedEntries = emptyList()
                        persistQueueLocked()
                        activeCheckJob?.cancel()
                        shouldStopSelf = checkJob?.isActive != true
                    }
                    if (shouldStopSelf) stopWithoutResultNotification()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        if (!finishedNotificationShown) {
            notificationManager.cancel(NotificationId.BookSourceCheckService)
        }
        super.onDestroy()
    }

    override fun startForegroundNotification() {
        notificationBuilder
            .setContentText(getString(R.string.service_starting))
            .setProgress(0, 0, true)
        startForeground(
            NotificationId.BookSourceCheckService,
            notificationBuilder.build(),
        )
    }

    /** 首次由新任务进入时只读取历史记录并暂存未确认队列，绝不静默自动联网。 */
    private suspend fun ensureHistoryLoadedForStartLocked() {
        if (queueRestored) return
        val raw = governancePreferences.state.first().pendingCheckQueueJson
        val decoded = decodeBookSourceCheckQueue(raw)
        val restored = restorePendingBookSourceCheckQueue(decoded)
        deferredUnconfirmedEntries = restored.queued
        queueSnapshot = BookSourceCheckQueueSnapshot(history = restored.history)
        queueRestored = true
    }

    /** 仅用户显式触发恢复时，才将未确认的历史任务合并入执行队列。 */
    private suspend fun restorePersistedQueueForResumeLocked() {
        if (!queueRestored) {
            val raw = governancePreferences.state.first().pendingCheckQueueJson
            val restored = restorePendingBookSourceCheckQueue(decodeBookSourceCheckQueue(raw))
            queueSnapshot = restored
            deferredUnconfirmedEntries = emptyList()
            persistQueueLocked()
            queueRestored = true
        } else if (deferredUnconfirmedEntries.isNotEmpty()) {
            queueSnapshot = queueSnapshot.copy(
                queued = queueSnapshot.queued + deferredUnconfirmedEntries,
            )
            deferredUnconfirmedEntries = emptyList()
            persistQueueLocked()
        }
    }

    private suspend fun persistQueueLocked() {
        val persisted = if (deferredUnconfirmedEntries.isEmpty()) {
            queueSnapshot
        } else {
            queueSnapshot.copy(queued = queueSnapshot.queued + deferredUnconfirmedEntries)
        }
        governancePreferences.setPendingCheckQueueJson(encodeBookSourceCheckQueue(persisted))
    }

    @SuppressLint("WakelockTimeout")
    private fun startQueuedChecksLocked() {
        if (checkJob?.isActive == true || checkGateway.state.value.isRunning) return
        if (queueSnapshot.queued.isEmpty()) {
            stopWithoutResultNotification()
            return
        }
        finishedNotificationShown = false
        wakeLock.acquire()
        wakeLockAcquired = true
        val launchedJob = lifecycleScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                while (true) {
                    val entry = queueMutex.withLock {
                        if (cancelAllRequested || queueSnapshot.queued.isEmpty()) {
                            checkJob = null
                            return@withLock null
                        }
                        val next = queueSnapshot.queued.first()
                        val running = next.copy(
                            status = BookSourceCheckTaskStatus.Running,
                            startedAt = System.currentTimeMillis(),
                        )
                        cancelActiveRequested = false
                        queueSnapshot = queueSnapshot.copy(
                            active = running,
                            queued = queueSnapshot.queued.drop(1),
                        )
                        persistQueueLocked()
                        running
                    } ?: break

                    val settingsOverride = entry.settingsJson?.let { json ->
                        runCatching { GSON.fromJson(json, CheckSourceSettings::class.java) }.getOrNull()
                    }
                    var taskStatus = BookSourceCheckTaskStatus.Succeeded
                    val job = launch {
                        runCatching {
                            startBookSourceCheck(entry.ids, entry.keyword, settingsOverride)
                        }.onFailure { error ->
                            taskStatus = if (error is CancellationException) {
                                BookSourceCheckTaskStatus.Cancelled
                            } else {
                                BookSourceCheckTaskStatus.Failed
                            }
                        }
                    }
                    val cancelledBeforeAssign = queueMutex.withLock {
                        activeCheckJob = job
                        cancelActiveRequested || cancelAllRequested
                    }
                    if (cancelledBeforeAssign) {
                        job.cancel()
                    }
                    try {
                        job.join()
                    } finally {
                        withContext(NonCancellable) {
                            queueMutex.withLock {
                                activeCheckJob = null
                                val userCancelled = cancelActiveRequested || cancelAllRequested
                                val keepActiveForResume =
                                    taskStatus == BookSourceCheckTaskStatus.Cancelled && !userCancelled
                                if (!keepActiveForResume) {
                                    val finished = (queueSnapshot.active ?: entry).copy(
                                        status = taskStatus,
                                        finishedAt = System.currentTimeMillis(),
                                    )
                                    val updatedHistory = (queueSnapshot.history + finished)
                                        .takeLast(MAX_BOOK_SOURCE_CHECK_HISTORY)
                                    queueSnapshot = queueSnapshot.copy(
                                        active = null,
                                        history = updatedHistory,
                                    )
                                    persistQueueLocked()
                                }
                                cancelActiveRequested = false
                                if (cancelAllRequested) {
                                    cancelAllRequested = false
                                }
                            }
                        }
                    }
                }
                showFinishedNotification()
            } finally {
                releaseWakeLock()
                val isStillOwner = withContext(NonCancellable) {
                    queueMutex.withLock {
                        if (checkJob == currentJob) {
                            checkJob = null
                            true
                        } else {
                            checkJob == null
                        }
                    }
                }
                if (isStillOwner) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                }
            }
        }
        checkJob = launchedJob
    }

    private fun showFinishedNotification() {
        val state = checkGateway.state.value
        val content = if (state.cancelledCount > 0) {
            getString(
                R.string.book_source_check_cancelled,
                state.succeededCount,
                state.failedCount,
                state.cancelledCount,
            )
        } else {
            getString(
                R.string.book_source_check_completed,
                state.succeededCount,
                state.failedCount,
            )
        }
        val finishedNotification = NotificationCompat.Builder(this, AppConst.channelIdBookSourceCheck)
            .setSmallIcon(R.drawable.ic_network_check)
            .setContentTitle(getString(R.string.check_book_source))
            .setContentText(content)
            .setContentIntent(
                activityPendingIntent(
                    MainActivity.createBookSourceManageIntent(this),
                    "bookSourceCheck",
                )
            )
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        notificationManager.notify(
            NotificationId.BookSourceCheckService,
            finishedNotification,
        )
        finishedNotificationShown = true
    }

    private fun stopWithoutResultNotification() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NotificationId.BookSourceCheckService)
        stopSelf()
    }

    private fun releaseWakeLock() {
        if (wakeLockAcquired && wakeLock.isHeld) wakeLock.release()
        wakeLockAcquired = false
    }
}
