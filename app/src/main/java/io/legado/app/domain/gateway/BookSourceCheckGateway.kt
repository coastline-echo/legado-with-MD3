package io.legado.app.domain.gateway

import io.legado.app.domain.usecase.BookSourceCheckStage
import kotlinx.coroutines.flow.StateFlow

enum class BookSourceCheckStatus(val isTerminal: Boolean) {
    Pending(false),
    Running(false),
    Succeeded(true),
    Failed(true),
    Cancelled(true),
    Expired(true),
}

enum class BookSourceCheckFailure {
    CheckFailed,
    SourceMissing,
    SaveFailed,
    Incomplete,
}

data class BookSourceCheckResult(
    val status: BookSourceCheckStatus,
    val failure: BookSourceCheckFailure? = null,
    val detail: String? = null,
    val stageStatuses: Map<BookSourceCheckStage, BookSourceCheckStatus> = emptyMap(),
    val sourceFingerprint: String? = null,
    val resolvedUrl: String? = null,
    val keyword: String = "",
    val settingsFingerprint: String = "",
    val checkedAt: Long = 0L,
)

data class BookSourceCheckState(
    val isRunning: Boolean = false,
    val total: Int = 0,
    val completed: Int = 0,
    val currentSourceName: String = "",
    val results: Map<String, BookSourceCheckResult> = emptyMap(),
    val checkedSourceIds: Set<String> = emptySet(),
) {
    val succeededCount: Int
        get() = checkedSourceIds.count { results[it]?.status == BookSourceCheckStatus.Succeeded }

    val failedCount: Int
        get() = checkedSourceIds.count { results[it]?.status == BookSourceCheckStatus.Failed }

    val cancelledCount: Int
        get() = checkedSourceIds.count { results[it]?.status == BookSourceCheckStatus.Cancelled }
}

interface BookSourceCheckGateway {
    val state: StateFlow<BookSourceCheckState>
    suspend fun check(
        sourceIds: Set<String>,
        keyword: String,
        settingsOverride: CheckSourceSettings? = null,
    )
    suspend fun clearResults(sourceIds: Set<String>)
    suspend fun refreshExpiration(sourceIds: Set<String> = emptySet())
}
