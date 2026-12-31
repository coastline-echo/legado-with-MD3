package io.legado.app.service

import io.legado.app.data.repository.toSettingsFingerprint
import io.legado.app.domain.gateway.CheckSourceSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceCheckQueueTest {

    @Test
    fun removalPrunesPendingWorkWithoutChangingHistory() {
        val batch = BookSourceCheckQueueEntry(ids = setOf("a", "b"))
        val onlyA = BookSourceCheckQueueEntry(ids = setOf("a"))
        val snapshot = BookSourceCheckQueueSnapshot(
            active = onlyA, queued = listOf(batch, onlyA), history = listOf(onlyA),
        ).withoutSources(setOf("a"))
        assertNull(snapshot.active)
        assertEquals(listOf(batch.copy(ids = setOf("b"))), snapshot.queued)
        assertEquals(listOf(onlyA), snapshot.history)
    }

    @Test
    fun `encode and decode round trip queue snapshot and reject corrupted or mismatched versions`() {
        val settingsJson = CheckSourceSettings(quickMode = true).toSettingsFingerprint()
        val entry = BookSourceCheckQueueEntry(
            ids = setOf("https://a.example.com", "https://b.example.com"),
            keyword = "凡人",
            settingsJson = settingsJson,
            taskId = "task-1",
            status = BookSourceCheckTaskStatus.Queued,
            createdAt = 1234L,
        )
        val snapshot = BookSourceCheckQueueSnapshot(
            active = entry.copy(taskId = "task-0", status = BookSourceCheckTaskStatus.Running),
            queued = listOf(entry),
            history = listOf(entry.copy(taskId = "task-old", status = BookSourceCheckTaskStatus.Succeeded)),
        )

        val encoded = encodeBookSourceCheckQueue(snapshot)!!
        assertTrue(hasPendingBookSourceCheckQueue(encoded))

        val decoded = decodeBookSourceCheckQueue(encoded)
        assertEquals(snapshot.active, decoded.active)
        assertEquals(snapshot.queued, decoded.queued)
        assertEquals(snapshot.history, decoded.history)

        // 空快照编码为 null
        assertNull(encodeBookSourceCheckQueue(BookSourceCheckQueueSnapshot()))

        // 损坏 JSON 或版本不匹配时安全兜底
        assertFalse(hasPendingBookSourceCheckQueue("{broken-json"))
        assertEquals(BookSourceCheckQueueSnapshot(), decodeBookSourceCheckQueue("{broken-json"))
        val mismatched = """{"version":999,"queued":[{"ids":["a"],"keyword":"x"}]}"""
        assertFalse(hasPendingBookSourceCheckQueue(mismatched))
        assertEquals(BookSourceCheckQueueSnapshot(), decodeBookSourceCheckQueue(mismatched))
    }

    @Test
    fun `enqueue deduplicates only matching keyword and settings while preserving distinct requests`() {
        val settingsA = CheckSourceSettings(quickMode = false).toSettingsFingerprint()
        val settingsB = CheckSourceSettings(quickMode = true).toSettingsFingerprint()
        val initial = BookSourceCheckQueueSnapshot(
            active = BookSourceCheckQueueEntry(
                ids = setOf("A"),
                keyword = "我的",
                settingsJson = settingsA,
                status = BookSourceCheckTaskStatus.Running,
            ),
            queued = listOf(
                BookSourceCheckQueueEntry(
                    ids = setOf("B"),
                    keyword = "我的",
                    settingsJson = settingsA,
                )
            ),
        )

        // 同关键词同设置：A（活动）和 B（排队）被去重，只保留 C
        val sameRequest = enqueueBookSourceCheckEntry(
            snapshot = initial,
            incoming = BookSourceCheckQueueEntry(
                ids = setOf("A", "B", "C"),
                keyword = "我的",
                settingsJson = settingsA,
            ),
            isGatewayRunning = true,
            activeGatewayIds = setOf("A"),
        )
        assertEquals(2, sameRequest.queued.size)
        assertEquals(setOf("C"), sameRequest.queued.last().ids)

        // 不同关键词：必须保留 A
        val diffKeyword = enqueueBookSourceCheckEntry(
            snapshot = sameRequest,
            incoming = BookSourceCheckQueueEntry(
                ids = setOf("A"),
                keyword = "剑来",
                settingsJson = settingsA,
            ),
            isGatewayRunning = true,
            activeGatewayIds = setOf("A"),
        )
        assertEquals(3, diffKeyword.queued.size)
        assertEquals(setOf("A"), diffKeyword.queued.last().ids)

        // 不同设置：必须保留 A
        val diffSettings = enqueueBookSourceCheckEntry(
            snapshot = diffKeyword,
            incoming = BookSourceCheckQueueEntry(
                ids = setOf("A"),
                keyword = "我的",
                settingsJson = settingsB,
            ),
            isGatewayRunning = true,
            activeGatewayIds = setOf("A"),
        )
        assertEquals(4, diffSettings.queued.size)
        assertEquals(setOf("A"), diffSettings.queued.last().ids)
    }

    @Test
    fun `restore moves interrupted active task back to queue head and caps history to 32`() {
        val active = BookSourceCheckQueueEntry(
            ids = setOf("A"),
            keyword = "我的",
            taskId = "active-task",
            status = BookSourceCheckTaskStatus.Running,
            startedAt = 100L,
        )
        val queued = BookSourceCheckQueueEntry(
            ids = setOf("B"),
            keyword = "我的",
            taskId = "queued-task",
        )
        val history = (1..40).map { index ->
            BookSourceCheckQueueEntry(
                ids = setOf("H$index"),
                keyword = "我的",
                taskId = "h-$index",
                status = BookSourceCheckTaskStatus.Succeeded,
            )
        }

        val restored = restorePendingBookSourceCheckQueue(
            BookSourceCheckQueueSnapshot(
                active = active,
                queued = listOf(queued),
                history = history,
            )
        )

        assertNull(restored.active)
        assertEquals(listOf("active-task", "queued-task"), restored.queued.map { it.taskId })
        assertEquals(BookSourceCheckTaskStatus.Queued, restored.queued.first().status)
        assertNull(restored.queued.first().startedAt)
        assertEquals(MAX_BOOK_SOURCE_CHECK_HISTORY, restored.history.size)
        assertEquals("h-9", restored.history.first().taskId)
        assertEquals("h-40", restored.history.last().taskId)
    }

    @Test
    fun `decode handles partial malformed json without npe and enqueue deduplicates active ids`() {
        val decoded = decodeBookSourceCheckQueue("""{"version":1,"active":{},"queued":[{}]}""")
        assertNull(decoded.active)
        assertTrue(decoded.queued.isEmpty())

        val activeSnapshot = BookSourceCheckQueueSnapshot(
            active = BookSourceCheckQueueEntry(ids = setOf("A"), keyword = "我的", settingsJson = "{}"),
        )
        // 即使 gateway 尚未切为 running，同配置 active 内的源也应去重
        val enqueued = enqueueBookSourceCheckEntry(
            snapshot = activeSnapshot,
            incoming = BookSourceCheckQueueEntry(ids = setOf("A", "B"), keyword = "我的", settingsJson = "{}"),
            isGatewayRunning = false,
            activeGatewayIds = emptySet(),
        )
        assertEquals(1, enqueued.queued.size)
        assertEquals(setOf("B"), enqueued.queued.single().ids)
    }
}
