package io.legado.app.ui.association

import android.app.Application
import android.net.Uri
import androidx.lifecycle.MutableLiveData
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.base.BaseViewModel
import io.legado.app.data.repository.BOOK_SOURCE_IMPORT_CACHE_DIR
import io.legado.app.utils.inputStream
import io.legado.app.utils.isContentScheme
import java.io.File
import java.io.FileOutputStream
import java.io.Reader

private const val IMPORT_CACHE_MAX_AGE_MILLIS = 24L * 60L * 60L * 1000L

/**
 * 流式嗅探 JSON 导入文件类型：
 * 仅读取顶层对象（或顶层数组第 0 个对象）的属性名，遇到嵌套值立即跳过，
 * 避免对十几 MB 的书源 JSON 做全量 DOM 解析。
 */
internal fun sniffJsonAssociationType(reader: Reader): String? {
    val jsonReader = JsonReader(reader).apply {
        strictness = Strictness.LENIENT
    }
    val keys = linkedSetOf<String>()
    val firstToken = runCatching { jsonReader.peek() }.getOrNull() ?: return null
    when (firstToken) {
        JsonToken.BEGIN_ARRAY -> {
            runCatching {
                jsonReader.beginArray()
                if (jsonReader.hasNext() && jsonReader.peek() == JsonToken.BEGIN_OBJECT) {
                    readTopLevelObjectKeys(jsonReader, keys)
                }
            }
        }

        JsonToken.BEGIN_OBJECT -> {
            runCatching { readTopLevelObjectKeys(jsonReader, keys) }
        }

        else -> return null
    }
    return classifyAssociationKeys(keys)
}

private fun readTopLevelObjectKeys(jsonReader: JsonReader, keys: MutableSet<String>) {
    jsonReader.beginObject()
    while (jsonReader.hasNext()) {
        val name = jsonReader.nextName()
        keys.add(name)
        jsonReader.skipValue()
    }
    jsonReader.endObject()
}

private fun classifyAssociationKeys(keys: Set<String>): String? = when {
    keys.isEmpty() -> null
    "bookSourceUrl" in keys -> "bookSource"
    "sourceUrls" in keys -> "bookSource"
    "sourceUrl" in keys -> "rssSource"
    "pattern" in keys -> "replaceRule"
    "themeName" in keys -> "theme"
    "showRule" in keys -> "dictRule"
    "name" in keys && "rule" in keys -> "txtRule"
    "name" in keys && "url" in keys -> "httpTts"
    else -> null
}

abstract class BaseAssociationViewModel(application: Application) : BaseViewModel(application) {

    val successLive = MutableLiveData<Pair<String, String>>()
    val errorLive = MutableLiveData<String>()

    fun importJson(uri: Uri, forwardRssFile: Boolean = false) {
        val detectedType = uri.inputStream(context).getOrThrow().bufferedReader().use { reader ->
            sniffJsonAssociationType(reader)
        }
        if (detectedType == null) {
            errorLive.postValue("格式不对")
            return
        }
        val cacheRss = forwardRssFile && detectedType == "rssSource"
        if ((detectedType == "bookSource" && uri.isContentScheme()) || cacheRss) {
            // 外部 FileProvider（如系统文件管理器）的临时授权仅限本 Activity，
            // 跨 Activity 传递字符串 URI 会触发 Permission Denial；趁持有权限流式拷入私有缓存。
            val cachedUri = copySourceToCache(uri, cacheRss)
            successLive.postValue(detectedType to cachedUri.toString())
        } else {
            successLive.postValue(detectedType to uri.toString())
        }
    }

    private fun copySourceToCache(uri: Uri, rss: Boolean): Uri {
        val cacheDir = File(context.cacheDir, BOOK_SOURCE_IMPORT_CACHE_DIR).apply {
            if (!exists()) mkdirs()
        }
        cleanupStaleImportCaches(cacheDir)
        val target = if (rss) {
            File(cacheDir, "rss_${java.util.UUID.randomUUID()}.json")
        } else {
            File(cacheDir, "import_${java.util.UUID.randomUUID()}.json")
        }
        return try {
            uri.inputStream(context).getOrThrow().use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                    output.flush()
                }
            }
            Uri.fromFile(target)
        } catch (error: Throwable) {
            runCatching { if (target.exists()) target.delete() }
            throw error
        }
    }

    private fun cleanupStaleImportCaches(cacheDir: File) {
        val threshold = System.currentTimeMillis() - IMPORT_CACHE_MAX_AGE_MILLIS
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < threshold) {
                runCatching { file.delete() }
            }
        }
    }

}