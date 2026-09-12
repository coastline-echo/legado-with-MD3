package io.legado.app.utils

import java.security.MessageDigest

/** 去重页搜索入口的静态分析结果。 */
enum class BookSourceDedupSearchResolution {
    NotConfigured,
    Static,
    Runtime,
    Invalid,
}

/**
 * 搜索入口分析结果。未知请求选项不会被假定为相同，而是通过 [optionsFingerprint]
 * 保留比较依据，后续可扩展 method/body/headers 等字段而不改变调用方契约。
 */
data class BookSourceDedupSearchEntryAnalysis(
    val resolution: BookSourceDedupSearchResolution,
    val identity: String? = null,
    val method: String? = null,
    val bodyFingerprint: String? = null,
    val headersFingerprint: String? = null,
    val charset: String? = null,
    val optionsFingerprint: String? = null,
    val rawExpression: String? = null,
)

/** 在不执行脚本的前提下分析搜索入口；无法静态确定时返回 Runtime/Invalid。 */
fun analyzeBookSourceDedupSearchEntry(
    value: String?,
    baseUrl: String?,
): BookSourceDedupSearchEntryAnalysis {
    val raw = value?.trim().takeIf { !it.isNullOrEmpty() }
        ?: return BookSourceDedupSearchEntryAnalysis(BookSourceDedupSearchResolution.NotConfigured)
    val dynamic = raw.removePrefix("<js>").removeSuffix("</js>").removePrefix("@js:")
    val runtime = raw.startsWith("<js>") || raw.startsWith("@js:") ||
        dynamic.contains("{{") && Regex("(?:source\\.|cookie\\.|cache\\.|java\\.)").containsMatchIn(dynamic)
    if (runtime) {
        return BookSourceDedupSearchEntryAnalysis(
            resolution = BookSourceDedupSearchResolution.Runtime,
            rawExpression = raw,
        )
    }
    val identity = normalizeBookSourceDedupSearchUrlHint(raw, baseUrl)
    if (identity == null) {
        return BookSourceDedupSearchEntryAnalysis(
            resolution = BookSourceDedupSearchResolution.Invalid,
            rawExpression = raw,
        )
    }
    val options = parseOptions(raw)
    return BookSourceDedupSearchEntryAnalysis(
        resolution = BookSourceDedupSearchResolution.Static,
        identity = identity,
        method = options?.get("method")?.toString()?.uppercase(),
        bodyFingerprint = options?.get("body")?.toString()?.let(::sha256),
        headersFingerprint = options?.get("headers")?.let(GSON::toJson)?.let(::sha256),
        charset = options?.get("charset")?.toString()?.uppercase(),
        optionsFingerprint = fingerprintOptions(raw),
        rawExpression = raw,
    )
}

private fun fingerprintOptions(raw: String): String? {
    val marker = raw.indexOf(",{")
    if (marker < 0 || !raw.endsWith("}")) return null
    val options = raw.substring(marker + 1).trim()
    return sha256(options)
}

private fun parseOptions(raw: String): Map<*, *>? {
    val marker = raw.indexOf(",{")
    if (marker < 0 || !raw.endsWith("}")) return null
    return runCatching { GSON.fromJson(raw.substring(marker + 1).trim(), Map::class.java) }.getOrNull()
}

private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
