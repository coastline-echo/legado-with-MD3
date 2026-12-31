package io.legado.app.feature.booksource.delete

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import io.legado.app.domain.usecase.BookSourceDeleteExecutionOutcome
import io.legado.app.domain.usecase.BookSourceDeleteImpactSummary
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentMapOf
import io.legado.app.domain.usecase.BookSourceDataType
import io.legado.app.domain.usecase.CookieMigrationDecision
import io.legado.app.domain.usecase.CredentialMigrationDecision
import io.legado.app.domain.usecase.canMoveCredentials
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap

@Immutable
data class BookSourceBookMatchUi(
    val sourceUrl: String,
    val bookUrl: String,
    val name: String,
    val author: String,
    val targetUrl: String?,
    val verified: Boolean = targetUrl != null,
)

@Immutable
data class BookSourceDeleteImpactItemUi(
    val sourceUrl: String,
    val sourceName: String,
    val referencedBookCount: Int,
    val cookieCount: Int,
    val sharedCookieSourceCount: Int,
    val explicitCacheCount: Int,
    val unknownCacheCount: Int,
    val fileCacheCount: Int = 0,
    val fileCacheBytes: Long = 0L,
    val hasCredentials: Boolean = false,
    val revision: String = "",
) {
    val hasImpact: Boolean
        get() = referencedBookCount > 0 || cookieCount > 0 || explicitCacheCount > 0 || unknownCacheCount > 0
}

@Immutable
data class BookSourceDeleteTargetOptionUi(
    val sourceUrl: String,
    val sourceName: String,
    val fingerprint: String = "",
)

@Immutable
data class BookSourceDeleteOutcomeUi(
    val sourceUrl: String,
    val targetUrl: String?,
    val migratedSucceeded: Boolean,
    val deleted: Boolean,
    val failureReason: String? = null,
    val conflictKeys: ImmutableList<String> = persistentListOf(),
)

@Stable
data class BookSourceDeletePreviewState(
    val sourceUrls: ImmutableSet<String>,
    val items: ImmutableList<BookSourceDeleteImpactItemUi> = persistentListOf(),
    val targetOptions: ImmutableList<BookSourceDeleteTargetOptionUi> = persistentListOf(),
    val targetsBySource: ImmutableMap<String, String?> = persistentMapOf(),
    val matches: ImmutableList<BookSourceBookMatchUi> = persistentListOf(),
    val matching: Boolean = false,
    val credentialDecision: CredentialMigrationDecision = CredentialMigrationDecision.Unspecified,
    val cookieDecision: CookieMigrationDecision = CookieMigrationDecision.Keep,
    val overwriteDataConflicts: Boolean = false,
    val deleteUnknownCache: Boolean = false,
    val loading: Boolean = true,
    val executing: Boolean = false,
    /** 执行期源级进度：当前序号（从 1 开始）。 */
    val progressCurrent: Int = 0,
    /** 执行期源级进度：待处理总数。 */
    val progressTotal: Int = 0,
    /** 执行期源级进度：当前正在处理的书源名称。 */
    val progressSourceName: String = "",
    val outcomes: ImmutableList<BookSourceDeleteOutcomeUi> = persistentListOf(),
) {
    val requiresMigration: Boolean
        get() = items.any { it.hasImpact }

    /** 执行期是否已有可展示的确定进度。 */
    val hasProgress: Boolean
        get() = progressTotal > 0

    val progressFraction: Float
        get() = if (progressTotal > 0) {
            (progressCurrent.toFloat() / progressTotal).coerceIn(0f, 1f)
        } else {
            0f
        }

    val canMoveAllCredentials: Boolean
        get() = items.filter { it.hasCredentials }.all { item ->
            targetsBySource[item.sourceUrl]?.let { canMoveCredentials(item.sourceUrl, it) } == true
        }

    // 手动改目标时，不能把原目标的敏感授权和校验结果带到新目标。
    fun selectTarget(sourceUrl: String?, targetUrl: String): BookSourceDeletePreviewState {
        val targets = targetsBySource.toMutableMap()
        items.filter { it.hasImpact && (sourceUrl == null || it.sourceUrl == sourceUrl) }
            .forEach { targets[it.sourceUrl] = targetUrl }
        return copy(
            targetsBySource = targets.toImmutableMap(),
            credentialDecision = CredentialMigrationDecision.Unspecified,
            cookieDecision = CookieMigrationDecision.Keep,
            overwriteDataConflicts = false,
            matches = matches.map {
                if (sourceUrl == null || it.sourceUrl == sourceUrl) it.copy(targetUrl = targetUrl, verified = false)
                else it
            }.toImmutableList(),
        )
    }

    val canConfirmMigrate: Boolean
        get() {
            if (loading || executing || matching || targetOptions.isEmpty() || !requiresMigration) return false
            if (items.any { it.hasCredentials } && credentialDecision == CredentialMigrationDecision.Unspecified) return false
            if (credentialDecision == CredentialMigrationDecision.Move && !canMoveAllCredentials) return false
            val unmatched = matches.filter { it.targetUrl == null }.mapTo(hashSetOf()) { it.sourceUrl }
            return items.any { it.hasImpact && it.sourceUrl !in unmatched } &&
                items.all { !it.hasImpact || it.sourceUrl in unmatched || !targetsBySource[it.sourceUrl].isNullOrBlank() }
        }
}

/** 将领域删除影响摘要转为 UI 模型。 */
fun BookSourceDeleteImpactSummary.toDeleteImpactItemUi(
    sourceName: String,
): BookSourceDeleteImpactItemUi = BookSourceDeleteImpactItemUi(
    sourceUrl = sourceUrl,
    sourceName = sourceName.ifBlank { sourceUrl },
    referencedBookCount = referencedBookCount,
    cookieCount = cookieUrls.size,
    sharedCookieSourceCount = sharedCookieSourceUrls.size,
    explicitCacheCount = sourceDataItems.size,
    revision = revision,
    hasCredentials = sourceDataItems.any {
        it.type == BookSourceDataType.UserInfo || it.type == BookSourceDataType.LoginHeader
    },
    unknownCacheCount = unknownSourceDataItems.size,
    fileCacheCount = fileCacheItems.size,
    fileCacheBytes = fileCacheItems.sumOf { it.sizeBytes },
)

/** 将领域删除执行结果转为不可变 UI 模型。 */
fun BookSourceDeleteExecutionOutcome.toUi(): BookSourceDeleteOutcomeUi = BookSourceDeleteOutcomeUi(
    sourceUrl = sourceUrl,
    targetUrl = targetUrl,
    migratedSucceeded = migratedSucceeded,
    deleted = deleted,
    failureReason = failureReason,
    conflictKeys = conflictKeys.toImmutableList(),
)
