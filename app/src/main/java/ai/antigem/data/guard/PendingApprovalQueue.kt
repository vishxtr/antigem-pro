package ai.antigem.data.guard

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Thread-safe FIFO approval queue for parallel `antipro-guard` tool calls.
 * Parks callers on `CompletableDeferred<Boolean>` instead of stacking overlapping dialogs.
 */
object PendingApprovalQueue {

    data class PendingItem(
        val requestId: String,
        val sessionId: String,
        val riskLevel: RiskLevel,
        val summary: String,
        val impactPreview: List<String>,
        val requireBiometric: Boolean,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private val lock = Any()
    private val queue = ArrayDeque<PendingItem>()
    private val waiters = HashMap<String, CompletableDeferred<Boolean>>()

    private val _pending = MutableStateFlow<List<PendingItem>>(emptyList())
    val pending: StateFlow<List<PendingItem>> = _pending.asStateFlow()

    /** Enqueues a request without blocking (for sync callers/tests/notifications). */
    fun enqueue(item: PendingItem): CompletableDeferred<Boolean> {
        val deferred = CompletableDeferred<Boolean>()
        synchronized(lock) {
            queue.removeAll { it.requestId == item.requestId }
            queue.addLast(item)
            waiters[item.requestId] = deferred
            _pending.value = queue.toList()
        }
        return deferred
    }

    /** Suspends until approved/denied via Control Hub, notification action, or BiometricApprovalActivity. */
    suspend fun awaitDecision(item: PendingItem, timeoutMs: Long? = null): Boolean {
        val deferred = enqueue(item)
        return try {
            if (timeoutMs != null && timeoutMs > 0L) {
                withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
            } else {
                deferred.await()
            }
        } finally {
            synchronized(lock) {
                queue.removeAll { it.requestId == item.requestId }
                waiters.remove(item.requestId)
                _pending.value = queue.toList()
            }
        }
    }

    fun resolve(requestId: String, granted: Boolean): Boolean {
        val deferred = synchronized(lock) {
            queue.removeAll { it.requestId == requestId }
            _pending.value = queue.toList()
            waiters.remove(requestId)
        } ?: return false
        return deferred.complete(granted)
    }

    fun head(): PendingItem? = synchronized(lock) { queue.firstOrNull() }

    fun count(): Int = synchronized(lock) { queue.size }

    fun clearForTests() = synchronized(lock) {
        waiters.values.forEach { it.complete(false) }
        waiters.clear()
        queue.clear()
        _pending.value = emptyList()
    }
}
