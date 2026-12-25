package io.legado.app.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceDeleteMigrationPolicyTest {

    @Test
    fun `acceptance 8 validates per-source targets and allows unreferenced deletion`() {
        val validation = validateBatchDeleteTargets(
            sourceUrls = setOf("https://unused.example.com", "https://used1.example.com", "https://used2.example.com"),
            referencedBookCounts = mapOf(
                "https://unused.example.com" to 0,
                "https://used1.example.com" to 3,
                "https://used2.example.com" to 1,
            ),
            migrationTargets = mapOf(
                "https://used1.example.com" to "https://targetA.example.com",
                "https://used2.example.com" to "https://targetB.example.com",
            ),
        )
        assertTrue(validation.canProceed)

        val invalidTarget = validateBatchDeleteTargets(
            sourceUrls = setOf("https://used1.example.com", "https://used2.example.com"),
            referencedBookCounts = mapOf(
                "https://used1.example.com" to 2,
                "https://used2.example.com" to 1,
            ),
            migrationTargets = mapOf(
                "https://used1.example.com" to "https://used2.example.com",
                "https://used2.example.com" to null,
            ),
        )
        assertFalse(invalidTarget.canProceed)
        assertTrue("https://used2.example.com" in invalidTarget.missingTargetSourceUrls)
        assertEquals("https://used2.example.com", invalidTarget.invalidTargetSourceUrls["https://used1.example.com"])
    }

    @Test
    fun `acceptance 8 protects shared cookies and conflicts and never deletes on migration failure`() {
        val cookieImpact = findCookieImpact(
            sourceUrl = "https://sub1.example.com",
            allCookieUrls = listOf("example.com", "https://other.org"),
            allSourceUrls = listOf("https://sub1.example.com", "https://sub2.example.com"),
        )
        assertEquals(listOf("example.com"), cookieImpact.cookieUrls)
        assertEquals(listOf("https://sub2.example.com"), cookieImpact.sharedCookieSourceUrls)

        assertEquals(
            CookieMigrationDecision.Keep,
            classifyCookieMigration(
                oldDomain = "example.com",
                targetDomain = "example.com",
                targetHasCookie = false,
                sharedByOtherSources = true,
            ),
        )
        assertEquals(
            CookieMigrationDecision.Confirm,
            classifyCookieMigration(
                oldDomain = "example.com",
                targetDomain = "example.com",
                targetHasCookie = true,
                sharedByOtherSources = false,
            ),
        )

        val dataPlan = planSourceDataMigration(
            oldData = mapOf(
                "sourceVariable_old" to """{"token":"123"}""",
                "loginHeader_old" to """{"Cookie":"a=1"}""",
            ),
            targetData = mapOf(
                "sourceVariable_old" to """{"token":"999"}""",
            ),
        )
        val byKey = dataPlan.associateBy { it.key }
        assertEquals(SourceDataMigrationDecision.Confirm, byKey["sourceVariable_old"]?.decision)
        assertEquals(SourceDataMigrationDecision.Move, byKey["loginHeader_old"]?.decision)

        assertFalse(canDeleteSourceAfterMigration(migrationSucceeded = false, unresolvedConflicts = emptyList()))
        assertFalse(canDeleteSourceAfterMigration(migrationSucceeded = true, unresolvedConflicts = listOf("sourceVariable_old")))
        assertTrue(canDeleteSourceAfterMigration(migrationSucceeded = true, unresolvedConflicts = emptyList()))
    }

    @Test
    fun `classifies explicit and unknown cache keys accurately`() {
        val url = "https://api.example.com"
        assertEquals(SourceCacheOwnership.Explicit, classifySourceCacheKey("sourceVariable_$url", url))
        assertEquals(SourceCacheOwnership.Explicit, classifySourceCacheKey("v_${url}_1", url))
        assertEquals(SourceCacheOwnership.Explicit, classifySourceCacheKey("userInfo_$url", url))
        assertEquals(SourceCacheOwnership.Explicit, classifySourceCacheKey("loginHeader_$url", url))
        assertEquals(SourceCacheOwnership.Unknown, classifySourceCacheKey("custom_cache_${url}_data", url))
        assertEquals(null, classifySourceCacheKey("unrelated_key", url))
        assertEquals(null, classifySourceCacheKey("sourceVariable_a", ""))
    }

    @Test
    fun `cookieDomainOf preserves full ipv4 hosts instead of truncating`() {
        assertEquals("192.168.1.1", cookieDomainOf("http://192.168.1.1:8080"))
        assertEquals("10.0.1.1", cookieDomainOf("http://10.0.1.1"))
    }
}
