package io.legado.app.data.repository

import android.app.Application
import androidx.core.net.toUri
import androidx.room.withTransaction
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookSource
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.usecase.BookSourceImportSession
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.http.decompressed
import io.legado.app.help.http.newCallResponseBody
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.source.SourceHelp
import io.legado.app.utils.GSON
import io.legado.app.utils.bookSourceImportDuplicateKey
import io.legado.app.utils.inputStream
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isUri
import java.io.File
import java.io.Reader
import java.io.StringReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val BOOK_SOURCE_IMPORT_CACHE_DIR = "book_source_import"
private const val MAX_IMPORT_SOURCES = 100_000
private const val MAX_REMOTE_DOCUMENTS = 128
private const val MAX_REMOTE_DEPTH = 8

internal class ImportTargetChanged : Exception()

internal data class BookSourceImportReceipt(val saved: Set<String>, val refreshFailed: Boolean)

class BookSourceImporter(
    private val application: Application,
    private val database: AppDatabase,
    private val localReferences: BookSourceLocalReferenceRepository,
    private val checkGateway: BookSourceCheckGateway,
) {
    internal suspend fun read(input: String): List<BookSource> = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val sources = arrayListOf<BookSource>()
        val visited = hashSetOf<String>()

        fun parse(reader: Reader): BookSourceImportDocument = reader.use {
            parseBookSourceImport(it) { context.ensureActive() }
        }

        suspend fun visit(value: String, depth: Int) {
            context.ensureActive()
            val document = when {
                value.isAbsUrl() -> {
                    val url = value.removeSuffix("#requestWithoutUA")
                    require(depth <= MAX_REMOTE_DEPTH && visited.size < MAX_REMOTE_DOCUMENTS) {
                        application.getString(R.string.book_source_import_manifest_limit)
                    }
                    if (!visited.add(url)) return
                    parse(okHttpClient.newCallResponseBody {
                        url(url)
                        if (url != value) header(AppConst.UA_NAME, "null")
                    }.decompressed().byteStream().bufferedReader())
                }
                depth > 0 -> throw BookSourceImportFormatException()
                value.isUri() -> parse(value.toUri().inputStream(application).getOrThrow().bufferedReader())
                else -> parse(StringReader(value))
            }
            when (document) {
                is BookSourceImportDocument.Sources -> {
                    require(sources.size + document.sources.size <= MAX_IMPORT_SOURCES) {
                        application.getString(R.string.book_source_import_manifest_limit)
                    }
                    sources.addAll(document.sources)
                }
                is BookSourceImportDocument.RemoteUrls -> {
                    require(document.urls.size <= MAX_REMOTE_DOCUMENTS) {
                        application.getString(R.string.book_source_import_manifest_limit)
                    }
                    document.urls.forEach { visit(it.trim(), depth + 1) }
                }
            }
        }
        try {
            visit(input, 0)
        } catch (error: BookSourceImportFormatException) {
            throw IllegalStateException(application.getString(R.string.invalid_format), error)
        }
        require(sources.isNotEmpty()) { application.getString(R.string.book_source_invalid_source) }
        sources
    }

    internal suspend fun open(sources: List<BookSource>): BookSourceImportSession {
        val existing = withContext(Dispatchers.IO) { database.bookSourceDao.all }
        val refs = localReferences.loadReferenceSummaries(existing.map { it.bookSourceUrl })
        return withContext(Dispatchers.Default) { BookSourceImportSession(sources, existing, refs) }
    }

    /** 只在事务内校验最终目标并提交，提交后的刷新失败不能让 UI 再次提交已写入的书源。 */
    internal suspend fun save(
        session: BookSourceImportSession,
        sources: List<BookSource>,
    ): BookSourceImportReceipt = withContext(Dispatchers.IO) {
        val allowed = sources.filterNot { SourceHelp.is18Plus(it.bookSourceUrl) }
        val saved = allowed.mapTo(hashSetOf()) { it.bookSourceUrl }
        if (saved.isEmpty()) return@withContext BookSourceImportReceipt(emptySet(), false)
        val keys = saved.mapTo(hashSetOf(), ::bookSourceImportDuplicateKey)
        val dao = database.bookSourceDao
        database.withTransaction {
            val current = dao.allPart.mapTo(hashSetOf()) { it.bookSourceUrl }
            if (current.any { url ->
                    !session.containsLocal(url) && bookSourceImportDuplicateKey(url) in keys
                }) throw ImportTargetChanged()
            for (url in saved) {
                val previous = session.localSource(url)
                if (previous != null && GSON.toJson(previous) != GSON.toJson(dao.getBookSource(url))) {
                    throw ImportTargetChanged()
                }
            }
            dao.insert(*allowed.toTypedArray())
            SourceHelp.adjustSortNumber()
        }
        val refreshFailed = try {
            ContentProcessor.upReplaceRules()
            checkGateway.refreshExpiration(saved)
            false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            true
        }
        BookSourceImportReceipt(saved, refreshFailed)
    }

    internal suspend fun cleanUp(input: String) = withContext(Dispatchers.IO) {
        if (!input.startsWith("file://")) return@withContext
        runCatching {
            val file = File(input.toUri().path ?: return@runCatching).canonicalFile
            val directory = File(application.cacheDir, BOOK_SOURCE_IMPORT_CACHE_DIR).canonicalFile
            if (file.parentFile == directory && file.name.startsWith("import_") && file.isFile) file.delete()
        }
        Unit
    }
}

/** 导入数据的顶层形态。 */
internal sealed interface BookSourceImportDocument {
    /** 顶层就是书源数据：书源数组，或单个书源对象。 */
    data class Sources(val sources: List<BookSource>) : BookSourceImportDocument

    /** 顶层对象只声明了要远程拉取的地址清单。 */
    data class RemoteUrls(val urls: List<String>) : BookSourceImportDocument
}

/** 导入数据不是可识别的书源 JSON，调用方负责翻译成本地化文案。 */
internal class BookSourceImportFormatException(cause: Throwable? = null) :
    Exception(cause?.message, cause)

/**
 * 流式读取一份导入 JSON。
 *
 * 顶层数组逐元素反序列化：既不保留整份文本，也不建整棵 JsonElement 树，只留下解析出的书源对象。
 * 顶层对象（单个书源 / `sourceUrls` 清单）体积很小，直接建树判断形态。
 */
internal fun parseBookSourceImport(
    reader: Reader,
    checkActive: () -> Unit = {},
): BookSourceImportDocument {
    val jsonReader = JsonReader(reader).apply {
        strictness = Strictness.LENIENT
    }
    return try {
        when (jsonReader.peek()) {
            JsonToken.BEGIN_ARRAY -> BookSourceImportDocument.Sources(
                readSourceArray(jsonReader, checkActive)
            )

            JsonToken.BEGIN_OBJECT -> readSourceObject(jsonReader)
            else -> throw BookSourceImportFormatException()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: BookSourceImportFormatException) {
        throw e
    } catch (e: Exception) {
        // EOF、语法错误、字段类型不符都属于「文件本身不可用」。
        throw BookSourceImportFormatException(e)
    }
}

private fun readSourceArray(jsonReader: JsonReader, checkActive: () -> Unit): List<BookSource> {
    val sources = ArrayList<BookSource>()
    jsonReader.beginArray()
    while (jsonReader.hasNext()) {
        checkActive()
        // reader 版的 fromJson 只消费一个值，不校验其后的文档内容；
        // 数组后面残留其他内容会被忽略，用于兼容手工拼接的导入文件。
        val source: BookSource? = GSON.fromJson(jsonReader, BookSource::class.java)
        if (source != null) {
            if (sources.size >= MAX_IMPORT_SOURCES) throw BookSourceImportFormatException()
            sources.add(source)
        }
    }
    jsonReader.endArray()
    return sources
}

private fun readSourceObject(jsonReader: JsonReader): BookSourceImportDocument {
    val objectValue = JsonParser.parseReader(jsonReader).asJsonObject
    val sourceUrls = objectValue.get("sourceUrls")
    if (sourceUrls == null) {
        return BookSourceImportDocument.Sources(
            listOfNotNull(GSON.fromJson(objectValue, BookSource::class.java))
        )
    }
    if (!sourceUrls.isJsonArray) throw BookSourceImportFormatException()
    return BookSourceImportDocument.RemoteUrls(
        sourceUrls.asJsonArray.map { element ->
            if (!element.isJsonPrimitive) throw BookSourceImportFormatException()
            element.asString
        }
    )
}
