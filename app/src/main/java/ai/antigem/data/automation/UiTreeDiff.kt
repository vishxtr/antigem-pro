package ai.antigem.data.automation

/**
 * Pure-Kotlin line-based diff engine for compact Android UI trees.
 * Lets agents inspect only what appeared/disappeared after an action instead of
 * re-reading the entire accessibility tree on every step.
 */
object UiTreeDiff {

    private val elementIdPrefix = Regex("""^\[e\d+\]\s*""")

    /** Normalizes a tree line by stripping volatile `[e#]` indices so moved/renumbered views match cleanly. */
    internal fun normalizeLine(line: String): String =
        line.trim().replace(elementIdPrefix, "")

    /**
     * Computes a compact diff from [previous] to [current].
     * Returns null when [previous] is null or blank (caller should send full [current]).
     */
    fun diff(previous: String?, current: String, maxLines: Int = 80): String? {
        if (previous.isNullOrBlank()) return null
        ai.antigem.data.pro.AntiproRustCore.diffUiTreesOrNull(previous, current, maxLines)?.let { return it }
        return diffKotlin(previous, current, maxLines)
    }

    internal fun diffKotlin(previous: String, current: String, maxLines: Int = 80): String {

        val prevLines = previous.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val currLines = current.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

        val prevNormCounts = LinkedHashMap<String, Int>()
        prevLines.forEach { line ->
            val key = normalizeLine(line)
            prevNormCounts[key] = (prevNormCounts[key] ?: 0) + 1
        }

        val added = ArrayList<String>()
        val matchedPrevKeys = HashMap<String, Int>()
        currLines.forEach { line ->
            val key = normalizeLine(line)
            val prevCount = prevNormCounts[key] ?: 0
            val alreadyMatched = matchedPrevKeys[key] ?: 0
            if (alreadyMatched < prevCount) {
                matchedPrevKeys[key] = alreadyMatched + 1
            } else {
                added.add(line)
            }
        }

        val removed = ArrayList<String>()
        val consumedKeys = HashMap<String, Int>()
        prevLines.forEach { line ->
            val key = normalizeLine(line)
            val allowedMatch = matchedPrevKeys[key] ?: 0
            val used = consumedKeys[key] ?: 0
            if (used < allowedMatch) {
                consumedKeys[key] = used + 1
            } else {
                removed.add(line)
            }
        }

        if (added.isEmpty() && removed.isEmpty()) {
            return "(no UI changes)"
        }

        val out = StringBuilder()
        out.append("UI diff (+").append(added.size).append(" / -").append(removed.size).append("):\n")
        var emitted = 0
        for (line in removed) {
            if (emitted >= maxLines) break
            out.append("- ").append(line).append('\n')
            emitted++
        }
        for (line in added) {
            if (emitted >= maxLines) break
            out.append("+ ").append(line).append('\n')
            emitted++
        }
        val total = added.size + removed.size
        if (total > maxLines) {
            out.append("…(").append(total - maxLines).append(" more changes truncated)\n")
        }
        return out.toString().trimEnd()
    }
}
