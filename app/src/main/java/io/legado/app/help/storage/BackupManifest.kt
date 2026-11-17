package io.legado.app.help.storage

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** 备份 ZIP 清单和完整性文件的格式标识。 */
const val BACKUP_MANIFEST_FORMAT_VERSION = 1
const val BACKUP_INTEGRITY_FORMAT_VERSION = 1

/** 当前分支备份 ZIP 的唯一结构清单；清单不保存敏感字段原文。 */
data class BackupManifestDocument(
    val formatVersion: Int = BACKUP_MANIFEST_FORMAT_VERSION,
    val appVersion: String = "",
    val createdAt: Long,
    /** 类别、中文名称、状态和文件集中在同一项，避免平行映射产生矛盾。 */
    val categories: List<BackupManifestCategory> = emptyList(),
    val configItems: List<BackupManifestConfigItem> = emptyList(),
    val sensitiveCategories: List<BackupManifestSensitiveCategory> = emptyList(),
)

/** 清单中的恢复辅助数据，与用户可读项目分开存放。 */
data class BackupRecoveryIndex(
    /** 按用户清单类别顺序保存稳定 ID，避免使用显示名称作为索引。 */
    val categoryIds: List<String> = emptyList(),
    val sensitiveCategoryIds: List<String> = emptyList(),
    /** 按用户清单配置项顺序保存恢复所需的原始键。 */
    val configItems: List<BackupRecoveryConfigItem> = emptyList(),
    /** 类别与 ZIP 文件的归属关系，避免恢复时按文件名猜类别。 */
    val categoryFiles: Map<String, List<String>> = emptyMap(),
    val ignoredCategories: Set<String> = emptySet(),
    val restoreIgnoredCategories: Set<String> = emptySet(),
    val sensitiveIncluded: Boolean = false,
    val sensitiveItems: Set<String> = emptySet(),
    val weakProtection: Boolean = false,
    val warnings: List<String> = emptyList(),
)

/** integrity.json 的专用模型，只保存完整性校验和资源恢复数据。 */
data class BackupIntegrity(
    val integrityVersion: Int = BACKUP_INTEGRITY_FORMAT_VERSION,
    val manifestSha256: String = "",
    val files: List<BackupManifestFile> = emptyList(),
    val resources: List<BackupManifestResource> = emptyList(),
    val resourceAliases: Map<String, String> = emptyMap(),
    val recovery: BackupRecoveryIndex = BackupRecoveryIndex(),
)

/** 备份生成阶段的内部组合结果；不会直接序列化为单一用户清单。 */
data class BackupManifestBundle(
    val document: BackupManifestDocument,
    val integrity: BackupIntegrity,
)

val BackupManifestBundle.formatVersion: Int get() = document.formatVersion
val BackupManifestBundle.appVersion: String get() = document.appVersion
val BackupManifestBundle.createdAt: Long get() = document.createdAt
val BackupManifestBundle.categories: List<BackupManifestCategory> get() = document.categories
val BackupManifestBundle.configItems: List<BackupManifestConfigItem> get() = document.configItems
val BackupManifestBundle.sensitiveCategories: List<BackupManifestSensitiveCategory> get() = document.sensitiveCategories
val BackupManifestBundle.recoveryCategories: List<BackupRecoveryCategory>
    get() = document.categories.mapIndexed { index, category ->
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
val BackupManifestBundle.recoverySensitiveCategories: List<BackupRecoverySensitiveCategory>
    get() = document.sensitiveCategories.mapIndexed { index, category ->
        val id = recovery.sensitiveCategoryIds.getOrNull(index).orEmpty()
        BackupRecoverySensitiveCategory(id = id, name = category.name, status = category.status)
    }
val BackupManifestBundle.files: List<BackupManifestFile> get() = integrity.files
val BackupManifestBundle.resources: List<BackupManifestResource> get() = integrity.resources
val BackupManifestBundle.resourceAliases: Map<String, String> get() = integrity.resourceAliases
val BackupManifestBundle.recovery: BackupRecoveryIndex get() = integrity.recovery
val BackupManifestBundle.recoveryConfigItems: List<BackupRecoveryConfigItem>
    get() = recovery.configItems.filter { it.manifestIndex in configItems.indices }
val BackupManifestBundle.ignoredCategories: Set<String> get() = recovery.ignoredCategories
val BackupManifestBundle.restoreIgnoredCategories: Set<String> get() = recovery.restoreIgnoredCategories
val BackupManifestBundle.sensitiveIncluded: Boolean get() = recovery.sensitiveIncluded
val BackupManifestBundle.sensitiveItems: Set<String> get() = recovery.sensitiveItems
val BackupManifestBundle.weakProtection: Boolean get() = recovery.weakProtection
val BackupManifestBundle.warnings: List<String> get() = recovery.warnings

/** 用户清单中的类别记录，不携带稳定 ID 或文件归属。 */
data class BackupManifestCategory(
    val name: String = "",
    val status: String = "",
    val detail: String = "",
    val count: Int = 0,
)

/** 备份生成/恢复索引中的类别记录。 */
data class BackupRecoveryCategory(
    val id: String = "",
    val name: String = "",
    val status: String = "",
    val detail: String = "",
    val count: Int = 0,
    val files: List<String> = emptyList(),
)

/** 用户清单中的配置记录，不携带原始配置键。 */
data class BackupManifestConfigItem(
    val name: String,
    val status: String,
    val detail: String = "",
)

/** 备份快照阶段的配置记录，供 Builder 同时生成用户清单和恢复索引。 */
data class BackupConfigSnapshotItem(
    val key: String,
    val name: String,
    val status: String,
    val detail: String = "",
)

/** 恢复索引中的配置记录。 */
data class BackupRecoveryConfigItem(
    val key: String,
    /** 指向 manifest.configItems 的稳定位置；不重复保存名称和状态。 */
    val manifestIndex: Int = -1,
)

/** 用户清单中的敏感类别记录。 */
data class BackupManifestSensitiveCategory(
    val name: String = "",
    val status: String = "",
)

/** 恢复索引中的敏感类别记录。 */
data class BackupRecoverySensitiveCategory(
    val id: String = "",
    val name: String = "",
    val status: String = "",
)

data class BackupManifestFile(
    val name: String,
    val size: Long,
    val sha256: String,
)

data class BackupManifestResource(
    val name: String,
    val sha256: String,
    val size: Long,
)

/** 只负责把用户清单模型写成 manifest.json 的可读结构，不参与恢复或备份策略。 */
object BackupManifestJsonWriter {

    fun toJson(document: BackupManifestDocument): JsonObject = JsonObject().apply {
        add("备份信息", JsonObject().apply {
            addProperty("清单格式版本", document.formatVersion)
            addProperty("生成应用版本", document.appVersion)
            addProperty(
                "备份时间",
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                    .format(Date(document.createdAt)),
            )
        })

        fun readableItem(name: String, status: String, detail: String? = null): JsonObject =
            JsonObject().apply {
                addProperty("名称", name)
                addProperty("状态", status)
                detail?.takeIf { it.isNotBlank() }?.let { addProperty("原因", it) }
            }

        fun readableConfigItems(items: Collection<BackupManifestConfigItem>): JsonArray =
            JsonArray().apply {
                items.forEach { item ->
                    add(readableItem(item.name, item.status, item.detail))
                }
            }

        val backedCategories = JsonArray()
        val notBackedCategories = JsonArray()
        document.categories.forEach { category ->
            readableItem(category.name, category.status, category.detail).apply {
                addProperty("数量", category.count)
                if (category.status == "已备份") {
                    backedCategories.add(this)
                } else {
                    notBackedCategories.add(this)
                }
            }
        }

        add("备份内容", JsonObject().apply {
            add("类别", backedCategories)
            add("配置项", readableConfigItems(document.configItems.filter { it.status == "已写入" }))
        })
        add("未备份内容", JsonObject().apply {
            add("类别", notBackedCategories)
            add("配置项", readableConfigItems(document.configItems.filter { it.status != "已写入" }))
        })
        add("敏感信息", JsonArray().apply {
            document.sensitiveCategories.forEach { add(readableItem(it.name, it.status)) }
        })
    }
}

object BackupManifestBuilder {

    fun build(
        root: File,
        files: Collection<File>,
        categories: Collection<BackupRecoveryCategory> = emptyList(),
        sensitiveCategories: Collection<BackupRecoverySensitiveCategory> = emptyList(),
        ignoredCategories: Set<String> = emptySet(),
        restoreIgnoredCategories: Set<String> = emptySet(),
        configItems: Collection<BackupConfigSnapshotItem> = emptyList(),
        resources: Collection<File> = emptyList(),
        resourceAliases: Map<String, String> = emptyMap(),
        appVersion: String = "",
        sensitiveIncluded: Boolean = false,
        sensitiveItems: Set<String> = emptySet(),
        weakProtection: Boolean = false,
        warnings: List<String> = emptyList(),
    ): BackupManifestBundle {
        val rootPath = root.canonicalFile.toPath()
        val fileEntries = files.mapNotNull { file ->
            val canonical = file.canonicalFile
            if (!canonical.isFile || !canonical.toPath().startsWith(rootPath)) return@mapNotNull null
            BackupManifestFile(
                name = rootPath.relativize(canonical.toPath()).toString().replace(File.separatorChar, '/'),
                size = canonical.length(),
                sha256 = canonical.sha256(),
            )
        }.sortedBy { it.name }
        val resourceEntries = resources.mapNotNull { file ->
            val canonical = file.canonicalFile
            if (!canonical.isFile || !canonical.toPath().startsWith(rootPath)) return@mapNotNull null
            BackupManifestResource(
                name = rootPath.relativize(canonical.toPath()).toString().replace(File.separatorChar, '/'),
                sha256 = canonical.sha256(),
                size = canonical.length(),
            )
        }.sortedBy { it.name }
        // 调用方在备份快照入口已过滤永久排除项；Builder 只负责排序和建模，
        // 不再重复承担备份策略。用户清单分为“备份内容/未备份内容”两段，
        // 因此必须先排列已备份项，再排列其他项，保证恢复索引序号与解析后的清单顺序一致。
        val sortedCategories = categories.sortedWith(
            compareBy<BackupRecoveryCategory>({ it.status != "已备份" }, { it.name }, { it.id })
        )
        val sortedConfigItems = configItems.sortedWith(
            compareBy<BackupConfigSnapshotItem>({ it.status != "已写入" }, { it.status }, { it.name }, { it.key })
        )
        return BackupManifestBundle(
            document = BackupManifestDocument(
                createdAt = System.currentTimeMillis(),
                appVersion = appVersion,
                categories = sortedCategories.map { BackupManifestCategory(it.name, it.status, it.detail, it.count) },
                sensitiveCategories = sensitiveCategories.map { BackupManifestSensitiveCategory(it.name, it.status) },
                configItems = sortedConfigItems.map {
                    BackupManifestConfigItem(name = it.name, status = it.status, detail = it.detail)
                },
            ),
            integrity = BackupIntegrity(
                files = fileEntries,
                resources = resourceEntries,
                resourceAliases = resourceAliases.toSortedMap(),
                recovery = BackupRecoveryIndex(
                    configItems = sortedConfigItems.mapIndexed { index, item ->
                        BackupRecoveryConfigItem(key = item.key, manifestIndex = index)
                    },
                    categoryIds = sortedCategories.map { it.id },
                    sensitiveCategoryIds = sensitiveCategories.map { it.id },
                    categoryFiles = sortedCategories.associate { it.id to it.files },
                    ignoredCategories = ignoredCategories.toSortedSet(),
                    restoreIgnoredCategories = restoreIgnoredCategories.toSortedSet(),
                    sensitiveIncluded = sensitiveIncluded,
                    sensitiveItems = sensitiveItems.toSortedSet(),
                    weakProtection = weakProtection,
                    warnings = warnings.toSortedSet().toList(),
                ),
            ),
        )
    }

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(this).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var count = input.read(buffer)
            while (count >= 0) {
                if (count > 0) digest.update(buffer, 0, count)
                count = input.read(buffer)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }
}
