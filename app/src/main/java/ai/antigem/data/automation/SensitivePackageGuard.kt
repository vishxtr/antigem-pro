package ai.antigem.data.automation

/**
 * Deterministic, hard-coded safety floor blocking automation / screen capture / LLM forwarding
 * on banking, UPI, wallet, authenticator, password-manager, and OTP/PIN screens.
 * Enforced in Kotlin code (never delegated to LLM prompts).
 */
object SensitivePackageGuard {

    private val BLOCKED_PREFIXES = listOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.phonepe.app",
        "net.one97.paytm",
        "in.org.npci.upiapp",                     // BHIM
        "com.mobikwik_new",
        "com.freecharge.android",
        "com.amazon.mshop.android.shopping",
        "com.sbi.",
        "com.snapwork.hdfc",
        "com.csam.icici",
        "com.axis.mobile",
        "com.msf.kbank",
        "com.icicibank.",
        "com.hdfcbank.",
        "com.kotak.",
        "com.paytm.",
        "com.paypal.",
        "com.revolut.",
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.microsoft.azureauthenticator",
        "com.x8bit.bitwarden",
        "com.onepassword.",
        "com.lastpass.",
        "com.dashlane",
        "keepass2android.",
        "org.keepassdx",
        "com.android.vending",
        "com.google.android.gms.auth"
    )

    private val BLOCKED_KEYWORDS = listOf(
        "bank", "upi", "wallet", "pay", "authenticator", "password", "keyguard", "lockscreen", "vault"
    )

    private val OTP_CONTENT_HINTS = listOf(
        "one time password", "one-time password", "verification code", "otp is", "your otp",
        "do not share this code", "cvv", "mpin", "upi pin", "atm pin"
    )

    /** Returns true if automation/screen capture/LLM forwarding must hard-block [packageName]. */
    fun isBlockedPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        if (BLOCKED_PREFIXES.any { pkg == it || pkg.startsWith(it) }) return true
        // Avoid false positives on AntiGem / Termux / common dev packages
        if (pkg.startsWith("ai.antigem") || pkg.startsWith("ai.antipro") || pkg.startsWith("rs.antigem")) return false
        if (pkg.startsWith("com.termux")) return false
        return BLOCKED_KEYWORDS.any { pkg.contains(it) }
    }

    /** Returns true if a notification or screen text looks like an OTP / PIN / CVV secret. */
    fun containsOtpOrPin(text: String?): Boolean {
        val low = text?.trim()?.lowercase().orEmpty()
        if (low.isEmpty()) return false
        return OTP_CONTENT_HINTS.any { low.contains(it) }
    }

    /** Deterministic gate combining package check + sensitive content check. */
    fun shouldBlockScreenOrNotification(packageName: String?, text: String?): Boolean =
        isBlockedPackage(packageName) || containsOtpOrPin(text)
}
