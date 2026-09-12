package io.legado.app.ui.book.source.dedup

import androidx.compose.runtime.Immutable
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.usecase.BookSourceAvailabilityCapability
import io.legado.app.domain.usecase.BookSourceMatchLevel
import io.legado.app.domain.usecase.BookSourceMatchType
import io.legado.app.domain.usecase.BookSourceRecommendationReason
import io.legado.app.domain.usecase.BookSourceRelationNote
import io.legado.app.domain.usecase.BookSourceRelationshipEvidence
import io.legado.app.domain.usecase.BookSourceRuleProfile
import io.legado.app.utils.BookSourceDedupSearchResolution
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** 去重页展示的单个书源快照；不承载导入流程状态。 */
@Immutable
data class BookSourceDedupSourceUi(
    val sourceUrl: String,
    val name: String,
    val enabled: Boolean,
    val referencedBookCount: Int,
    val score: Int,
    val reasons: ImmutableList<BookSourceRecommendationReason>,
    val hasCookie: Boolean,
    val hasVariablesOrCache: Boolean,
    val rules: BookSourceRuleProfile,
    val availabilityScore: Int = 0,
    val retentionValue: Int = 0,
    val evidenceTypes: ImmutableList<BookSourceMatchType> = persistentListOf(),
    val relationshipEvidence: ImmutableList<BookSourceRelationshipEvidence> = persistentListOf(),
    val availabilityCapabilities: ImmutableList<BookSourceAvailabilityCapability> = persistentListOf(),
    val checkStatus: BookSourceCheckStatus? = null,
    val searchResolution: BookSourceDedupSearchResolution = BookSourceDedupSearchResolution.Invalid,
)

/** 去重页的主候选组；弱关系通过 [level] 和 [relationNote] 明确标识。 */
@Immutable
data class BookSourceDedupGroupUi(
    val matchType: BookSourceMatchType,
    val sources: ImmutableList<BookSourceDedupSourceUi>,
    val recommendedSourceUrl: String,
    val ignored: Boolean = false,
    val groupId: String = "",
    val level: BookSourceMatchLevel = BookSourceMatchLevel.WeakHint,
    val relationNote: BookSourceRelationNote? = null,
    val referencedBookCount: Int = 0,
)
