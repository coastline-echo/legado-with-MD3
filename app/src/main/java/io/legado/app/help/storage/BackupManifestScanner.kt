package io.legado.app.help.storage

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.utils.GSON
import io.legado.app.constant.PreferKey
import java.io.File
import java.security.MessageDigest
import java.io.InputStream
import java.util.zip.ZipInputStream
import java.io.ByteArrayOutputStream

data class BackupScanResult(
    val legacyFormat: Boolean,
    val manifest: BackupManifestDocument? = null,
    val integrity: BackupIntegrity? = null,
    val warnings: List<String> = emptyList(),
) {
    val isUsable: Boolean get() = legacyFormat || (manifest != null && warnings.isEmpty())
    /** 扫描结果只暴露完整性文件中的恢复索引，不在后续流程重复改写备份策略。 */
    val recovery: BackupRecoveryIndex get() = integrity?.recovery ?: BackupRecoveryIndex()
    val files: List<BackupManifestFile> get() = integrity?.files.orEmpty()
    val resources: List<BackupManifestResource> get() = integrity?.resources.orEmpty()
    val resourceAliases: Map<String, String> get() = integrity?.resourceAliases.orEmpty()
    val categories: List<BackupRecoveryCategory>
        get() = manifest?.categories.orEmpty().mapIndexed { index, category ->
            val id = recovery.categoryIds.getOrNull(index).orEmpty()
            BackupRecoveryCategory(
                id = id,
                name = category.name,
                status = category.status,
                detail = category.detail,
                count = category.count,
                files = recovery.categoryFiles[id].orEmpty(),
            )
        }
    val sensitiveCategories: List<BackupRecoverySensitiveCategory>
        get() = manifest?.sensitiveCategories.orEmpty().mapIndexed { index, category ->
            BackupRecoverySensitiveCategory(
                id = recovery.sensitiveCategoryIds.getOrNull(index).orEmpty(),
                name = category.name,
                status = category.status,
            )
        }
    val recoveryConfigItems: List<BackupRecoveryConfigItem>
        get() = recovery.configItems.filter { item ->
            item.manifestIndex in manifest?.configItems.orEmpty().indices
        }
}


/** 恢复写入前校验 ZIP 解压目录及清单中的文件。 */
object BackupManifestScanner {

    /** 解析当前分支清单；main 无清单时由上层走旧格式路径。 */
    private fun parseManifest(json: String): BackupManifestDocument {
        val source = JsonParser.parseString(json).asJsonObject
        source.getAsJsonObject("备份信息")?.let { info ->
            info.get("清单格式版本")?.let { source.add("formatVersion", it) }
            info.get("生成应用版本")?.let { source.add("appVersion", it) }
        }
        val backed = source.getAsJsonObject("备份内容")
        val notBacked = source.getAsJsonObject("未备份内容")
        if (backed != null || notBacked != null) {
            fun mergeCategories(): JsonArray = JsonArray().apply {
                backed?.getAsJsonArray("类别")?.forEach { add(toInternalItem(it.asJsonObject)) }
                notBacked?.getAsJsonArray("类别")?.forEach { add(toInternalItem(it.asJsonObject)) }
            }
            fun mergeConfigItems(): JsonArray = JsonArray().apply {
                backed?.getAsJsonArray("配置项")?.forEach {
                    add(toInternalItem(it.asJsonObject))
                }
                notBacked?.getAsJsonArray("配置项")?.forEach {
                    add(toInternalItem(it.asJsonObject))
                }
            }
            source.add("categories", mergeCategories())
            source.add("configItems", mergeConfigItems())
            source.add("sensitiveCategories", source.getAsJsonArray("敏感信息")?.let { values ->
                JsonArray().apply { values.forEach { add(toInternalItem(it.asJsonObject)) } }
            } ?: JsonArray())
        }
        if (!source.has("categories") || source.get("categories")?.isJsonNull == true) {
            source.add("categories", JsonArray())
        }
        if (!source.has("configItems") || source.get("configItems")?.isJsonNull == true) {
            source.add("configItems", JsonArray())
        }
        if (!source.has("sensitiveCategories") || source.get("sensitiveCategories")?.isJsonNull == true) {
            source.add("sensitiveCategories", JsonArray())
        }
        return GSON.fromJson(source, BackupManifestDocument::class.java)

    }

    private fun toInternalItem(source: JsonObject): JsonObject = JsonObject().apply {
        addProperty("name", source.get("名称")?.asString ?: source.get("name")?.asString.orEmpty())
        addProperty("status", source.get("状态")?.asString ?: source.get("status")?.asString.orEmpty())
        source.get("原因")?.asString?.takeIf { it.isNotBlank() }?.let { addProperty("detail", it) }
        source.get("数量")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.let {
            addProperty("count", it.asInt)
        }
    }

    fun scanZip(input: InputStream): BackupScanResult {
        val entries = linkedMapOf<String, Pair<Long, String>>()
        var manifest: BackupManifestDocument? = null
        var integrity: BackupIntegrity? = null
        var manifestSeen = false
        var manifestWarning: String? = null
        val entryWarnings = mutableListOf<String>()
        val seenEntries = hashSetOf<String>()
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    if (!seenEntries.add(entry.name)) {
                        entryWarnings += "ZIP 存在重复文件：${entry.name}"
                    }
                    if (!entry.name.isSafeBackupEntry()) {
                        entryWarnings += "文件路径越界：${entry.name}"
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    val manifestOutput = if (entry.name == "manifest.json") ByteArrayOutputStream() else null
                    val integrityOutput = if (entry.name == "integrity.json") ByteArrayOutputStream() else null
                    var size = 0L
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var count = zip.read(buffer)
                    while (count >= 0) {
                        if (count > 0) {
                            digest.update(buffer, 0, count)
                            manifestOutput?.write(buffer, 0, count)
                            integrityOutput?.write(buffer, 0, count)
                            size += count
                        }
                        count = zip.read(buffer)
                    }
                    entries[entry.name] = size to digest.digest().joinToString("") { "%02x".format(it) }
                    if (manifestOutput != null) {
                        manifestSeen = true
                        manifest = runCatching {
                            parseManifest(manifestOutput.toString(Charsets.UTF_8))
                        }.onFailure {
                            manifestWarning = "manifest.json 解析失败：${it.localizedMessage}"
                        }.getOrNull()
                    }
                    if (integrityOutput != null) {
                        integrity = runCatching {
                            GSON.fromJson(integrityOutput.toString(Charsets.UTF_8), BackupIntegrity::class.java)
                        }.getOrNull()
                        if (integrity == null) entryWarnings += "integrity.json 解析失败"
                    }
                    zip.closeEntry()
                }
                entry = zip.nextEntry
            }
        }
        if (!manifestSeen) return BackupScanResult(legacyFormat = true)
        val warnings = mutableListOf<String>()
        warnings += entryWarnings.distinct()
        manifestWarning?.let { warnings += it }
        val parsedManifest = manifest
            ?: return BackupScanResult(false, warnings = warnings.ifEmpty { listOf("manifest.json 解析失败") })
        warnings += integrity?.recovery?.warnings.orEmpty()
        if (parsedManifest.formatVersion != BACKUP_MANIFEST_FORMAT_VERSION) {
            warnings += "manifest.json 格式版本不受支持：${parsedManifest.formatVersion}"
        }
        if (integrity != null) {
            if (integrity.integrityVersion != BACKUP_INTEGRITY_FORMAT_VERSION) {
                warnings += "integrity.json 格式版本不受支持：${integrity.integrityVersion}"
            }
            integrity.manifestSha256.takeIf { it.isNotBlank() }?.let { expected ->
                entries["manifest.json"]?.second?.takeIf { it != expected }?.let {
                    warnings += "manifest.json 校验失败"
                }
            }
        }
        val integrityFiles = integrity?.files.orEmpty()
        val integrityResources = integrity?.resources.orEmpty()
        if (integrity == null && integrityFiles.isEmpty() && integrityResources.isEmpty()) {
            warnings += "integrity.json 缺失，无法校验备份文件完整性"
        }
        val declaredEntries = (integrityFiles.map { it.name } + integrityResources.map { it.name }).toSet()
        if (declaredEntries.size != integrityFiles.size + integrityResources.size) {
            warnings += "manifest.json 存在重复文件声明"
        }
        validateCategories(parsedManifest, integrity?.recovery ?: BackupRecoveryIndex(), integrityResources, declaredEntries, warnings)
        validateCategoryCounts(parsedManifest, warnings)
        validateResourceAliases(integrityResources, integrity?.resourceAliases.orEmpty(), declaredEntries, warnings)
        validateSensitiveItems(root = null, recovery = integrity?.recovery ?: BackupRecoveryIndex(), declaredEntries = declaredEntries, warnings = warnings)
        (integrityFiles.map { Triple(it.name, it.size, it.sha256) } +
            integrityResources.map { Triple(it.name, it.size, it.sha256) }).forEach { triple ->
            val (name, size, hash) = triple
            val actual = entries[name]
            if (actual == null) warnings += "缺少文件：$name"
            else {
                if (actual.first != size) warnings += "文件大小不匹配：$name"
                if (actual.second != hash) warnings += "文件校验失败：$name"
            }
        }
        entries.keys
            .filterNot { it == "manifest.json" || it == "integrity.json" || it in declaredEntries }
            .forEach { warnings += "未登记文件：$it" }
        return BackupScanResult(false, parsedManifest, integrity, warnings)
    }

    fun scan(root: File): BackupScanResult {
        val manifestFile = File(root, "manifest.json")
        if (!manifestFile.isFile) {
            return BackupScanResult(legacyFormat = true)
        }
        val manifest = runCatching { parseManifest(manifestFile.readText()) }
            .getOrElse {
                return BackupScanResult(
                    false,
                    warnings = listOf("manifest.json 解析失败：${it.localizedMessage}"),
                )
            }
        val integrity = File(root, "integrity.json").takeIf(File::isFile)?.let { file ->
            runCatching {
                GSON.fromJson(file.readText(), BackupIntegrity::class.java)
            }.getOrElse {
                null
            }
        }
        val mergedManifest = manifest
        val warnings = mutableListOf<String>()
        warnings += integrity?.recovery?.warnings.orEmpty()
        if (mergedManifest.formatVersion != BACKUP_MANIFEST_FORMAT_VERSION) {
            warnings += "manifest.json 格式版本不受支持：${mergedManifest.formatVersion}"
        }
        if (integrity != null) {
            if (integrity.integrityVersion != BACKUP_INTEGRITY_FORMAT_VERSION) {
                warnings += "integrity.json 格式版本不受支持：${integrity.integrityVersion}"
            }
            integrity.manifestSha256.takeIf { it.isNotBlank() }?.let { expected ->
                if (File(root, "manifest.json").sha256() != expected) {
                    warnings += "manifest.json 校验失败"
                }
            }
        }
        val integrityFiles = integrity?.files.orEmpty()
        val integrityResources = integrity?.resources.orEmpty()
        if (integrity == null && integrityFiles.isEmpty() && integrityResources.isEmpty()) {
            warnings += "integrity.json 缺失，无法校验备份文件完整性"
        }
        integrityFiles.forEach { entry ->
            validateEntry(root, entry.name, entry.size, entry.sha256, warnings)
        }
        integrityResources.forEach { entry ->
            validateEntry(root, entry.name, entry.size, entry.sha256, warnings)
        }
        val declaredEntries = (integrityFiles.map { it.name } + integrityResources.map { it.name }).toSet()
        if (declaredEntries.size != integrityFiles.size + integrityResources.size) {
            warnings += "manifest.json 存在重复文件声明"
        }
        validateCategories(mergedManifest, integrity?.recovery ?: BackupRecoveryIndex(), integrityResources, declaredEntries, warnings)
        validateCategoryCounts(mergedManifest, warnings)
        validateResourceAliases(integrityResources, integrity?.resourceAliases.orEmpty(), declaredEntries, warnings)
        validateSensitiveItems(root, integrity?.recovery ?: BackupRecoveryIndex(), declaredEntries, warnings)
        val rootPath = root.canonicalFile.toPath()
        root.walkTopDown()
            .filter(File::isFile)
            .mapNotNull { file ->
                val relative = runCatching { rootPath.relativize(file.canonicalFile.toPath()).toString() }
                    .getOrNull()
                    ?.replace(File.separatorChar, '/')
                    ?: return@mapNotNull null
                relative to file
            }
            .filterNot { (name, _) -> name == "manifest.json" || name == "integrity.json" || name in declaredEntries }
            .forEach { (name, _) -> warnings += "未登记文件：$name" }
        return BackupScanResult(false, mergedManifest, integrity, warnings)
    }

    private fun validateCategories(
        manifest: BackupManifestDocument,
        recovery: BackupRecoveryIndex,
        resources: List<BackupManifestResource>,
        declaredEntries: Set<String>,
        warnings: MutableList<String>,
    ) {
        val resolvedCategories = manifest.categories.mapIndexed { index, category ->
            val id = recovery.categoryIds.getOrNull(index).orEmpty()
            BackupRecoveryCategory(
                id = id,
                name = category.name,
                status = category.status,
                detail = category.detail,
                count = category.count,
                files = recovery.categoryFiles[id].orEmpty(),
            )
        }
        if (recovery.categoryIds.size != manifest.categories.size) {
            warnings += "类别恢复索引数量与清单不一致"
        }
        if (recovery.sensitiveCategoryIds.size != manifest.sensitiveCategories.size) {
            warnings += "敏感类别恢复索引数量与清单不一致"
        }
        if (recovery.categoryIds.any { it.isBlank() } || recovery.categoryIds.distinct().size != recovery.categoryIds.size) {
            warnings += "类别恢复索引存在空值或重复 ID"
        }
        if (recovery.sensitiveCategoryIds.any { it.isBlank() } ||
            recovery.sensitiveCategoryIds.distinct().size != recovery.sensitiveCategoryIds.size
        ) {
            warnings += "敏感类别恢复索引存在空值或重复 ID"
        }
        val configIndexes = recovery.configItems.map { it.manifestIndex }
        if (configIndexes.any { it !in manifest.configItems.indices } || configIndexes.distinct().size != configIndexes.size) {
            warnings += "配置恢复索引与清单不一致"
        }
        if (recovery.configItems.any { it.key.isBlank() }) {
            warnings += "配置恢复键为空"
        }
        val categoryEntries = resolvedCategories.flatMap { it.files }
        if (resolvedCategories.map { it.id }.distinct().size != resolvedCategories.size) {
            warnings += "类别清单存在重复类别"
        }
        categoryEntries.filter { it !in declaredEntries }.forEach {
            warnings += "类别清单引用未声明文件：$it"
        }
        if (categoryEntries.toSet().size != categoryEntries.size) {
            warnings += "类别清单存在重复文件"
        }
        val resourceEntries = resources.map { it.name }.toSet()
        declaredEntries.filterNot { it in categoryEntries || it in resourceEntries }.forEach {
            warnings += "文件未归入任何类别：$it"
        }
    }

    private fun validateResourceAliases(
        resources: List<BackupManifestResource>,
        aliases: Map<String, String>,
        declaredEntries: Set<String>,
        warnings: MutableList<String>,
    ) {
        aliases.forEach { (alias, target) ->
            if (alias.isBlank()) warnings += "资源别名为空"
            if (target !in declaredEntries || target !in resources.map { it.name }) {
                warnings += "资源别名指向未声明资源：$alias -> $target"
            }
        }
    }

    private fun validateCategoryCounts(
        manifest: BackupManifestDocument,
        warnings: MutableList<String>,
    ) {
        manifest.categories.forEach { category ->
            if (category.count < 0) warnings += "类别数量无效：${category.name}=${category.count}"
        }
    }

    private fun validateSensitiveItems(
        root: File?,
        recovery: BackupRecoveryIndex,
        declaredEntries: Set<String>,
        warnings: MutableList<String>,
    ) {
        recovery.sensitiveItems.forEach { item ->
            if (item.isBlank()) warnings += "敏感项目标识为空"
        }
        val sensitiveFiles = mapOf(
            "WEBDAV_CREDENTIALS" to setOf("sensitiveConfig.xml"),
            "SERVER_CREDENTIALS" to setOf("serversSensitive.json"),
            "BOOK_SOURCE_AUTH" to setOf("bookSourceSensitive.json"),
            "REQUEST_HEADERS" to setOf("bookSourceSensitive.json", "rssSourcesSensitive.json"),
            "RSS_AUTH" to setOf("rssSourcesSensitive.json"),
            "TTS_API_KEYS" to setOf("httpTTSSensitive.json"),
            "DIRECT_LINK_CREDENTIALS" to setOf("directLinkUploadRule.json"),
        )
        sensitiveFiles.forEach { (category, fileNames) ->
            if (category !in recovery.sensitiveItems) return@forEach
            val declaredFiles = fileNames.filter { it in declaredEntries }
            if (declaredFiles.isEmpty()) {
                warnings += "敏感类别未登记载荷：$category"
                return@forEach
            }
            declaredFiles.forEach { fileName ->
                val file = root?.let { File(it, fileName) }
                if (file?.isFile == true) {
                    val encrypted = if (category == "WEBDAV_CREDENTIALS") {
                        runCatching {
                            val values = BackupConfigCodec.decodeWithReport(file.readText()).values
                            BackupSensitiveEnvelope.isEncrypted(values[PreferKey.webDavPassword]?.toString().orEmpty())
                        }.getOrDefault(false)
                    } else {
                        BackupSensitiveEnvelope.isEncrypted(file.readText())
                    }
                    if (!encrypted) warnings += "敏感载荷未加密：$fileName"
                }
            }
        }
    }

    private fun String.isSafeBackupEntry(): Boolean {
        if (isBlank() || startsWith("/") || contains('\\')) return false
        return split('/').none { it == ".." }
    }

    private fun validateEntry(
        root: File,
        name: String,
        size: Long,
        sha256: String,
        warnings: MutableList<String>,
    ) {
        val file = File(root, name)
        val rootPath = root.canonicalFile.toPath()
        val filePath = runCatching { file.canonicalFile.toPath() }.getOrNull()
        when {
            filePath == null || !filePath.startsWith(rootPath) -> warnings += "文件路径越界：$name"
            !file.isFile -> warnings += "缺少文件：$name"
            file.length() != size -> warnings += "文件大小不匹配：$name"
            file.sha256() != sha256 -> warnings += "文件校验失败：$name"
        }
    }

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var count = input.read(buffer)
            while (count >= 0) {
                if (count > 0) digest.update(buffer, 0, count)
                count = input.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
