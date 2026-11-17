package io.legado.app.help.storage

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.legado.app.utils.GSON
import java.nio.file.Files
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupManifestScannerTest {

    @Test
    fun `readable manifest and integrity file are merged for validation`() {
        val root = Files.createTempDirectory("split-manifest").toFile()
        try {
            val file = root.resolve("bookshelf.json").apply { writeText("[]") }
            val full = BackupManifestBuilder.build(
                root = root,
                files = listOf(file),
                categories = listOf(
                    BackupRecoveryCategory("bookshelf", "书架", "已备份", files = listOf("bookshelf.json")),
                ),
                appVersion = "test",
            )
            val readable = JsonObject().apply {
                add("备份信息", JsonObject().apply {
                    addProperty("清单格式版本", 1)
                    addProperty("生成应用版本", "test")
                })
                add("备份内容", JsonObject().apply {
                    add("类别", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("名称", "书架")
                            addProperty("状态", "已备份")
                            addProperty("数量", 0)
                        })
                    })
                    add("配置项", JsonArray())
                })
                add("未备份内容", JsonObject().apply {
                    add("类别", JsonArray())
                    add("配置项", JsonArray())
                })
                add("敏感信息", JsonArray())
            }
            root.resolve("manifest.json").writeText(GSON.toJson(readable))
            root.resolve("integrity.json").writeText(GSON.toJson(full.integrity.copy(recovery = full.recovery)))

            val result = BackupManifestScanner.scan(root)
            assertTrue(result.isUsable)
            assertEquals("bookshelf", result.categories.singleOrNull()?.id)
            assertTrue(result.warnings.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `missing integrity is reported without crashing`() {
        val root = Files.createTempDirectory("null-recovery").toFile()
        try {
            root.resolve("manifest.json").writeText(
                """{"备份信息":{"清单格式版本":1,"生成应用版本":"test"},"备份内容":{"类别":[],"配置项":[]},"未备份内容":{"类别":[],"配置项":[]},"敏感信息":[]}"""
            )
            val result = BackupManifestScanner.scan(root)
            assertFalse(result.legacyFormat)
            assertTrue(result.recovery != null)
            assertTrue(result.warnings.any { it.contains("integrity.json") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `null integrity and recovery are reported without crashing`() {
        val root = Files.createTempDirectory("null-manifest-sections").toFile()
        try {
            root.resolve("manifest.json").writeText(
                """{"formatVersion":1,"appVersion":"test","createdAt":1,"categories":null,"configItems":null,"sensitiveCategories":null,"integrity":null,"recovery":null}"""
            )
            val result = BackupManifestScanner.scan(root)
            assertFalse(result.legacyFormat)
            assertTrue(result.manifest != null)
            assertTrue(result.warnings.any { it.contains("integrity.json") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `legacy directory without manifest is accepted`() {
        val root = Files.createTempDirectory("legacy-backup").toFile()
        try {
            val result = BackupManifestScanner.scan(root)
            assertTrue(result.legacyFormat)
            assertTrue(result.warnings.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `tampered file is reported`() {
        val root = Files.createTempDirectory("manifest-backup").toFile()
        try {
            val file = root.resolve("bookshelf.json").apply { writeText("[]") }
            val manifest = BackupManifestBuilder.build(root, listOf(file))
            root.resolve("manifest.json").writeText(GSON.toJson(manifest.document))
            root.resolve("integrity.json").writeText(GSON.toJson(manifest.integrity))
            file.writeText("[tampered]")
            assertTrue(BackupManifestScanner.scan(root).warnings.any {
                it.contains("校验失败") || it.contains("大小不匹配")
            })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `zip scan reports tampered entry before restore`() {
        val root = Files.createTempDirectory("manifest-zip").toFile()
        try {
            val source = root.resolve("bookshelf.json").apply { writeText("[]") }
            val manifest = BackupManifestBuilder.build(root, listOf(source))
            val zip = root.resolve("backup.zip")
            ZipOutputStream(FileOutputStream(zip)).use { output ->
                output.putNextEntry(ZipEntry("bookshelf.json"))
                output.write("[tampered]".toByteArray())
                output.closeEntry()
                output.putNextEntry(ZipEntry("manifest.json"))
                output.write(GSON.toJson(manifest.document).toByteArray())
                output.closeEntry()
                output.putNextEntry(ZipEntry("integrity.json"))
                output.write(GSON.toJson(manifest.integrity).toByteArray())
                output.closeEntry()
            }
            val result = BackupManifestScanner.scanZip(zip.inputStream())
            assertTrue(result.warnings.any {
                it.contains("校验失败") || it.contains("大小不匹配")
            })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `real zip with encrypted sensitive payload passes preflight`() {
        val root = Files.createTempDirectory("sensitive-zip").toFile()
        try {
            val payload = root.resolve("servers.json").apply {
                // 预检只验证新信封标记；密码解密属于恢复阶段契约。
                writeText("LEGADO_SENSITIVE_V1:ciphertext")
            }
            val manifest = BackupManifestBuilder.build(
                root = root,
                files = listOf(payload),
                categories = listOf(
                    BackupRecoveryCategory("server", "服务器", "已写入", files = listOf("servers.json"))
                ),
                sensitiveIncluded = true,
                sensitiveItems = setOf("SERVER_CREDENTIALS"),
                appVersion = "test",
            )
            root.resolve("manifest.json").writeText(GSON.toJson(manifest.document))
            root.resolve("integrity.json").writeText(GSON.toJson(manifest.integrity))
            val zip = root.resolve("backup.zip")
            ZipOutputStream(FileOutputStream(zip)).use { output ->
                root.resolve("servers.json").inputStream().use { input ->
                    output.putNextEntry(ZipEntry("servers.json"))
                    input.copyTo(output)
                    output.closeEntry()
                }
                output.putNextEntry(ZipEntry("manifest.json"))
                output.write(root.resolve("manifest.json").readBytes())
                output.closeEntry()
            }
            val result = BackupManifestScanner.scanZip(zip.inputStream())
            assertTrue(result.isUsable)
            assertTrue(result.warnings.none { it.contains("敏感载荷未加密") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `invalid manifest is a failed new backup rather than a legacy backup`() {
        val root = Files.createTempDirectory("invalid-manifest").toFile()
        try {
            root.resolve("manifest.json").writeText("{invalid")
            val result = BackupManifestScanner.scan(root)
            assertFalse(result.legacyFormat)
            assertFalse(result.isUsable)
            assertTrue(result.warnings.any { it.contains("解析失败") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `blank sensitive item identifier is reported`() {
        val root = Files.createTempDirectory("sensitive-id").toFile()
        try {
            root.resolve("manifest.json").writeText(
                GSON.toJson(BackupManifestDocument(createdAt = 1L, appVersion = "1")),
            )
            root.resolve("integrity.json").writeText(
                GSON.toJson(BackupIntegrity(recovery = BackupRecoveryIndex(sensitiveItems = setOf("")))),
            )
            val result = BackupManifestScanner.scan(root)
            assertTrue(result.warnings.any { it.contains("敏感项目标识为空") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `sensitive category without encrypted payload is reported`() {
        val root = Files.createTempDirectory("sensitive-payload").toFile()
        try {
            val file = root.resolve("servers.json").apply { writeText("[]") }
            val manifest = BackupManifestBuilder.build(
                root = root,
                files = listOf(file),
                categories = listOf(
                    BackupRecoveryCategory("server", "服务器", "已写入", files = listOf("servers.json"))
                ),
                sensitiveItems = setOf("SERVER_CREDENTIALS"),
            )
            root.resolve("manifest.json").writeText(GSON.toJson(manifest.document))
            root.resolve("integrity.json").writeText(GSON.toJson(manifest.integrity))
            assertTrue(BackupManifestScanner.scan(root).warnings.any { it.contains("敏感载荷未加密") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `sensitive category without payload is reported`() {
        val root = Files.createTempDirectory("missing-sensitive-payload").toFile()
        try {
            root.resolve("manifest.json").writeText(
                GSON.toJson(BackupManifestDocument(createdAt = 1L, appVersion = "1")),
            )
            root.resolve("integrity.json").writeText(
                GSON.toJson(BackupIntegrity(recovery = BackupRecoveryIndex(sensitiveItems = setOf("SERVER_CREDENTIALS")))),
            )
            assertTrue(BackupManifestScanner.scan(root).warnings.any { it.contains("敏感类别未登记载荷") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `invalid category counts are reported`() {
        val root = Files.createTempDirectory("category-counts").toFile()
        try {
            root.resolve("manifest.json").writeText(
                GSON.toJson(
                    BackupManifestDocument(
                        createdAt = 1L,
                        appVersion = "1",
                        categories = listOf(
                            BackupManifestCategory("书架", "已写入", count = -1),
                            BackupManifestCategory("书架", "已写入"),
                        ),
                    ),
                ),
            )
            val warnings = BackupManifestScanner.scan(root).warnings
            assertTrue(warnings.any { it.contains("类别数量无效") })
            assertTrue(warnings.any { it.contains("重复类别") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `empty category list remains valid`() {
        val root = Files.createTempDirectory("legacy-category-counts").toFile()
        try {
            root.resolve("manifest.json").writeText(
                GSON.toJson(BackupManifestDocument(createdAt = 1L, appVersion = "1")),
            )
            assertTrue(BackupManifestScanner.scan(root).categories.isEmpty() == true)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `zip scan reports entries missing from manifest`() {
        val root = Files.createTempDirectory("extra-entry").toFile()
        try {
            val zip = root.resolve("backup.zip")
            ZipOutputStream(FileOutputStream(zip)).use { output ->
                output.putNextEntry(ZipEntry("manifest.json"))
                output.write(
                    GSON.toJson(
                        BackupManifestDocument(
                            createdAt = 1L,
                        )
                    ).toByteArray(),
                )
                output.closeEntry()
                output.putNextEntry(ZipEntry("unexpected.json"))
                output.write("{}".toByteArray())
                output.closeEntry()
            }
            val result = BackupManifestScanner.scanZip(zip.inputStream())
            assertTrue(result.warnings.any { it.contains("未登记") && it.contains("unexpected.json") })
        } finally {
            root.deleteRecursively()
        }
    }

}
