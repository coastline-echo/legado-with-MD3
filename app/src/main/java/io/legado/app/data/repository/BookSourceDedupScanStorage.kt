package io.legado.app.data.repository

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val COMPRESSED_PREFIX = "gz:"

/** 压缩去重扫描快照，避免大结果集超出 Android CursorWindow 行大小限制。 */
fun encodeBookSourceDedupScanJson(json: String): String {
    val output = ByteArrayOutputStream()
    GZIPOutputStream(output).use { it.write(json.toByteArray(Charsets.UTF_8)) }
    return COMPRESSED_PREFIX + Base64.getEncoder().encodeToString(output.toByteArray())
}

/** 兼容读取 gzip 压缩快照与旧版纯文本 JSON。 */
fun decodeBookSourceDedupScanJson(value: String): String =
    if (!value.startsWith(COMPRESSED_PREFIX)) {
        value
    } else {
        runCatching {
            val bytes = Base64.getDecoder().decode(value.removePrefix(COMPRESSED_PREFIX))
            GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }
        }.getOrDefault(value)
    }
