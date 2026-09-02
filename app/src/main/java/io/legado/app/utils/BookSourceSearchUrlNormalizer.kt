package io.legado.app.utils

import java.net.URI
import java.util.Locale

/** 生成搜索入口比较键，不修改原始 searchUrl。 */
/** 规范化搜索入口，仅用于判重提示，不改写书源实体中保存的原始地址。 */
fun normalizeSearchUrlHint(value: String?, baseUrl: String? = null): String? {
    val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val cleaned = raw.filterNot { it.isISOControl() }
    val isDynamicScript = cleaned.startsWith("<js>") || cleaned.startsWith("@js:")
    val dynamic = cleaned.removePrefix("<js>").removeSuffix("</js>").removePrefix("@js:")
    // {{...}} 中包含赋值、Java/网络调用等脚本时，搜索地址依赖运行时 source，
    // 不能按模板文本比较，否则不同站点会被误判为同一搜索入口。
    val containsEmbeddedScript = dynamic.contains("{{") && (
        dynamic.contains("source.getKey") ||
            dynamic.contains("java.ajax") ||
            dynamic.contains("cookie.")
        )
    if (containsEmbeddedScript) return null
    if (raw.startsWith('{') || raw.startsWith('[')) return raw
    val variablesNormalized = dynamic
        .replace(Regex("\\{\\{\\s*key\\s*\\}\\}"), "{key}")
        .replace(Regex("\\{\\{\\s*page\\s*\\}\\}"), "{page}")
        .replace(Regex("<page>"), "{page}")
    val staticAddress = if (variablesNormalized.contains('+') || variablesNormalized.lowercase(Locale.ROOT).contains("baseurl")) {
        val base = normalizeBookSourceUrl(baseUrl.orEmpty())?.normalizedUrl
        val terms = variablesNormalized.split('+').map(String::trim)
        terms.takeIf { it.size > 1 && it.all { term ->
            term.equals("baseurl", ignoreCase = true) || term == "key" || term == "page" ||
                term.matches(Regex("^(['\"]).*\\1$"))
        } }?.joinToString("") { term ->
            when {
                term.equals("baseurl", ignoreCase = true) -> base.orEmpty()
                term == "key" -> "{key}"
                term == "page" -> "{page}"
                else -> term.substring(1, term.length - 1)
            }
        }
    } else null
    if (isDynamicScript && staticAddress == null) return null
    val candidate = (staticAddress ?: variablesNormalized).trimEnd('/')
    val resolved = if (baseUrl != null && !candidate.matches(Regex("^[a-z][a-z0-9+.-]*://.*", RegexOption.IGNORE_CASE))) {
        val rawBase = baseUrl.trim().removeSuffix("#requestWithoutUA")
            .takeIf { Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE).containsMatchIn(it) }
        val base = rawBase ?: normalizeBookSourceUrl(baseUrl)?.normalizedUrl
        base?.let {
            val safeCandidate = candidate.replace("{key}", "__KEY__").replace("{page}", "__PAGE__")
            runCatching { URI(it).resolve(safeCandidate).toString() }
                .getOrNull()?.replace("__KEY__", "{key}")?.replace("__PAGE__", "{page}")
        } ?: candidate
    } else candidate
    val normalized = runCatching {
        val uri = URI(resolved.trim())
        if (uri.scheme != null && uri.host != null) buildString {
            append(uri.scheme.lowercase(Locale.ROOT)).append("://")
            val host = uri.host.lowercase(Locale.ROOT)
            append(if (host.contains(':')) "[${host.trim('[', ']')}]" else host)
            if (uri.port != -1) append(':').append(uri.port)
            uri.rawPath?.trimEnd('/')?.let { if (it.isNotEmpty()) append(it) }
            uri.rawQuery?.let { append('?').append(it) }
        } else resolved.trimEnd('/')
    }.getOrDefault(resolved.trimEnd('/'))
    return normalized.takeIf { it.isNotEmpty() }
}
