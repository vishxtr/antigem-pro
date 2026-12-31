package ai.antigem.data.pro

/**
 * `NousResearch/hermes-agent`-inspired self-generated local skill builder.
 *
 * Converts verified multi-step task completions into compact local-only skill cards
 * (zero untrusted public registries — immune to ClawHub-style supply chain attacks).
 * Every drafted skill is screened through [TaintFirewall.inspectUntrustedText] before saving.
 */
object SelfSkillGenerator {

    data class DraftResult(
        val accepted: Boolean,
        val reason: String,
        val skillCard: AppSkillCardStore.SkillCard? = null
    )

    fun draftAndSave(
        id: String,
        packageName: String,
        title: String,
        stepsSummary: String,
        deepLinks: List<String> = emptyList(),
        saveImmediately: Boolean = true
    ): DraftResult {
        val cleanSteps = stepsSummary.trim()
        if (cleanSteps.length < 8) {
            return DraftResult(false, "steps summary too short")
        }
        val scan = TaintFirewall.inspectUntrustedText(
            "$title $cleanSteps ${deepLinks.joinToString(" ")}",
            TaintFirewall.TrustLevel.UNTRUSTED_FILE
        )
        if (scan.suspicious) {
            return DraftResult(false, "blocked by TaintFirewall: ${scan.reasons.joinToString(",")}")
        }
        val safeLinks = deepLinks.filter { link ->
            val low = link.trim().lowercase()
            low.startsWith("https://") || low.startsWith("http://") ||
                low.startsWith("tel:") || low.startsWith("whatsapp://")
        }
        val card = if (saveImmediately) {
            AppSkillCardStore.save(
                id = id,
                packageName = packageName,
                title = title,
                tips = cleanSteps.take(500),
                deepLinks = safeLinks
            )
        } else {
            AppSkillCardStore.SkillCard(
                id = id.trim().lowercase(),
                packageName = packageName.trim(),
                title = title.trim(),
                deepLinks = safeLinks,
                tips = cleanSteps.take(500),
                updatedAtMs = System.currentTimeMillis()
            )
        }
        return DraftResult(true, "verified & saved locally", card)
    }
}
