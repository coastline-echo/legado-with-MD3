package io.legado.app.domain.usecase

import io.legado.app.domain.gateway.BookSourceCheckResult

/**
 * 从检测请求中移除当前运行任务和等待队列已经覆盖的书源。
 * 请求本身仍可携带相同的 keyword/options；同一 sourceUrl 在队列中只保留一次。
 */
internal fun deduplicateBookSourceCheckIds(
    requestedIds: Set<String>,
    activeIds: Set<String>,
    queuedIds: Set<String>,
): Set<String> = requestedIds - activeIds - queuedIds

/** 判断结果是否因书源、关键词或检测设置变化而失效。 */
internal fun isBookSourceCheckResultStale(
    result: BookSourceCheckResult,
    sourceFingerprint: String,
    expectedKeyword: String? = null,
    expectedSettingsFingerprint: String? = null,
): Boolean =
    result.sourceFingerprint == null ||
        result.sourceFingerprint != sourceFingerprint ||
        expectedKeyword?.let { result.keyword.isNotBlank() && result.keyword != it } == true ||
        expectedSettingsFingerprint?.let {
            result.settingsFingerprint.isNotBlank() && result.settingsFingerprint != it
        } == true
