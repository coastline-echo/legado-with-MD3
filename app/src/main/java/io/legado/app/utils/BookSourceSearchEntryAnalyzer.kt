package io.legado.app.utils

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/** 搜索入口的静态分析结果。 */
enum class BookSourceSearchResolution {
    NotConfigured,
    Static,
    Runtime,
    Invalid,
}

/**
 * 搜索入口分析结果。
 * 未知请求选项通过 [optionsFingerprint] 保留比较依据，防止 POST/Header 不同的源被误合并。
 */
data class BookSourceSearchEntryAnalysis(
    val resolution: BookSourceSearchResolution,
    val identity: String? = null,
    val method: String? = null,
    val bodyFingerprint: String? = null,
    val headersFingerprint: String? = null,
    val charset: String? = null,
    val optionsFingerprint: String? = null,
    val rawExpression: String? = null,
)

private val SEARCH_KEY_REGEX = Regex("\\{\\{\\s*key\\s*\\}\\}")
private val SEARCH_PAGE_REGEX = Regex("\\{\\{\\s*page\\s*\\}\\}")
private val SEARCH_PAGE_ANGLE_REGEX = Regex("<page>")
private val RUNTIME_EXPR_REGEX = Regex("(?:source\\.|cookie\\.|cache\\.|java\\.)")
private val BASE_URL_TOKEN_REGEX = Regex("\\bbaseUrl\\b", RegexOption.IGNORE_CASE)
private val QUOTED_LITERAL_REGEX = Regex("^(['\"]).*\\1$")
private val EXPLICIT_SCHEME_START_REGEX = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)

/**
 * 规范化搜索入口地址（仅用于导入展示分组与去重比对，不修改书源原始 `searchUrl`）。
 */
fun normalizeBookSourceSearchUrl(value: String?, baseUrl: String? = null): String? {
    val raw = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val cleaned = raw.filterNot { it.isISOControl() }
    val (urlExpression, _) = splitSearchUrlAndOptions(cleaned)
    val isDynamicScript = urlExpression.startsWith("<js>") || urlExpression.startsWith("@js:")
    val dynamicBody = urlExpression.removePrefix("<js>").removeSuffix("</js>").removePrefix("@js:")

    val containsEmbeddedScript = dynamicBody.contains("{{") && RUNTIME_EXPR_REGEX.containsMatchIn(dynamicBody)
    if (containsEmbeddedScript) return null
    if (urlExpression.startsWith('{') || urlExpression.startsWith('[')) return urlExpression

    val variablesNormalized = dynamicBody
        .replace(SEARCH_KEY_REGEX, "{key}")
        .replace(SEARCH_PAGE_REGEX, "{page}")
        .replace(SEARCH_PAGE_ANGLE_REGEX, "{page}")

    val baseIdentity = baseUrl?.let(::normalizeBookSourceIdentity)
    val explicitBaseForResolve = baseUrl?.trim()
        ?.substringBefore("##")
        ?.substringBefore('＃')
        ?.replace(Regex("#requestWithoutUA$", RegexOption.IGNORE_CASE), "")
        ?.takeIf(String::isNotEmpty)
        ?.let { rawBase ->
            if (EXPLICIT_SCHEME_START_REGEX.containsMatchIn(rawBase)) rawBase
            else baseIdentity?.canonicalUrl
        }

    val staticConcatenated = expandSimpleBaseUrlConcatenation(
        expression = variablesNormalized,
        baseCanonicalUrl = explicitBaseForResolve ?: baseIdentity?.canonicalUrl,
    )
    if (isDynamicScript && staticConcatenated == null) return null

    val candidate = (staticConcatenated ?: variablesNormalized).trim().trimEnd('/')
    if (candidate.isEmpty()) return null

    val resolved = if (explicitBaseForResolve != null && !EXPLICIT_SCHEME_START_REGEX.containsMatchIn(candidate)) {
        val safeCandidate = candidate.replace("{key}", "__KEY__").replace("{page}", "__PAGE__")
        runCatching { URI(explicitBaseForResolve).resolve(safeCandidate).toString() }
            .getOrNull()
            ?.replace("__KEY__", "{key}")
            ?.replace("__PAGE__", "{page}")
            ?: candidate
    } else {
        candidate
    }

    val safeResolved = resolved.trim().replace("{key}", "__KEY__").replace("{page}", "__PAGE__")
    val normalized = runCatching {
        val uri = URI(safeResolved)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val rawHost = uri.host?.lowercase(Locale.ROOT)
        if (scheme == null || rawHost == null) return@runCatching resolved.trimEnd('/')
        val defaultPort = when (scheme) {
            "http" -> 80
            "https" -> 443
            else -> -1
        }
        val authorityHost = if (rawHost.contains(':')) "[${rawHost.trim('[', ']')}]" else rawHost
        val rawPath = uri.rawPath.orEmpty()
        val normalizedPath = if (rawPath == "/") "/" else rawPath.trimEnd('/')
        buildString {
            append(scheme).append("://").append(authorityHost)
            if (uri.port != -1 && uri.port != defaultPort) append(':').append(uri.port)
            if (normalizedPath.isNotEmpty()) append(normalizedPath)
            uri.rawQuery?.let { append('?').append(it) }
        }
    }.getOrDefault(resolved.trimEnd('/'))
        .replace("__KEY__", "{key}")
        .replace("__PAGE__", "{page}")

    return normalized.takeIf(String::isNotEmpty)
}

/** 在不执行 JS 的前提下静态分析搜索入口。 */
fun analyzeBookSourceSearchEntry(
    value: String?,
    baseUrl: String?,
): BookSourceSearchEntryAnalysis {
    val raw = value?.trim()?.takeIf(String::isNotEmpty)
        ?: return BookSourceSearchEntryAnalysis(BookSourceSearchResolution.NotConfigured)

    val (urlPart, optionsJson) = splitSearchUrlAndOptions(raw)
    val dynamicBody = urlPart.removePrefix("<js>").removeSuffix("</js>").removePrefix("@js:")
    val isRuntime = urlPart.startsWith("<js>") || urlPart.startsWith("@js:") ||
        (dynamicBody.contains("{{") && RUNTIME_EXPR_REGEX.containsMatchIn(dynamicBody))
    if (isRuntime) {
        return BookSourceSearchEntryAnalysis(
            resolution = BookSourceSearchResolution.Runtime,
            rawExpression = raw,
        )
    }

    val identity = normalizeBookSourceSearchUrl(raw, baseUrl)
        ?: return BookSourceSearchEntryAnalysis(
            resolution = BookSourceSearchResolution.Invalid,
            rawExpression = raw,
        )

    val options = optionsJson?.let { json ->
        runCatching { GSON.fromJson(json, Map::class.java) }.getOrNull()
    }

    return BookSourceSearchEntryAnalysis(
        resolution = BookSourceSearchResolution.Static,
        identity = identity,
        method = options?.get("method")?.toString()?.uppercase(Locale.ROOT),
        bodyFingerprint = options?.get("body")?.toString()?.let(::sha256Hex),
        headersFingerprint = options?.get("headers")?.let(GSON::toJson)?.let(::sha256Hex),
        charset = options?.get("charset")?.toString()?.uppercase(Locale.ROOT),
        optionsFingerprint = optionsJson?.let(::sha256Hex),
        rawExpression = raw,
    )
}

private fun expandSimpleBaseUrlConcatenation(
    expression: String,
    baseCanonicalUrl: String?,
): String? {
    if (!expression.contains('+') && !BASE_URL_TOKEN_REGEX.containsMatchIn(expression)) {
        return null
    }
    val base = baseCanonicalUrl?.trimEnd('/') ?: return null
    val terms = expression.split('+').map(String::trim)
    if (terms.size <= 1) return null
    val allStatic = terms.all { term ->
        term.equals("baseUrl", ignoreCase = true) ||
            term == "key" ||
            term == "page" ||
            term == "{key}" ||
            term == "{page}" ||
            QUOTED_LITERAL_REGEX.matches(term)
    }
    if (!allStatic) return null
    return terms.joinToString("") { term ->
        when {
            term.equals("baseUrl", ignoreCase = true) -> base
            term == "key" || term == "{key}" -> "{key}"
            term == "page" || term == "{page}" -> "{page}"
            else -> term.substring(1, term.length - 1)
        }
    }
}

private fun splitSearchUrlAndOptions(raw: String): Pair<String, String?> {
    val marker = raw.indexOf(",{")
    if (marker < 0 || !raw.endsWith("}")) return raw to null
    return raw.substring(0, marker).trim() to raw.substring(marker + 1).trim()
}

private fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
