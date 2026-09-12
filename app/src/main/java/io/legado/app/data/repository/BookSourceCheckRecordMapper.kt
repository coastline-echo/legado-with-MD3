package io.legado.app.data.repository

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceCheckRecord
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckStage
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.utils.GSON
import java.security.MessageDigest
import java.net.URI
import java.util.Locale

/** 仅包含影响网络请求和规则解析的字段；名称、分组、排序等展示字段不会使结果过期。 */
internal fun BookSource.behaviorFingerprint(): String {
    val payload = GSON.toJson(
        listOf(
            // 指纹保留请求地址（包括路径和查询参数）。去重身份虽然忽略这些部分，
            // 但地址变化必须使网络检测结果失效。
            requestAddressFingerprint(bookSourceUrl),
            searchUrl, exploreUrl, exploreScreen, bookUrlPattern,
            ruleSearch, ruleExplore, ruleBookInfo, ruleToc, ruleContent,
            ruleReview, coverDecodeJs,
            loginUrl, loginUi, loginCheckJs, header, jsLib, enabledCookieJar,
            concurrentRate, bookSourceType,
            // 这些开关和脚本会改变请求执行或规则回调；名称、分组、排序、启用状态等展示字段不参与指纹。
            eventListener, customButton, homepageModules,
        )
    )
    return MessageDigest.getInstance("SHA-256")
        .digest(payload.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

private fun requestAddressFingerprint(value: String): String {
    val cleaned = value.trim().substringBefore("##").substringBefore("#").trimEnd('/')
    val uri = runCatching { URI(cleaned) }.getOrNull() ?: return cleaned
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return cleaned
    val host = uri.host?.lowercase(Locale.ROOT) ?: return cleaned
    val authority = buildString {
        append(host)
        if (uri.port != -1) append(':').append(uri.port)
    }
    return buildString {
        append(scheme).append("://").append(authority)
        append(uri.rawPath.orEmpty())
        uri.rawQuery?.let { append('?').append(it) }
    }.trimEnd('/')
}

/** 将 Room 检测记录恢复为领域结果；未知历史状态按失败处理。 */
internal fun BookSourceCheckRecord.toDomain(): BookSourceCheckResult = BookSourceCheckResult(
    status = status(overallStatus),
    detail = errorMessage,
    sourceFingerprint = sourceFingerprint,
    resolvedUrl = resolvedUrl,
    keyword = keyword,
    settingsFingerprint = settingsJson,
    checkedAt = checkedAt,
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
    ).mapValues { status(it.value) },
)

/** 将领域检测结果写入 Room，保留关键词、设置指纹和最终响应地址。 */
internal fun BookSourceCheckResult.toRecord(
    source: BookSource,
    keyword: String,
    settingsJson: String,
): BookSourceCheckRecord = BookSourceCheckRecord(
    sourceUrl = source.bookSourceUrl,
    checkedAt = System.currentTimeMillis(),
    sourceFingerprint = source.behaviorFingerprint(),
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
)

private fun status(value: String): BookSourceCheckStatus =
    runCatching { BookSourceCheckStatus.valueOf(value) }
        .getOrDefault(BookSourceCheckStatus.Failed)

private fun <K, V> mapOfNotNull(vararg pairs: Pair<K, V?>): Map<K, V> =
    pairs.mapNotNull { (key, value) -> value?.let { key to it } }.toMap()
