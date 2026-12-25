package io.legado.app.data.repository

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceCheckRecord
import io.legado.app.domain.gateway.BookSourceCheckFailure
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.usecase.BookSourceCheckEffectiveStatus
import io.legado.app.domain.usecase.BookSourceCheckSnapshot
import io.legado.app.domain.usecase.BookSourceCheckStage
import io.legado.app.domain.usecase.behaviorFingerprint
import io.legado.app.domain.usecase.resolveEffectiveCheckStatus
import io.legado.app.utils.GSON

/** 将 Room 检测记录恢复为领域快照；未知历史状态按失败处理。 */
fun BookSourceCheckRecord.toSnapshot(): BookSourceCheckSnapshot = BookSourceCheckSnapshot(
    status = parseStatus(overallStatus),
    detail = errorMessage,
    stageStatuses = mapOfNotNull(
        BookSourceCheckStage.Search to searchStatus,
        BookSourceCheckStage.Explore to exploreStatus,
        BookSourceCheckStage.Info to infoStatus,
        BookSourceCheckStage.Toc to tocStatus,
        BookSourceCheckStage.Content to contentStatus,
        BookSourceCheckStage.SearchInfo to searchInfoStatus,
        BookSourceCheckStage.ExploreInfo to exploreInfoStatus,
        BookSourceCheckStage.SearchToc to searchTocStatus,
        BookSourceCheckStage.ExploreToc to exploreTocStatus,
        BookSourceCheckStage.SearchContent to searchContentStatus,
        BookSourceCheckStage.ExploreContent to exploreContentStatus,
        BookSourceCheckStage.Login to loginStatus,
    ).mapValues { parseStatus(it.value) },
    sourceFingerprint = sourceFingerprint,
    resolvedUrl = resolvedUrl,
    keyword = keyword,
    settingsFingerprint = settingsJson,
    checkedAt = checkedAt,
)

/** 将领域检测快照写入 Room 记录，保留行为指纹、关键词、设置指纹和最终响应地址。 */
fun BookSourceCheckSnapshot.toRecord(
    source: BookSource,
    keyword: String = this.keyword,
    settingsJson: String = this.settingsFingerprint,
): BookSourceCheckRecord = BookSourceCheckRecord(
    sourceUrl = source.bookSourceUrl,
    checkedAt = if (checkedAt > 0L) checkedAt else System.currentTimeMillis(),
    sourceFingerprint = sourceFingerprint?.takeIf(String::isNotBlank) ?: source.behaviorFingerprint(),
    overallStatus = status.name,
    searchStatus = stageStatuses[BookSourceCheckStage.Search]?.name,
    exploreStatus = stageStatuses[BookSourceCheckStage.Explore]?.name,
    infoStatus = stageStatuses[BookSourceCheckStage.Info]?.name,
    tocStatus = stageStatuses[BookSourceCheckStage.Toc]?.name,
    contentStatus = stageStatuses[BookSourceCheckStage.Content]?.name,
    searchInfoStatus = stageStatuses[BookSourceCheckStage.SearchInfo]?.name,
    exploreInfoStatus = stageStatuses[BookSourceCheckStage.ExploreInfo]?.name,
    searchTocStatus = stageStatuses[BookSourceCheckStage.SearchToc]?.name,
    exploreTocStatus = stageStatuses[BookSourceCheckStage.ExploreToc]?.name,
    searchContentStatus = stageStatuses[BookSourceCheckStage.SearchContent]?.name,
    exploreContentStatus = stageStatuses[BookSourceCheckStage.ExploreContent]?.name,
    loginStatus = stageStatuses[BookSourceCheckStage.Login]?.name,
    responseTime = source.respondTime,
    errorMessage = detail,
    keyword = keyword,
    settingsJson = settingsJson,
    resolvedUrl = resolvedUrl,
)

private fun parseStatus(value: String): BookSourceCheckEffectiveStatus =
    runCatching { BookSourceCheckEffectiveStatus.valueOf(value) }
        .getOrDefault(BookSourceCheckEffectiveStatus.Failed)

private fun <K, V> mapOfNotNull(vararg pairs: Pair<K, V?>): Map<K, V> =
    pairs.mapNotNull { (key, value) -> value?.let { key to it } }.toMap()

/** 将网关检测状态映射为领域有效状态。 */
fun BookSourceCheckStatus.toEffectiveStatus(): BookSourceCheckEffectiveStatus = when (this) {
    BookSourceCheckStatus.Pending -> BookSourceCheckEffectiveStatus.Pending
    BookSourceCheckStatus.Running -> BookSourceCheckEffectiveStatus.Running
    BookSourceCheckStatus.Succeeded -> BookSourceCheckEffectiveStatus.Succeeded
    BookSourceCheckStatus.Failed -> BookSourceCheckEffectiveStatus.Failed
    BookSourceCheckStatus.Cancelled -> BookSourceCheckEffectiveStatus.Cancelled
    BookSourceCheckStatus.Expired -> BookSourceCheckEffectiveStatus.Expired
}

/** 将领域有效状态映射为网关检测状态。 */
fun BookSourceCheckEffectiveStatus.toGatewayStatus(): BookSourceCheckStatus = when (this) {
    BookSourceCheckEffectiveStatus.Pending -> BookSourceCheckStatus.Pending
    BookSourceCheckEffectiveStatus.Running -> BookSourceCheckStatus.Running
    BookSourceCheckEffectiveStatus.Succeeded -> BookSourceCheckStatus.Succeeded
    BookSourceCheckEffectiveStatus.Failed -> BookSourceCheckStatus.Failed
    BookSourceCheckEffectiveStatus.Cancelled -> BookSourceCheckStatus.Cancelled
    BookSourceCheckEffectiveStatus.Expired -> BookSourceCheckStatus.Expired
}

/** 将网关检测结果转为领域快照。 */
fun BookSourceCheckResult.toSnapshot(): BookSourceCheckSnapshot = BookSourceCheckSnapshot(
    status = status.toEffectiveStatus(),
    detail = detail,
    stageStatuses = stageStatuses.mapValues { it.value.toEffectiveStatus() },
    sourceFingerprint = sourceFingerprint,
    resolvedUrl = resolvedUrl,
    keyword = keyword,
    settingsFingerprint = settingsFingerprint,
    checkedAt = checkedAt,
)

/** 将领域快照转为网关检测结果。 */
fun BookSourceCheckSnapshot.toGatewayResult(
    failure: BookSourceCheckFailure? = null,
): BookSourceCheckResult = BookSourceCheckResult(
    status = status.toGatewayStatus(),
    failure = failure ?: if (status == BookSourceCheckEffectiveStatus.Failed) {
        BookSourceCheckFailure.CheckFailed
    } else {
        null
    },
    detail = detail,
    stageStatuses = stageStatuses.mapValues { it.value.toGatewayStatus() },
    sourceFingerprint = sourceFingerprint,
    resolvedUrl = resolvedUrl,
    keyword = keyword,
    settingsFingerprint = settingsFingerprint,
    checkedAt = checkedAt,
)

/** 将持久化检测记录直接恢复为网关检测结果。 */
fun BookSourceCheckRecord.toGatewayResult(): BookSourceCheckResult =
    toSnapshot().toGatewayResult()

/** 将网关检测结果写入 Room 记录。 */
fun BookSourceCheckResult.toRecord(
    source: BookSource,
    keyword: String = this.keyword,
    settingsJson: String = this.settingsFingerprint,
): BookSourceCheckRecord = toSnapshot().toRecord(
    source = source,
    keyword = keyword,
    settingsJson = settingsJson,
)

/** 生成归一化后的校验设置指纹，供结果过期比对和队列去重使用。 */
fun CheckSourceSettings.toSettingsFingerprint(): String = GSON.toJson(normalized())

/** 结合当前书源行为指纹解析有效检测状态，不一致时映射为 [BookSourceCheckStatus.Expired]。 */
fun resolveEffectiveCheckResult(
    result: BookSourceCheckResult,
    source: BookSource,
    expectedKeyword: String? = null,
    expectedSettingsFingerprint: String? = null,
): BookSourceCheckResult {
    val effectiveStatus = resolveEffectiveCheckStatus(
        snapshot = result.toSnapshot(),
        currentSourceFingerprint = source.behaviorFingerprint(),
        expectedKeyword = expectedKeyword,
        expectedSettingsFingerprint = expectedSettingsFingerprint,
    )?.toGatewayStatus() ?: return result
    return if (effectiveStatus == result.status) {
        result
    } else {
        result.copy(status = effectiveStatus)
    }
}
