package io.legado.app.utils

import java.net.IDN
import java.net.URI
import java.util.Locale

/**
 * 去重页专用搜索入口规范化。与导入流程的 [normalizeSearchUrlHint] 隔离，
 * 会用完整的书源地址解析相对入口，并保留基础地址路径。
 */
fun normalizeBookSourceDedupSearchUrlHint(value: String?, baseUrl: String?): String? {
    val rawBase = baseUrl?.trim()?.substringBefore("##")?.substringBefore("#")
        ?.takeIf { it.isNotEmpty() }
    val explicitBase = rawBase?.let { base ->
        if (Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE).containsMatchIn(base)) {
            base
        } else if (base.substringBefore('/').substringBefore('?').contains('.')) {
            "https://$base"
        } else {
            null
        }
    }
    val search = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val staticExpression = if (explicitBase != null &&
        search.contains("baseUrl", ignoreCase = true)
    ) {
        search.replace(Regex("\\bbaseUrl\\b", RegexOption.IGNORE_CASE), "'${explicitBase.trimEnd('/')}'")
    } else {
        search
    }
    return normalizeSearchUrlHint(staticExpression, explicitBase)
        ?.let { normalized ->
            runCatching {
                val uri = URI(normalized)
                if (uri.scheme == null || uri.host == null) return@runCatching normalized
                val scheme = uri.scheme.lowercase(Locale.ROOT)
                val host = uri.host.lowercase(Locale.ROOT)
                val defaultPort = when (scheme) {
                    "http" -> 80
                    "https" -> 443
                    else -> -1
                }
                // 规范化路径：去除末尾斜杠，但保留根路径 "/"
                val path = uri.rawPath.orEmpty()
                val normalizedPath = if (path == "/") "/" else path.trimEnd('/')
                // 规范化主机名：处理 IPv6 和区域 ID
                val normalizedHost = normalizeHost(uri) ?: host
                val authorityHost = if (normalizedHost.contains(':')) "[$normalizedHost]" else normalizedHost
                buildString {
                    append(scheme).append("://")
                    append(authorityHost)
                    if (uri.port != -1 && uri.port != defaultPort) append(':').append(uri.port)
                    if (normalizedPath.isNotEmpty()) append(normalizedPath)
                    uri.rawQuery?.let { append('?').append(it) }
                }
            }.getOrDefault(normalized)
        }
}

/**
 * 去重页专用的书源地址身份。
 *
 * 该身份不能替代导入流程使用的 [BookSourceUrlIdentity]：去重页需要保留有意义的路径，
 * 而导入流程仍按其既有规则处理地址。查询参数、Fragment 和认证信息不属于基础书源身份。
 */
data class BookSourceDedupUrlIdentity(
    val normalizedUrl: String,
    val host: String,
    val accessSite: String,
)

/**
 * 生成本地重复候选分析使用的基础地址身份。
 *
 * 主机名按 DNS 规则不区分大小写；协议、有效端口和路径参与比较。默认端口与省略端口
 * 等价。路径只去除末尾斜杠，不解析中间斜杠、`.`、`..` 或百分号编码。
 */
fun normalizeBookSourceDedupUrl(value: String): BookSourceDedupUrlIdentity? {
    val cleaned = value
        .filterNot { it.isWhitespace() || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
        .replace('＃', '#')
        .replace("\\://", "://")
        .replace(Regex("(?:已校验|已验证|已整理)$"), "")
        .substringBefore("##")
        .substringBefore("#")
        .trim()
        .takeIf(String::isNotEmpty)
        ?: return null

    val hasScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*://").containsMatchIn(cleaned)
    val withoutScheme = cleaned.substringAfter("://", cleaned)
    val looksLikeHost = withoutScheme.startsWith("[") ||
        withoutScheme.substringBefore('/').substringBefore('?').contains('.')
    if (!hasScheme && !looksLikeHost) return null
    if (isInvalidBookSourceImportPattern(cleaned)) return null

    val parsed = runCatching {
        URI(if (hasScheme) cleaned else "https://$cleaned")
    }.getOrNull() ?: return null
    val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return null
    val host = normalizeHost(parsed) ?: return null
    val port = parsed.port.takeIf { it >= 0 } ?: defaultPort(scheme)
    if (port != null && port !in 1..65535) return null
    val path = parsed.rawPath.orEmpty()
    // 规范化路径：根路径与无路径等价，统一去除末尾斜杠。
    val normalizedPath = path.trimEnd('/')
    val authorityHost = if (host.contains(':')) "[$host]" else host
    val normalized = buildString {
        append(scheme).append("://").append(authorityHost)
        port?.let { append(':').append(it) }
        append(normalizedPath)
    }
    val accessSite = buildString {
        append(scheme).append("://").append(authorityHost)
        port?.let { append(':').append(it) }
    }
    return BookSourceDedupUrlIdentity(normalized, host, accessSite)
}

private fun normalizeHost(uri: URI): String? {
    val rawHost = uri.host ?: uri.rawAuthority
        ?.substringAfterLast('@')
        ?.substringBefore('/')
        ?.substringBefore('?')
        ?.let { authority ->
            // 处理 IPv6 地址：[::1]:8080 或 [fe80::1%eth0]:8080
            if (authority.startsWith('[')) {
                val bracketEnd = authority.indexOf(']')
                if (bracketEnd > 0) {
                    authority.substring(1, bracketEnd)
                } else {
                    authority.trimStart('[')
                }
            } else {
                // 非括号形式，可能包含端口
                authority.substringBeforeLast(':').takeIf { authority.count { c -> c == ':' } == 1 }
                    ?: authority
            }
        }
        ?: return null
    // 去除可能的区域 ID (zone ID)，如 fe80::1%eth0 -> fe80::1
    val hostWithoutZone = rawHost.substringBefore('%').trim()
    val host = hostWithoutZone.trimStart('[').trimEnd(']').lowercase(Locale.ROOT)
    if (host.isEmpty()) return null
    // IPv6 地址保持原样，域名转为 ASCII
    return if (host.contains(':')) host else runCatching { IDN.toASCII(host).lowercase(Locale.ROOT) }.getOrDefault(host)
}

private fun defaultPort(scheme: String): Int? = when (scheme) {
    "http" -> 80
    "https" -> 443
    else -> null
}
