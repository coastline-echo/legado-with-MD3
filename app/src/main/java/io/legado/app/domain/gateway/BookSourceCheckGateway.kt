package io.legado.app.domain.gateway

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

enum class BookSourceCheckStage {
    Search,
    Explore,
    Info,
    Toc,
    Content,
    SearchInfo,
    ExploreInfo,
    SearchToc,
    ExploreToc,
    SearchContent,
    ExploreContent,
    Login,
}

data class BookSourceCheckResult(
    /** 当前检测总状态；过期表示书源或检测条件已变化，需重新检测。 */
    val status: BookSourceCheckStatus,
    val failure: BookSourceCheckFailure? = null,
    val detail: String? = null,
    val stageStatuses: Map<BookSourceCheckStage, BookSourceCheckStatus> = emptyMap(),
    val sourceFingerprint: String? = null,
    /** 最近一次检测阶段实际访问到的最终地址；仅作去重弱证据，不替换书源主键。 */
    val resolvedUrl: String? = null,
    /** 生成本次结果时实际使用的关键词。 */
    val keyword: String = "",
    /** 生成本次结果时检测设置的指纹，用于识别条件变化。 */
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
    suspend fun check(sourceIds: Set<String>, keyword: String)
    suspend fun clearResults(sourceIds: Set<String>)
}
