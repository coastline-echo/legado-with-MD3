package io.legado.app.domain.usecase

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

enum class BookSourceDedupScanOutcome {
    Completed,
    Cancelled,
    Failed,
    Discarded,
}

data class BookSourceDedupScanCoordinatorState(
    val isScanning: Boolean = false,
    val progress: BookSourceScanProgress? = null,
    val partialGroups: List<PersistedBookSourceDedupGroup> = emptyList(),
    val completedGroups: List<PersistedBookSourceDedupGroup>? = null,
    val lastOutcome: BookSourceDedupScanOutcome? = null,
    val version: Long = 0L,
)

/**
 * 应用级去重扫描协调器：
 * 脱离单个 ViewModel 生命周期运行，离开去重页后仍继续扫描并持久化断点与结果，不使用 WorkManager。
 */
class BookSourceDedupScanCoordinator(
    private val runner: BookSourceDedupScanRunner,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val _state = MutableStateFlow(BookSourceDedupScanCoordinatorState())
    val state = _state.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val errors = _errors.asSharedFlow()

    private val coordinatorMutex = Mutex()
    private val runIdCounter = AtomicLong(0L)
    private var scanJob: Job? = null

    fun startScan(resumeFromCheckpoint: Boolean = true) {
        scope.launch {
            coordinatorMutex.withLock {
                if (scanJob?.isActive == true) return@withLock
                scanJob?.cancelAndJoin()
                val runId = runIdCounter.incrementAndGet()
                _state.update {
                    it.copy(
                        isScanning = true,
                        progress = BookSourceScanProgress(BookSourceScanPhase.Indexing, 0, 0),
                        partialGroups = emptyList(),
                    )
                }
                scanJob = scope.launch {
                    runCatching {
                        runner.run(
                            resumeFromCheckpoint = resumeFromCheckpoint,
                            onProgress = { progress ->
                                if (runIdCounter.get() == runId) {
                                    _state.update { it.copy(progress = progress) }
                                }
                            },
                            onPartialGroups = { partial ->
                                if (runIdCounter.get() == runId) {
                                    _state.update { it.copy(partialGroups = partial) }
                                }
                            },
                        )
                    }.onSuccess { slimGroups ->
                        if (runIdCounter.get() == runId) {
                            _state.update {
                                it.copy(
                                    isScanning = false,
                                    progress = null,
                                    partialGroups = emptyList(),
                                    completedGroups = slimGroups,
                                    lastOutcome = BookSourceDedupScanOutcome.Completed,
                                    version = it.version + 1,
                                )
                            }
                        }
                    }.onFailure { error ->
                        if (runIdCounter.get() != runId) return@onFailure
                        if (error is CancellationException) {
                            _state.update {
                                it.copy(
                                    isScanning = false,
                                    progress = null,
                                    partialGroups = emptyList(),
                                    completedGroups = null,
                                    lastOutcome = BookSourceDedupScanOutcome.Cancelled,
                                    version = it.version + 1,
                                )
                            }
                        } else {
                            _state.update {
                                it.copy(
                                    isScanning = false,
                                    progress = null,
                                    partialGroups = emptyList(),
                                    completedGroups = null,
                                    lastOutcome = BookSourceDedupScanOutcome.Failed,
                                    version = it.version + 1,
                                )
                            }
                            _errors.tryEmit(error.localizedMessage ?: error.javaClass.simpleName)
                        }
                    }
                }
            }
        }
    }

    fun cancelScan() {
        val currentJob = scanJob
        currentJob?.cancel()
        scope.launch {
            coordinatorMutex.withLock {
                currentJob?.join()
            }
        }
    }

    suspend fun discardCheckpoint() {
        coordinatorMutex.withLock {
            scanJob?.cancelAndJoin()
            runner.discardCheckpoint()
            _state.update {
                it.copy(
                    lastOutcome = BookSourceDedupScanOutcome.Discarded,
                    version = it.version + 1,
                )
            }
        }
    }

    suspend fun loadPersistedSnapshot(): PersistedBookSourceDedupScan? = runner.loadPersistedSnapshot()

    suspend fun isSignatureStale(persistedSignature: String): Boolean =
        runner.isSignatureStale(persistedSignature)

    suspend fun loadPersisted(): PersistedBookSourceDedupScan? = runner.loadPersisted()
}
