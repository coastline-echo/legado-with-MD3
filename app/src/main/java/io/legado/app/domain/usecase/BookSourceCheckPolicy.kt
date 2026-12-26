package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSource
import io.legado.app.utils.GSON
import io.legado.app.utils.normalizeBookSourceIdentity
import java.security.MessageDigest

/** 书源校验的细粒度阶段标识。 */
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

/** 书源校验的有效状态（含指纹比对后的 Expired 语义）。 */
enum class BookSourceCheckEffectiveStatus(val isTerminal: Boolean) {
    Pending(false),
    Running(false),
    Succeeded(true),
    Failed(true),
    Cancelled(true),
    Expired(true),
}

/** 单条书源校验结果快照，用于增量合并、过期检测与去重评分。 */
data class BookSourceCheckSnapshot(
    val status: BookSourceCheckEffectiveStatus,
    val detail: String? = null,
    val stageStatuses: Map<BookSourceCheckStage, BookSourceCheckEffectiveStatus> = emptyMap(),
    val sourceFingerprint: String? = null,
    val resolvedUrl: String? = null,
    val keyword: String = "",
    val settingsFingerprint: String = "",
    val checkedAt: Long = 0L,
)

private val SHA256_HEX_CHARS = "0123456789abcdef".toCharArray()

/** 将字节数组零额外 Formatter 分配地编码为小写十六进制字符串。 */
internal fun ByteArray.toLowerHexString(): String {
    val chars = CharArray(size * 2)
    for (i in indices) {
        val value = this[i].toInt() and 0xFF
        chars[i * 2] = SHA256_HEX_CHARS[value ushr 4]
        chars[i * 2 + 1] = SHA256_HEX_CHARS[value and 0x0F]
    }
    return String(chars)
}

/**
 * 计算仅包含网络请求与规则解析行为字段的稳定 SHA-256 指纹。
 *
 * - 保留规范化请求地址（含 path / query / fragment），确保请求地址变化会触发过期；
 * - 明确排除展示与组织字段（名称、分组、排序、启停、权重、注释、更新时间、响应时间），
 *   避免仅修改名称或分组时误将历史校验结果标记为过期。
 */
fun BookSource.behaviorFingerprint(): String {
    val requestIdentity = normalizeBookSourceIdentity(bookSourceUrl)?.canonicalUrl
        ?: bookSourceUrl.trim()
    val payload = GSON.toJson(
        listOf(
            requestIdentity,
            searchUrl,
            exploreUrl,
            exploreScreen,
            bookUrlPattern,
            ruleSearch,
            ruleExplore,
            ruleBookInfo,
            ruleToc,
            ruleContent,
            ruleReview,
            coverDecodeJs,
            loginUrl,
            loginUi,
            loginCheckJs,
            header,
            jsLib,
            enabledCookieJar,
            concurrentRate,
            bookSourceType,
            eventListener,
            customButton,
            homepageModules,
        )
    )
    return MessageDigest.getInstance("SHA-256")
        .digest(payload.toByteArray(Charsets.UTF_8))
        .toLowerHexString()
}

/** 从待提交检测队列中移除已在执行或已在等待队列中的书源 ID。 */
fun deduplicateBookSourceCheckIds(
    requestedIds: Set<String>,
    activeIds: Set<String>,
    queuedIds: Set<String>,
): Set<String> = requestedIds - activeIds - queuedIds

/** 判断持久化或内存中的检测快照是否因行为指纹、关键词或设置变化而过期。 */
fun isBookSourceCheckSnapshotStale(
    snapshot: BookSourceCheckSnapshot,
    currentSourceFingerprint: String,
    expectedKeyword: String? = null,
    expectedSettingsFingerprint: String? = null,
): Boolean {
    if (snapshot.sourceFingerprint.isNullOrBlank()) return true
    if (snapshot.sourceFingerprint != currentSourceFingerprint) return true
    if (!expectedKeyword.isNullOrBlank() && snapshot.keyword.isNotBlank() && snapshot.keyword != expectedKeyword) {
        return true
    }
    if (!expectedSettingsFingerprint.isNullOrBlank() &&
        snapshot.settingsFingerprint.isNotBlank() &&
        snapshot.settingsFingerprint != expectedSettingsFingerprint
    ) {
        return true
    }
    return false
}

/** 解析书源当前的有效校验状态：非终态保持原样，过期终态映射为 [BookSourceCheckEffectiveStatus.Expired]。 */
fun resolveEffectiveCheckStatus(
    snapshot: BookSourceCheckSnapshot?,
    currentSourceFingerprint: String,
    expectedKeyword: String? = null,
    expectedSettingsFingerprint: String? = null,
): BookSourceCheckEffectiveStatus? {
    if (snapshot == null) return null
    if (!snapshot.status.isTerminal) return snapshot.status
    return if (
        isBookSourceCheckSnapshotStale(
            snapshot = snapshot,
            currentSourceFingerprint = currentSourceFingerprint,
            expectedKeyword = expectedKeyword,
            expectedSettingsFingerprint = expectedSettingsFingerprint,
        )
    ) {
        BookSourceCheckEffectiveStatus.Expired
    } else {
        snapshot.status
    }
}

/**
 * 启动增量批量检测时的状态合并：
 * 仅将本次选中的 [batchIds] 重置为 Pending，完整保留未选中书源的历史结果。
 */
fun mergeIncrementalCheckSnapshots(
    existing: Map<String, BookSourceCheckSnapshot>,
    batchIds: Set<String>,
): Map<String, BookSourceCheckSnapshot> =
    existing + batchIds.associateWith {
        BookSourceCheckSnapshot(status = BookSourceCheckEffectiveStatus.Pending)
    }

/**
 * 批量检测结束或被取消时的终态收敛：
 * - [batchIds] 中已完成的项保留原结果；
 * - [batchIds] 中未完成项按 [completedNormally] 标记为 Cancelled 或 Failed；
 * - 未在 [batchIds] 中的其他书源结果原样保留。
 */
fun finalizeInterruptedCheckSnapshots(
    existing: Map<String, BookSourceCheckSnapshot>,
    batchIds: Set<String>,
    completedNormally: Boolean,
): Map<String, BookSourceCheckSnapshot> {
    val fallbackStatus = if (completedNormally) {
        BookSourceCheckEffectiveStatus.Failed
    } else {
        BookSourceCheckEffectiveStatus.Cancelled
    }
    return existing.mapValues { (id, snapshot) ->
        if (id !in batchIds || snapshot.status.isTerminal) {
            snapshot
        } else {
            snapshot.copy(status = fallbackStatus)
        }
    }
}
