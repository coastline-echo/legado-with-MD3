package io.legado.app.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import io.legado.app.data.repository.BookSourceDedupScanRepository
import io.legado.app.domain.usecase.BookSourceDedupUseCase
import org.koin.core.context.GlobalContext

/**
 * 书源去重扫描 Worker，使用 WorkManager 替代前台 Service。
 * 支持后台执行、自动重试、进度持久化和取消恢复。
 */
class BookSourceDedupScanWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val useCase: BookSourceDedupUseCase by lazy { GlobalContext.get().get() }
    private val repository: BookSourceDedupScanRepository by lazy { GlobalContext.get().get() }

    override suspend fun doWork(): Result = dedupRunResultToWorkResult(
        BookSourceDedupScanRunner(
            currentSourceSignature = useCase::currentSourceSignature,
            scan = { checkpoint, onCheckpoint, onPartialGroups, onProgress ->
                useCase.scan(checkpoint = checkpoint, onCheckpoint = onCheckpoint, onPartialGroups = onPartialGroups, onProgress = onProgress)
            },
            repository = repository,
        ).run(),
        runAttemptCount,
    )
    companion object {
        private const val MANUAL_WORK_NAME = "book_source_dedup_scan_manual"
        private const val WORK_TAG = "BookSourceDedupScan"
        internal fun manualWorkNameForTest(): String = MANUAL_WORK_NAME

    /** 取消当前扫描任务。 */
    fun cancel(context: Context) {
        val workManager = androidx.work.WorkManager.getInstance(context)
        workManager.cancelUniqueWork(MANUAL_WORK_NAME)
    }

    /** 立即触发一次性扫描（用于用户手动点击扫描）。 */
    fun enqueueOnce(context: Context) {
        val workManager = androidx.work.WorkManager.getInstance(context)
        val constraints = androidx.work.Constraints.Builder()
            .setRequiredNetworkType(androidx.work.NetworkType.NOT_REQUIRED)
            .build()

        val workRequest = androidx.work.OneTimeWorkRequestBuilder<BookSourceDedupScanWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                30,
                java.util.concurrent.TimeUnit.SECONDS,
            )
            .addTag(WORK_TAG)
            .build()

        workManager.enqueueUniqueWork(
            MANUAL_WORK_NAME,
            androidx.work.ExistingWorkPolicy.KEEP,
            workRequest
        )
    }
    }
}

internal fun shouldRetryDedupScan(runAttemptCount: Int): Boolean = runAttemptCount < 3

internal fun dedupRunResultToWorkResult(
    result: BookSourceDedupScanRunner.RunResult,
    runAttemptCount: Int,
): ListenableWorker.Result = when (result) {
    BookSourceDedupScanRunner.RunResult.Completed -> ListenableWorker.Result.success()
    BookSourceDedupScanRunner.RunResult.Cancelled -> ListenableWorker.Result.success()
    BookSourceDedupScanRunner.RunResult.Failed -> if (shouldRetryDedupScan(runAttemptCount)) ListenableWorker.Result.retry() else ListenableWorker.Result.failure()
}

internal fun shouldPersistDedupProgress(lastPersistAt: Long, now: Long, completed: Int, total: Int): Boolean =
    now - lastPersistAt >= 300L || completed >= total
