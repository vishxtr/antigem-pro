package ai.antigem.ui.guard

import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.guard.PendingApprovalQueue

/**
 * Lightweight translucent Activity for **High Risk** `antipro-guard` approvals.
 * Required because Android forbids launching `BiometricPrompt` directly from a `BroadcastReceiver`.
 * Displays the red-accented blast-radius `impactPreview` directly above the system prompt.
 */
class BiometricApprovalActivity : ComponentActivity() {

    private var requestId: String = ""
    private var resolved = false
    private var cancelSignal: CancellationSignal? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getStringExtra(EXTRA_REQUEST_ID)?.trim().orEmpty()
        val summary = intent.getStringExtra(EXTRA_SUMMARY).orEmpty().ifBlank { "High-risk action requires approval" }
        val preview = intent.getStringArrayListExtra(EXTRA_PREVIEW).orEmpty()

        setContent {
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xAA0D0F12))
                        .padding(20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.5.dp, Color(0xFFEF4444)),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF15181E))
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                "HIGH-RISK ACTION",
                                color = Color(0xFFEF4444),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                summary,
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (preview.isNotEmpty()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color(0xFF1E222B), RoundedCornerShape(8.dp))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    preview.forEach { line ->
                                        Text(
                                            line,
                                            color = Color(0xFFE5E7EB),
                                            fontSize = 12.sp,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { finishWith(false) },
                                    modifier = Modifier.weight(1f)
                                ) { Text("Deny", color = Color.White) }
                                Button(
                                    onClick = { promptBiometric(summary) },
                                    modifier = Modifier.weight(1f),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                                ) { Text("Verify & Allow", color = Color.White) }
                            }
                        }
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            promptBiometric(summary)
        }
    }

    private fun promptBiometric(summary: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            finishWith(false)
            return
        }
        val signal = CancellationSignal().also { cancelSignal = it }
        val builder = BiometricPrompt.Builder(this)
            .setTitle("AntiGem Guard Approval")
            .setSubtitle(summary.take(90))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            builder.setNegativeButton("Deny", mainExecutor) { _, _ -> finishWith(false) }
        }
        runCatching {
            builder.build().authenticate(
                signal,
                mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        finishWith(true)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        finishWith(false)
                    }

                    override fun onAuthenticationFailed() {
                        // Keep dialog open so user can retry biometric touch.
                    }
                }
            )
        }.onFailure { finishWith(false) }
    }

    private fun finishWith(granted: Boolean) {
        if (resolved) return
        resolved = true
        if (requestId.isNotEmpty()) {
            PendingApprovalQueue.resolve(requestId, granted)
        }
        finish()
    }

    override fun onDestroy() {
        cancelSignal?.cancel()
        if (!resolved && requestId.isNotEmpty()) {
            PendingApprovalQueue.resolve(requestId, false)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_REQUEST_ID = "guard_request_id"
        const val EXTRA_SUMMARY = "guard_summary"
        const val EXTRA_PREVIEW = "guard_preview"
    }
}
