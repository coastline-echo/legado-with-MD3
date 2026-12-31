package io.legado.app.service

import io.legado.app.domain.usecase.deduplicateBookSourceCheckIds
import io.legado.app.utils.GSON
import java.util.UUID

const val BOOK_SOURCE_CHECK_QUEUE_VERSION = 1
const val MAX_BOOK_SOURCE_CHECK_HISTORY = 32

enum class BookSourceCheckTaskStatus {
    Queued,
    Running,
    Succeeded,
    Failed,
    Cancelled,
}

data class BookSourceCheckQueueEntry(
    val ids: Set<String> = emptySet(),
    val keyword: String = "",
    val settingsJson: String? = null,
    val taskId: String = UUID.randomUUID().toString(),
    val status: BookSourceCheckTaskStatus = BookSourceCheckTaskStatus.Queued,
    val createdAt: Long = System.currentTimeMillis(),
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
)

data class BookSourceCheckQueueSnapshot(
    val version: Int = BOOK_SOURCE_CHECK_QUEUE_VERSION,
    val active: BookSourceCheckQueueEntry? = null,
    val queued: List<BookSourceCheckQueueEntry> = emptyList(),
    val history: List<BookSourceCheckQueueEntry> = emptyList(),
)

internal fun BookSourceCheckQueueSnapshot.withoutSources(ids: Set<String>): BookSourceCheckQueueSnapshot {
    fun prune(entry: BookSourceCheckQueueEntry): BookSourceCheckQueueEntry? {
        val remaining = entry.ids - ids
        return if (remaining.isEmpty()) null else entry.copy(ids = remaining)
    }
    return copy(active = active?.let(::prune), queued = queued.mapNotNull(::prune))
}

/** 将书源校验队列快照编码为 JSON；全部为空时返回 null 以便清理存储键。 */
fun encodeBookSourceCheckQueue(snapshot: BookSourceCheckQueueSnapshot): String? {
    val trimmedHistory = snapshot.history.takeLast(MAX_BOOK_SOURCE_CHECK_HISTORY)
    if (snapshot.active == null && snapshot.queued.isEmpty() && trimmedHistory.isEmpty()) {
        return null
    }
    return GSON.toJson(
        snapshot.copy(
            version = BOOK_SOURCE_CHECK_QUEUE_VERSION,
            history = trimmedHistory,
        )
    )
}

/** 从 JSON 解码校验队列快照；损坏或版本不匹配的旧数据安全回退为空快照。 */
fun decodeBookSourceCheckQueue(raw: String?): BookSourceCheckQueueSnapshot {
    if (raw.isNullOrBlank()) return BookSourceCheckQueueSnapshot()
    return runCatching {
        val decoded = GSON.fromJson(raw, BookSourceCheckQueueSnapshot::class.java)
            ?: return@runCatching BookSourceCheckQueueSnapshot()
        if (decoded.version != BOOK_SOURCE_CHECK_QUEUE_VERSION) {
            return@runCatching BookSourceCheckQueueSnapshot()
        }
        val safeQueued = sanitizeEntries(decoded.queued)
        val safeHistory = sanitizeEntries(decoded.history).takeLast(MAX_BOOK_SOURCE_CHECK_HISTORY)
        val safeActive = decoded.active?.let(::sanitizeEntry)
        BookSourceCheckQueueSnapshot(
            version = BOOK_SOURCE_CHECK_QUEUE_VERSION,
            active = safeActive,
            queued = safeQueued,
            history = safeHistory,
        )
    }.getOrDefault(BookSourceCheckQueueSnapshot())
}

@Suppress("USELESS_ELVIS")
private fun sanitizeEntries(entries: List<BookSourceCheckQueueEntry>?): List<BookSourceCheckQueueEntry> =
    entries.orEmpty().mapNotNull(::sanitizeEntry)

@Suppress("USELESS_ELVIS")
private fun sanitizeEntry(entry: BookSourceCheckQueueEntry): BookSourceCheckQueueEntry? {
    val safeIds = entry.ids?.filterTo(linkedSetOf()) { it.isNotBlank() }.orEmpty()
    if (safeIds.isEmpty()) return null
    return entry.copy(
        ids = safeIds,
        keyword = entry.keyword ?: "",
        taskId = entry.taskId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
        status = entry.status ?: BookSourceCheckTaskStatus.Queued,
    )
}

/** 判断持久化队列中是否仍有待用户确认恢复的未完成任务。 */
fun hasPendingBookSourceCheckQueue(raw: String?): Boolean {
    val snapshot = decodeBookSourceCheckQueue(raw)
    return snapshot.active != null || snapshot.queued.isNotEmpty()
}

/** 进程重启后恢复队列：把中断前的活动任务移回等待队首，不自动触发联网。 */
fun restorePendingBookSourceCheckQueue(
    snapshot: BookSourceCheckQueueSnapshot,
): BookSourceCheckQueueSnapshot {
    val restoredQueued = buildList {
        snapshot.active?.let {
            add(
                it.copy(
                    status = BookSourceCheckTaskStatus.Queued,
                    startedAt = null,
                    finishedAt = null,
                )
            )
        }
        addAll(snapshot.queued)
    }
    return snapshot.copy(
        version = BOOK_SOURCE_CHECK_QUEUE_VERSION,
        active = null,
        queued = restoredQueued,
        history = snapshot.history.takeLast(MAX_BOOK_SOURCE_CHECK_HISTORY),
    )
}

/**
 * 将新请求加入校验队列：
 * 仅移除与当前活动/排队任务中「关键词且设置完全一致」的重复书源 ID；
 * 不同关键词或不同设置的请求必须完整保留。
 */
fun enqueueBookSourceCheckEntry(
    snapshot: BookSourceCheckQueueSnapshot,
    incoming: BookSourceCheckQueueEntry,
    isGatewayRunning: Boolean,
    activeGatewayIds: Set<String>,
): BookSourceCheckQueueSnapshot {
    if (incoming.ids.isEmpty()) return snapshot
    val active = snapshot.active
    val sameActiveConfig = active != null &&
        active.keyword == incoming.keyword &&
        active.settingsJson == incoming.settingsJson
    val activeIds = buildSet {
        if (isGatewayRunning && (active == null || sameActiveConfig)) {
            addAll(activeGatewayIds)
        }
        if (sameActiveConfig) {
            addAll(active.ids)
        }
    }
    val queuedIds = snapshot.queued.asSequence()
        .filter { it.keyword == incoming.keyword && it.settingsJson == incoming.settingsJson }
        .flatMap { it.ids.asSequence() }
        .toSet()
    val newIds = deduplicateBookSourceCheckIds(incoming.ids, activeIds, queuedIds)
    if (newIds.isEmpty()) return snapshot
    return snapshot.copy(
        queued = snapshot.queued + incoming.copy(
            ids = newIds,
            status = BookSourceCheckTaskStatus.Queued,
        )
    )
}
