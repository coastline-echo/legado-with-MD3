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
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.usecase.StartBookSourceCheckUseCase
import io.legado.app.domain.usecase.deduplicateBookSourceCheckIds
import io.legado.app.help.IntentData
import io.legado.app.ui.main.MainActivity
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.startForegroundServiceCompat
import io.legado.app.utils.GSON
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.UUID
import org.koin.android.ext.android.inject
import splitties.systemservices.notificationManager
import splitties.systemservices.powerManager

class BookSourceCheckService : BaseService() {

    companion object {
        private const val EXTRA_REQUEST_KEY = "bookSourceCheckRequestKey"
        private const val KEY_QUEUED = "queued"
        private const val KEY_ACTIVE = "active"
        private const val KEY_HISTORY = "history"
        private const val KEY_VERSION = "version"
        private const val QUEUE_VERSION = 1

        /** 提交带检测设置快照的任务；设置随任务保存，避免排队后被全局设置覆盖。 */
        fun start(context: Context, ids: Set<String>, keyword: String, settings: CheckSourceSettings) {
            val requestKey = IntentData.put(CheckRequest(ids, keyword, settingsJson = GSON.toJson(settings)))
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
            context.startService(
                Intent(context, BookSourceCheckService::class.java).apply {
                    action = IntentAction.resume
                }
            )
        }

        /** 放弃持久化的活动/等待任务。 */
        fun discardPendingQueue(context: Context) {
            context.getSharedPreferences("book_source_check_queue", Context.MODE_PRIVATE)
                .edit().remove(KEY_QUEUED).remove(KEY_ACTIVE).commit()
        }

        /** 查询是否存在等待或中断后待用户处理的检测任务。 */
        fun hasPendingQueue(context: Context): Boolean {
            val preferences = context.getSharedPreferences("book_source_check_queue", Context.MODE_PRIVATE)
            if (preferences.getString(KEY_ACTIVE, null) != null) return true
            return preferences.getString(KEY_QUEUED, null)
                ?.let { runCatching { GSON.fromJson(it, Array<CheckRequest>::class.java).isNotEmpty() }.getOrDefault(false) }
                ?: false
        }
    }

    private data class CheckRequest(
        val ids: Set<String>,
        val keyword: String,
        val settingsJson: String? = null,
        /** 稳定任务身份；用于恢复和终态历史审计。 */
        val taskId: String = UUID.randomUUID().toString(),
        val status: CheckTaskStatus = CheckTaskStatus.Queued,
        val createdAt: Long = System.currentTimeMillis(),
        val startedAt: Long? = null,
        val finishedAt: Long? = null,
    )

    private enum class CheckTaskStatus {
        Queued,
        Running,
        Succeeded,
        Failed,
        Cancelled,
    }

    private val checkGateway by inject<BookSourceCheckGateway>()
    private val checkSettingsGateway by inject<CheckSourceSettingsGateway>()
    private val startBookSourceCheck by inject<StartBookSourceCheckUseCase>()
    private var checkJob: Job? = null
    private var activeCheckJob: Job? = null
    private var finishedNotificationShown = false
    private var wakeLockAcquired = false
    private val queuePreferences by lazy {
        getSharedPreferences("book_source_check_queue", Context.MODE_PRIVATE)
    }
    private val queuedRequests = mutableListOf<CheckRequest>()
    /** 最近完成的任务记录，仅用于恢复后的状态审计，不参与重新排队。 */
    private val completedRequests = mutableListOf<CheckRequest>()
    private var activeRequest: CheckRequest? = null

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
        restoreQueue()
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
    /** 处理提交、取消和恢复命令；检测任务始终由内部顺序队列调度。 */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            IntentAction.start -> {
                val request = IntentData.get<CheckRequest>(
                    intent.getStringExtra(EXTRA_REQUEST_KEY)
                )
                if (request == null) {
                    stopWithoutResultNotification()
                } else {
                    enqueue(request)
                    startQueuedChecks()
                }
            }

            IntentAction.stop -> {
                if (activeCheckJob?.isActive == true) activeCheckJob?.cancel()
                else stopWithoutResultNotification()
            }

            IntentAction.stopAll -> {
                queuedRequests.clear()
                persistQueue()
                if (activeCheckJob?.isActive == true) activeCheckJob?.cancel()
                else stopWithoutResultNotification()
            }

            IntentAction.resume -> startQueuedChecks()
        }
        return START_NOT_STICKY
    }

    /** 服务销毁时释放唤醒锁并保留未完成任务，等待下次用户确认恢复。 */
    override fun onDestroy() {
        releaseWakeLock()
        if (!finishedNotificationShown) {
            notificationManager.cancel(NotificationId.BookSourceCheckService)
        }
        super.onDestroy()
    }

    /** 创建检测中的前台通知；具体进度由状态流持续更新。 */
    override fun startForegroundNotification() {
        notificationBuilder
            .setContentText(getString(R.string.service_starting))
            .setProgress(0, 0, true)
        startForeground(
            NotificationId.BookSourceCheckService,
            notificationBuilder.build(),
        )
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

    @Synchronized
    /** 将请求合并进不可抢占队列，并移除正在运行或已排队的来源。 */
    private fun enqueue(request: CheckRequest) {
        val active = activeRequest
        val activeIds = if (checkGateway.state.value.isRunning &&
            (active == null || (active.keyword == request.keyword && active.settingsJson == request.settingsJson))) {
            checkGateway.state.value.checkedSourceIds
        } else emptySet()
        // 只有关键词和设置相同的排队任务才合并；不同请求必须保留。
        val queuedIds = queuedRequests.asSequence()
            .filter { it.keyword == request.keyword && it.settingsJson == request.settingsJson }
            .flatMap { it.ids.asSequence() }
            .toSet()
        val newIds = deduplicateBookSourceCheckIds(request.ids, activeIds, queuedIds)
        if (newIds.isEmpty()) return
        queuedRequests += request.copy(ids = newIds, status = CheckTaskStatus.Queued)
        persistQueue()
    }

    @Synchronized
    /** 串行执行等待任务；当前任务结束后才启动下一任务。 */
    private fun startQueuedChecks() {
        if (checkJob?.isActive == true || checkGateway.state.value.isRunning) return
        finishedNotificationShown = false
        wakeLock.acquire()
        wakeLockAcquired = true
        checkJob = lifecycleScope.launch {
            try {
                while (true) {
                    val request = if (queuedRequests.isEmpty()) break else queuedRequests.removeAt(0)
                    activeRequest = request.copy(status = CheckTaskStatus.Running, startedAt = System.currentTimeMillis())
                    persistQueue()
                    var taskStatus = CheckTaskStatus.Succeeded
                    activeCheckJob = launch {
                        runCatching {
                            activeRequest?.settingsJson?.let { json ->
                                GSON.fromJson(json, CheckSourceSettings::class.java)?.let { checkSettingsGateway.update(it) }
                            }
                            startBookSourceCheck(activeRequest!!.ids, activeRequest!!.keyword)
                        }.onFailure { error ->
                            taskStatus = if (error is kotlinx.coroutines.CancellationException) {
                                CheckTaskStatus.Cancelled
                            } else {
                                CheckTaskStatus.Failed
                            }
                        }
                    }
                    try {
                        activeCheckJob?.join()
                        activeRequest = activeRequest?.copy(
                            status = taskStatus,
                            finishedAt = System.currentTimeMillis(),
                        )
                        activeRequest?.let { completedRequests += it }
                        if (completedRequests.size > 32) completedRequests.removeAt(0)
                        persistQueue()
                    } finally {
                        activeCheckJob = null
                        activeRequest = null
                        persistQueue()
                    }
                }
                showFinishedNotification()
            } finally {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
                checkJob = null
            }
        }
    }

    @Synchronized
    /** 恢复版本兼容的未完成任务；已完成历史只用于审计，不重新执行。 */
    private fun restoreQueue() {
        if (queuePreferences.getInt(KEY_VERSION, QUEUE_VERSION) != QUEUE_VERSION) {
            queuePreferences.edit().remove(KEY_QUEUED).remove(KEY_ACTIVE).putInt(KEY_VERSION, QUEUE_VERSION).commit()
            return
        }
        val queued = queuePreferences.getString(KEY_QUEUED, null)
            ?.let { runCatching { GSON.fromJson(it, Array<CheckRequest>::class.java).toList() }.getOrNull() }
            .orEmpty()
        val active = queuePreferences.getString(KEY_ACTIVE, null)
            ?.let { runCatching { GSON.fromJson(it, CheckRequest::class.java) }.getOrNull() }
        val history = queuePreferences.getString(KEY_HISTORY, null)
            ?.let { runCatching { GSON.fromJson(it, Array<CheckRequest>::class.java).toList() }.getOrNull() }
            .orEmpty()
        queuedRequests.clear()
        completedRequests.clear()
        completedRequests += history.takeLast(32)
        active?.let { queuedRequests += it.copy(status = CheckTaskStatus.Queued, startedAt = null) }
        queuedRequests += queued
        persistQueue()
    }

    @Synchronized
    /** 同步保存队列、活动任务和有限终态历史，确保进程终止前状态可恢复。 */
    private fun persistQueue() {
        queuePreferences.edit()
            .putInt(KEY_VERSION, QUEUE_VERSION)
            .putString(KEY_QUEUED, GSON.toJson(queuedRequests))
            .putString(KEY_HISTORY, GSON.toJson(completedRequests.takeLast(32)))
            .apply {
                if (activeRequest == null) remove(KEY_ACTIVE)
                else putString(KEY_ACTIVE, GSON.toJson(activeRequest))
            }
            .commit()
    }

    private fun releaseWakeLock() {
        if (wakeLockAcquired && wakeLock.isHeld) wakeLock.release()
        wakeLockAcquired = false
    }

}
