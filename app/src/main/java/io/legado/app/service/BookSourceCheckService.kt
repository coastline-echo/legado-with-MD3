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
                CheckRequest(
                    ids = ids,
                    keyword = keyword,
                    settingsJson = settings.toSettingsFingerprint(),
                )
            )
            val intent = Intent(context, BookSourceCheckService::class.java).apply {
                action = IntentAction.start
                putExtra(EXTRA_REQUEST_KEY, requestKey)
            }
            context.startForegroundServiceCompat(intent)
        }

        /** 管理页兼容入口：使用当前检测设置提交任务。 */
        fun start(context: Context, ids: Set<String>, keyword: String) {
            val requestKey = IntentData.put(CheckRequest(ids, keyword))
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
        when (intent?.action) {
            IntentAction.start -> {
                val request = IntentData.get<CheckRequest>(
                    intent.getStringExtra(EXTRA_REQUEST_KEY)
                )
                if (request == null) {
                    if (checkJob?.isActive != true) stopWithoutResultNotification()
                } else {
                    lifecycleScope.launch {
                        queueMutex.withLock {
                            ensureQueueRestoredLocked()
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
                        ensureQueueRestoredLocked()
                        startQueuedChecksLocked()
                    }
                }
            }

            IntentAction.stop -> {
                if (activeCheckJob?.isActive == true) {
                    activeCheckJob?.cancel()
                } else if (checkJob?.isActive != true) {
                    stopWithoutResultNotification()
                }
            }

            IntentAction.stopAll -> {
                lifecycleScope.launch {
                    queueMutex.withLock {
                        ensureQueueRestoredLocked()
                        queueSnapshot = queueSnapshot.copy(queued = emptyList())
                        persistQueueLocked()
                    }
                    if (activeCheckJob?.isActive == true) {
                        activeCheckJob?.cancel()
                    } else if (checkJob?.isActive != true) {
                        stopWithoutResultNotification()
                    }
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

    private suspend fun ensureQueueRestoredLocked() {
        if (queueRestored) return
        val raw = governancePreferences.state.first().pendingCheckQueueJson
        queueSnapshot = restorePendingBookSourceCheckQueue(decodeBookSourceCheckQueue(raw))
        persistQueueLocked()
        queueRestored = true
    }

    private suspend fun persistQueueLocked() {
        governancePreferences.setPendingCheckQueueJson(encodeBookSourceCheckQueue(queueSnapshot))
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
        checkJob = lifecycleScope.launch {
            try {
                while (true) {
                    val entry = queueMutex.withLock {
                        val next = queueSnapshot.queued.firstOrNull() ?: return@withLock null
                        val running = next.copy(
                            status = BookSourceCheckTaskStatus.Running,
                            startedAt = System.currentTimeMillis(),
                        )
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
                    activeCheckJob = job
                    try {
                        job.join()
                    } finally {
                        activeCheckJob = null
                        withContext(NonCancellable) {
                            queueMutex.withLock {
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
                        }
                    }
                }
                showFinishedNotification()
            } finally {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
                checkJob = null
                activeCheckJob = null
            }
        }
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
        notificationBuilder
            .clearActions()
            .setContentText(content)
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
        notificationManager.notify(
            NotificationId.BookSourceCheckService,
            notificationBuilder.build(),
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
