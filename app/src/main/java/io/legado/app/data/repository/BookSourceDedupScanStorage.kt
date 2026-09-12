package io.legado.app.data.repository

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val COMPRESSED_PREFIX = "gz:"

/** Compress scan snapshots so a large result fits Android's CursorWindow row limit. */
fun encodeBookSourceDedupScanJson(json: String): String {
    val output = ByteArrayOutputStream()
    GZIPOutputStream(output).use { it.write(json.toByteArray(Charsets.UTF_8)) }
    return COMPRESSED_PREFIX + java.util.Base64.getEncoder().encodeToString(output.toByteArray())
}

/** Read both compressed snapshots and legacy plain JSON written by older builds. */
fun decodeBookSourceDedupScanJson(value: String): String =
    if (!value.startsWith(COMPRESSED_PREFIX)) value
    else runCatching {
        val bytes = java.util.Base64.getDecoder().decode(value.removePrefix(COMPRESSED_PREFIX))
        GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrDefault(value)
