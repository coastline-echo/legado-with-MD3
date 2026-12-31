package io.legado.app.utils

import java.net.IDN
import java.net.URI
import java.util.Locale

/**
 * 书源地址规范化后的分层身份：
 * - [canonicalUrl] 用于精确去重与规范化冲突判定（保留协议、有效端口、路径、查询参数及普通 fragment）；
 * - [siteUrl] 用于「同一地址、仅标注 fragment 不同」的弱关联判定（忽略普通 fragment）；
 * - [accessSite] 用于同协议+主机+有效端口的弱关联提示；
 * - [host] 用于同主机名不同端点的弱关联提示。
 *
 * 所有返回值仅用于比较与分组，绝不写回或覆盖 [io.legado.app.data.entities.BookSource.bookSourceUrl]。
 */
data class BookSourceUrlIdentity(
    val canonicalUrl: String,
    val siteUrl: String,
    val accessSite: String,
    val host: String,
)

enum class BookSourceUrlConflict {
    None,
    Exact,
    Normalized,
    SameHost,
    Invalid,
}

private val EXPLICIT_SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
private val INVALID_PATTERN_REGEX = Regex("^https\\?://", RegexOption.IGNORE_CASE)
private val REQUEST_WITHOUT_UA_REGEX = Regex("#requestWithoutUA$", RegexOption.IGNORE_CASE)
private val STATUS_SUFFIX_REGEX = Regex("(?:已校验|已验证|已整理)$")

/** 识别不能作为书源地址保存的正则式地址写法。 */
fun isInvalidBookSourceImportPattern(value: String): Boolean {
    val trimmed = value.trimStart()
    return INVALID_PATTERN_REGEX.containsMatchIn(trimmed) ||
        trimmed.substringBefore('?').contains("(?!") ||
        trimmed.substringBefore('?').contains(".*")
}

/** 普通自定义书源主键，不参与 URL 规范化但可作为稳定存储键。 */
fun isCustomBookSourceKey(value: String): Boolean {
    val key = value.trim()
    if (key.isEmpty() || isInvalidBookSourceImportPattern(key)) return false
    if (key.any { it.isWhitespace() || it.isISOControl() }) return false
    if (EXPLICIT_SCHEME_REGEX.containsMatchIn(key)) return false
    // 历史书源允许使用任意无空白自定义主键（含中文、点号、下划线及 # 后缀如 DQuestQBall#001），
    // 仅排除明显带有路径或查询参数的 URL 写法。
    return !key.contains('/') && !key.contains('?')
}

/**
 * 统一构造书源 URL 的比较身份（导入冲突与本地去重共用）。
 *
 * - 仅剥离明确书源标注（`##...`、全角 `＃...`、`#requestWithoutUA`、裸域名后的状态后缀）；
 * - 保留协议（区分 http/https）、非默认端口、路径（仅去末尾斜杠）、查询参数及普通 URL fragment；
 * - `canonicalUrl` 保留普通 fragment（主键层语义不变）；`siteUrl` 在此基础上忽略普通 fragment，
 *   供「同一地址、仅标注不同」的弱关联分组使用；
 * - 保持完整主机名，不将 `www.example.com` 与 `api.example.com` 合并；
 * - 非网络地址的自定义主键返回 `null`，避免被猜测成网络域名。
 */
fun normalizeBookSourceIdentity(value: String): BookSourceUrlIdentity? {
    val cleaned = stripBookSourceAnnotations(value) ?: return null
    if (isInvalidBookSourceImportPattern(cleaned)) return null

    val hasExplicitScheme = EXPLICIT_SCHEME_REGEX.containsMatchIn(cleaned)
    val withoutScheme = cleaned.substringAfter("://", cleaned)
    val authorityCandidate = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    val looksLikeHost = authorityCandidate.startsWith("[") || authorityCandidate.contains('.')
    if (!hasExplicitScheme && !looksLikeHost) return null

    val parseValue = if (hasExplicitScheme) cleaned else "https://$cleaned"
    val uri = runCatching { URI(parseValue) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
    if (uri.rawAuthority?.let { '@' in it || '%' in it } == true) return null
    val host = normalizeUriHost(uri) ?: return null
    val defaultPort = defaultPortForScheme(scheme)
    val explicitPort = resolveExplicitPort(uri) ?: return null
    val effectivePort = if (explicitPort == -1) defaultPort else explicitPort

    val authorityHost = if (host.contains(':')) "[$host]" else host
    val accessSite = buildString {
        append(scheme).append("://").append(authorityHost)
        if (effectivePort != null && effectivePort != defaultPort) {
            append(':').append(effectivePort)
        }
    }

    val normalizedPath = uri.rawPath.orEmpty().trimEnd('/')
    val rawQuery = uri.rawQuery?.takeIf(String::isNotEmpty)
    val rawFragment = uri.rawFragment?.takeIf(String::isNotEmpty)

    // siteUrl 忽略普通 fragment：HTTP 请求不携带 fragment，`#标注` 与 `##标注` 一样只是书源标记
    val siteUrl = buildString {
        append(accessSite)
        append(normalizedPath)
        if (rawQuery != null) append('?').append(rawQuery)
    }
    val canonicalUrl = if (rawFragment != null) "$siteUrl#$rawFragment" else siteUrl

    return BookSourceUrlIdentity(
        canonicalUrl = canonicalUrl,
        siteUrl = siteUrl,
        accessSite = accessSite,
        host = host,
    )
}

/**
 * 返回导入文件内部判重使用的键。
 * URL 型标识按规范化地址比较；自定义主键按去除首尾空白后的原始值比较。
 */
fun bookSourceImportDuplicateKey(value: String): String =
    normalizeBookSourceIdentity(value)?.canonicalUrl ?: value.trim()

/** 分类导入书源与本地已有书源地址列表之间的冲突级别。 */
fun classifyBookSourceUrlConflict(
    incoming: String,
    existingUrls: Collection<String>,
): BookSourceUrlConflict {
    if (existingUrls.any { it == incoming }) return BookSourceUrlConflict.Exact
    val incomingIdentity = normalizeBookSourceIdentity(incoming)
        ?: return if (isCustomBookSourceKey(incoming)) {
            BookSourceUrlConflict.None
        } else {
            BookSourceUrlConflict.Invalid
        }
    val existingIdentities = existingUrls.mapNotNull(::normalizeBookSourceIdentity)
    if (existingIdentities.any { it.canonicalUrl == incomingIdentity.canonicalUrl }) {
        return BookSourceUrlConflict.Normalized
    }
    if (existingIdentities.any { it.host == incomingIdentity.host }) {
        return BookSourceUrlConflict.SameHost
    }
    return BookSourceUrlConflict.None
}

private fun stripBookSourceAnnotations(value: String): String? {
    val raw = value.trim().replace("://\n", "://").replace("://\r\n", "://").replace("\\://", "://")
    val address = raw.substringBefore('#').substringBefore('＃').trimEnd()
    if (address.isBlank() || address.any {
            it.isWhitespace() || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()
        }) return null
    val compact = address + raw.substring(address.length).filterNot { it.isWhitespace() || it.isISOControl() }
    val withoutDoubleMarker = compact.substringBefore("##")
    val withoutFullWidthMarker = withoutDoubleMarker.substringBefore('＃')
    val withoutUaTag = withoutFullWidthMarker.replace(REQUEST_WITHOUT_UA_REGEX, "")
    // 裸域名后的状态词视为标注。路径、查询参数与普通 fragment 可能参与请求。
    val authorityOnly = withoutUaTag.substringAfter("://").none { it == '/' || it == '?' || it == '#' }
    val withoutStatusSuffix = if (!authorityOnly) {
        withoutUaTag
    } else {
        withoutUaTag.replace(STATUS_SUFFIX_REGEX, "")
    }
    val trimmed = withoutStatusSuffix.trimEnd('#')
    return trimmed.takeIf(String::isNotEmpty)
}

private fun normalizeUriHost(uri: URI): String? {
    val rawAuthorityHost = uri.host ?: uri.rawAuthority
        ?.substringAfterLast('@')
        ?.let { authority ->
            if (authority.startsWith('[')) {
                val endBracket = authority.indexOf(']')
                if (endBracket > 0) authority.substring(1, endBracket) else authority.trimStart('[')
            } else {
                authority.substringBeforeLast(':').takeIf { authority.count { c -> c == ':' } == 1 }
                    ?: authority
            }
        }
        ?: return null
    val hostWithoutZone = rawAuthorityHost.substringBefore('%').trim()
    val cleanedHost = hostWithoutZone.trimStart('[').trimEnd(']').lowercase(Locale.ROOT)
    if (cleanedHost.isEmpty()) return null
    return if (cleanedHost.contains(':')) {
        cleanedHost
    } else {
        runCatching { IDN.toASCII(cleanedHost).lowercase(Locale.ROOT) }.getOrDefault(cleanedHost)
    }
}

private fun defaultPortForScheme(scheme: String): Int? = when (scheme) {
    "http" -> 80
    "https" -> 443
    else -> null
}

/**
 * 解析显式端口号；未指定返回 `-1`，合法范围返回 `1..65535`，非法或 `:0` 返回 `null`。
 * 兼容 Java `URI` 对 IDN / 下划线主机将 `uri.port` 退化为 `-1` 的情况。
 */
private fun resolveExplicitPort(uri: URI): Int? {
    val uriPort = uri.port
    if (uriPort > 65535 || uriPort == 0) return null
    if (uriPort in 1..65535) return uriPort
    if (uri.host != null) return -1
    val authority = uri.rawAuthority?.substringAfterLast('@') ?: return -1
    val portText = if (authority.startsWith('[')) {
        val close = authority.indexOf(']')
        if (close < 0) return -1
        authority.substring(close + 1).takeIf { it.startsWith(':') }?.substring(1)
    } else {
        val colon = authority.lastIndexOf(':')
        if (colon < 0) null else authority.substring(colon + 1)
    } ?: return -1
    if (portText.isEmpty()) return -1
    val parsed = portText.toIntOrNull() ?: return null
    return parsed.takeIf { it in 1..65535 }
}
