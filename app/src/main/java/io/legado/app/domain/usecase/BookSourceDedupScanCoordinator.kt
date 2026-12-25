package io.legado.app.domain.usecase

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BookSourceDedupScanCoordinatorState(
    val isScanning: Boolean = false,
    val progress: BookSourceScanProgress? = null,
    val partialGroups: List<BookSourceCandidateGroup> = emptyList(),
    val lastCompletedGroups: List<BookSourceCandidateGroup>? = null,
    val lastError: String? = null,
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

    private var scanJob: Job? = null

    fun startScan(resumeFromCheckpoint: Boolean = true) {
        if (scanJob?.isActive == true) return
        _state.update {
            it.copy(
                isScanning = true,
                progress = BookSourceScanProgress(BookSourceScanPhase.Indexing, 0, 0),
                partialGroups = emptyList(),
                lastError = null,
            )
        }
        scanJob = scope.launch {
            runCatching {
                runner.run(
                    resumeFromCheckpoint = resumeFromCheckpoint,
                    onProgress = { progress ->
                        _state.update { it.copy(progress = progress) }
                    },
                    onPartialGroups = { partial ->
                        _state.update { it.copy(partialGroups = partial) }
                    },
                )
            }.onSuccess { groups ->
                _state.update {
                    it.copy(
                        isScanning = false,
                        progress = null,
                        partialGroups = emptyList(),
                        lastCompletedGroups = groups,
                        lastError = null,
                        version = it.version + 1,
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) {
                    _state.update {
                        it.copy(
                            isScanning = false,
                            progress = null,
                            partialGroups = emptyList(),
                            version = it.version + 1,
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            isScanning = false,
                            progress = null,
                            partialGroups = emptyList(),
                            lastError = error.localizedMessage ?: error.javaClass.simpleName,
                            version = it.version + 1,
                        )
                    }
                }
            }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
    }

    suspend fun discardCheckpoint() {
        runner.discardCheckpoint()
        _state.update { it.copy(version = it.version + 1) }
    }

    suspend fun loadPersisted(): PersistedBookSourceDedupScan? = runner.loadPersisted()
}
