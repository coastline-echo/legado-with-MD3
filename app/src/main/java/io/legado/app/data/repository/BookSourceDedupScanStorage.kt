package io.legado.app.data.repository

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Reader
import java.io.Writer
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val COMPRESSED_PREFIX = "gz:"

/** 直接从 JSON 流压缩和读取，不同时持有完整 JSON 字符串与 UTF-8 字节数组。 */
internal fun encodeBookSourceDedupScanJson(write: (Writer) -> Unit): String {
    val output = ByteArrayOutputStream()
    GZIPOutputStream(output).bufferedWriter(Charsets.UTF_8).use(write)
    return COMPRESSED_PREFIX + Base64.getEncoder().encodeToString(output.toByteArray())
}

internal fun <T> decodeBookSourceDedupScanJson(value: String, read: (Reader) -> T): T {
    require(value.startsWith(COMPRESSED_PREFIX))
    val bytes = Base64.getDecoder().decode(value.removePrefix(COMPRESSED_PREFIX))
    return GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use(read)
}
