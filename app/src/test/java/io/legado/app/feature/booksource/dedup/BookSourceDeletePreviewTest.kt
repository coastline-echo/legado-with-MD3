package io.legado.app.feature.booksource.dedup

import io.legado.app.domain.usecase.CredentialMigrationDecision
import io.legado.app.feature.booksource.delete.BookSourceBookMatchUi
import io.legado.app.feature.booksource.delete.BookSourceDeleteImpactItemUi
import io.legado.app.feature.booksource.delete.BookSourceDeletePreviewState
import io.legado.app.feature.booksource.delete.BookSourceDeleteTargetOptionUi
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceDeletePreviewTest {
    private val item = BookSourceDeleteImpactItemUi("a", "A", 1, 0, 0, 1, 0, hasCredentials = true)
    private val preview = BookSourceDeletePreviewState(
        sourceUrls = persistentSetOf("a", "b"),
        loading = false,
        items = persistentListOf(item, BookSourceDeleteImpactItemUi("b", "B", 0, 0, 0, 0, 0)),
        targetOptions = persistentListOf(BookSourceDeleteTargetOptionUi("c", "C")),
    )

    @Test
    fun `changing targets requires fresh consent and never targets a hidden unaffected source`() {
        val updated = preview.copy(
            credentialDecision = CredentialMigrationDecision.Move,
            overwriteDataConflicts = true,
        ).selectTarget(null, "c")
        assertEquals(mapOf("a" to "c"), updated.targetsBySource)
        assertEquals(CredentialMigrationDecision.Unspecified, updated.credentialDecision)
        assertFalse(updated.overwriteDataConflicts)
        assertFalse(updated.canConfirmMigrate)
        assertTrue(updated.copy(credentialDecision = CredentialMigrationDecision.Delete).canConfirmMigrate)
    }

    @Test
    fun `source override applies to all matching books and does not claim verification`() {
        val updated = preview.copy(
            matches = persistentListOf(BookSourceBookMatchUi("a", "url", "title", "author", null)),
            targetsBySource = persistentMapOf("a" to "old"),
        ).selectTarget("a", "c")
        assertEquals("c", updated.matches.single().targetUrl)
        assertFalse(updated.matches.single().verified)
    }
}
