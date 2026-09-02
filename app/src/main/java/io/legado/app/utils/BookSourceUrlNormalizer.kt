package io.legado.app.utils

import java.net.URI
import java.util.Locale

data class BookSourceUrlIdentity(
    val normalizedUrl: String,
    val host: String,
)

/**
 * 构造导入阶段用于判重的比较身份。
 * 返回值不会写回 bookSourceUrl，因为该字段是书籍、Cookie、变量和缓存使用的存储关联键。
 * 因此，`##@名称` 之类的 URL 标记只在比较时移除，不会改写原始书源地址。
 */
fun normalizeBookSourceUrl(value: String): BookSourceUrlIdentity? {
    val cleaned = value
        .filterNot { it.isWhitespace() || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
        .replace('＃', '#')
        .replace("\\://", "://")
        .replace(Regex("(?:已校验|已验证|已整理)$"), "")
        .substringBefore("##")
        .substringBefore("#")
        .trimEnd('/')
    if (cleaned.isEmpty()) return null
    // 旧书源可能使用显示名称作为 bookSourceUrl。只有看起来像 URL 的值参与
    // URL 身份比较；任意自定义主键都必须按原文保存，不能猜测成主机名。
    val hasExplicitScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*://").containsMatchIn(cleaned)
    val withoutScheme = cleaned.substringAfter("://", cleaned)
    val looksLikeHost = withoutScheme.startsWith("[") ||
        withoutScheme.substringBefore('/').substringBefore('?').contains('.')
    if (!hasExplicitScheme && !looksLikeHost) return null
    if (cleaned.contains(Regex("^https\\?://", RegexOption.IGNORE_CASE)) ||
        cleaned.contains("(?!") || cleaned.contains(".*")
    ) return null
    val parseValue = if (hasExplicitScheme) cleaned else "https://$cleaned"
    val uri = runCatching { URI(parseValue) }.getOrNull() ?: return null
    val scheme = uri.scheme ?: return null
    val authority = uri.rawAuthority?.substringAfterLast('@') ?: return null
    val authorityHost = authority.substringBefore('/').substringBefore('?')
        .substringAfterLast('@')
    val host = when {
        authorityHost.startsWith("[") -> authorityHost.substringBefore(']').trimStart('[')
        else -> authorityHost.substringBeforeLast(':').takeIf {
            authorityHost.count { char -> char == ':' } == 1
        } ?: authorityHost
    }.lowercase(Locale.ROOT)
    if (host.isEmpty()) return null
    // bookSourceUrl 仅作为书源身份，不是请求地址；身份比较只保留协议、主机和显式端口，
    // 忽略路径、查询、Fragment 及认证信息。
    val normalizedAuthority = buildString {
        if (host.contains(':')) append('[').append(host).append(']') else append(host)
        if (uri.port != -1) append(':').append(uri.port)
    }
    val normalized = scheme.lowercase(Locale.ROOT) + "://" + normalizedAuthority
    return BookSourceUrlIdentity(normalized, host)
}

/**
 * 返回导入文件内部判重使用的键。
 * URL 型标识按规范化地址比较；名称型标识按原始值比较，避免猜测其网络含义。
 */
fun bookSourceImportDuplicateKey(value: String): String =
    normalizeBookSourceUrl(value)?.normalizedUrl ?: value

/** 识别不能作为书源地址保存的正则式地址写法。 */
fun isInvalidBookSourceImportPattern(value: String): Boolean =
    value.contains(Regex("^https\\?://", RegexOption.IGNORE_CASE)) ||
        value.contains("(?!") || value.contains(".*")

/** 普通自定义书源主键，不参与 URL 规范化但可作为稳定存储键。 */
fun isCustomBookSourceKey(value: String): Boolean {
    val key = value.trim()
    if (key.isEmpty() || isInvalidBookSourceImportPattern(key)) return false
    if (key.any { it.isWhitespace() || it.isISOControl() }) return false
    if (Regex("^[A-Za-z][A-Za-z0-9+.-]*://").containsMatchIn(key)) return false
    // 历史数据允许使用任意无空白的自定义标识（包括中文、点号和下划线）。
    // 仅排除明显属于 URL/模板语法的值，避免破坏旧书源主键兼容性。
    // 自定义书源键允许使用 # 后缀（例如 DQuestQBall#001）。
    // 这类值不是 URL，不应因为片段分隔符而被误判为无效地址。
    return !key.contains('/') && !key.contains('?')
}

enum class BookSourceUrlConflict {
    None, Exact, Normalized, SameHost, Invalid
}

fun classifyBookSourceUrlConflict(
    incoming: String,
    existingUrls: Collection<String>,
): BookSourceUrlConflict {
    existingUrls.forEach { if (it == incoming) return BookSourceUrlConflict.Exact }
    val incomingIdentity = normalizeBookSourceUrl(incoming)
        ?: return if (isCustomBookSourceKey(incoming)) {
            BookSourceUrlConflict.None
        } else {
            BookSourceUrlConflict.Invalid
        }
    val existingIdentities = existingUrls.mapNotNull(::normalizeBookSourceUrl)
    if (existingIdentities.any { it.normalizedUrl == incomingIdentity.normalizedUrl }) {
        return BookSourceUrlConflict.Normalized
    }
    if (existingIdentities.any { it.host == incomingIdentity.host }) return BookSourceUrlConflict.SameHost
    return BookSourceUrlConflict.None
}
