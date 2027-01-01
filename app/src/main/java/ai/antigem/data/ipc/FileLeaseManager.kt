package ai.antigem.data.ipc

/**
 * Advisory TTL-based file/branch lease manager preventing parallel Team agents
 * from editing the same file simultaneously. Dead/crashed agents auto-release
 * leases when TTL expires so files never deadlock.
 */
object FileLeaseManager {

    const val DEFAULT_TTL_MS = 5 * 60 * 1000L

    data class Lease(
        val path: String,
        val owner: String,
        val acquiredAt: Long,
        val expiresAt: Long
    ) {
        fun remainingSeconds(nowMs: Long = System.currentTimeMillis()): Long =
            ((expiresAt - nowMs) / 1000L).coerceAtLeast(0L)
    }

    sealed class AcquireResult {
        data class Granted(val lease: Lease) : AcquireResult()
        data class Conflict(val holder: Lease) : AcquireResult()
    }

    private val lock = Any()
    private val leases = LinkedHashMap<String, Lease>()

    private fun normalize(path: String): String =
        path.trim().replace('\\', '/').trimEnd('/').ifBlank { path.trim() }

    fun acquire(
        path: String,
        owner: String,
        ttlMs: Long = DEFAULT_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): AcquireResult {
        val key = normalize(path)
        require(key.isNotBlank()) { "path is required" }
        val cleanOwner = owner.trim().ifBlank { "agent" }
        val clampedTtl = ttlMs.coerceIn(5_000L, 60 * 60 * 1000L)
        val result: AcquireResult
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            val existing = leases[key]
            if (existing != null && existing.owner != cleanOwner) {
                return AcquireResult.Conflict(existing)
            }
            val lease = Lease(
                path = key,
                owner = cleanOwner,
                acquiredAt = existing?.acquiredAt ?: nowMs,
                expiresAt = nowMs + clampedTtl
            )
            leases[key] = lease
            result = AcquireResult.Granted(lease)
        }
        ProEventBus.publish("lock.acquire", "$key by $cleanOwner (${clampedTtl / 1000L}s)", cleanOwner)
        return result
    }

    /** Extends an active lease held by [owner] so long-running agents do not lose locks mid-edit. */
    fun renew(
        path: String,
        owner: String,
        ttlMs: Long = DEFAULT_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        val key = normalize(path)
        val existing = leases[key] ?: return false
        if (existing.owner != owner.trim()) return false
        val clampedTtl = ttlMs.coerceIn(5_000L, 60 * 60 * 1000L)
        leases[key] = existing.copy(expiresAt = nowMs + clampedTtl)
        true
    }

    fun release(path: String, owner: String): Boolean {
        val key = normalize(path)
        val cleanOwner = owner.trim()
        val removed = synchronized(lock) {
            val existing = leases[key] ?: return false
            if (cleanOwner.isNotEmpty() && existing.owner != cleanOwner) return false
            leases.remove(key) != null
        }
        if (removed) ProEventBus.publish("lock.release", "$key by $cleanOwner", cleanOwner.ifBlank { "app" })
        return removed
    }

    /** Releases all leases held by [owner] (used automatically on handoff or task completion). */
    fun releaseOwner(owner: String): Int {
        val cleanOwner = owner.trim()
        if (cleanOwner.isEmpty()) return 0
        val count = synchronized(lock) {
            val toRemove = leases.entries.filter { it.value.owner == cleanOwner }.map { it.key }
            toRemove.forEach { leases.remove(it) }
            toRemove.size
        }
        if (count > 0) ProEventBus.publish("lock.release_owner", "$count lease(s) freed for $cleanOwner", cleanOwner)
        return count
    }

    fun releaseAll(): Int {
        val count = synchronized(lock) {
            val n = leases.size
            leases.clear()
            n
        }
        if (count > 0) ProEventBus.publish("lock.release_all", "$count lease(s) cleared", "user")
        return count
    }

    fun list(nowMs: Long = System.currentTimeMillis()): List<Lease> = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        leases.values.sortedBy { it.expiresAt }
    }

    fun isLockedByOther(path: String, owner: String, nowMs: Long = System.currentTimeMillis()): Lease? = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        val existing = leases[normalize(path)] ?: return null
        if (existing.owner == owner.trim()) null else existing
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val expired = leases.entries.filter { nowMs >= it.value.expiresAt }.map { it.key }
        expired.forEach { leases.remove(it) }
    }

    fun clearForTests() = synchronized(lock) {
        leases.clear()
    }
}
