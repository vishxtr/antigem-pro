package ai.antigem.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One action shown in [CommandPaletteSheet]. */
data class CommandPaletteAction(
    val id: String,
    val label: String,
    val category: String,
    val hint: String = "",
    val icon: ImageVector,
    val keepOpen: Boolean = false,
    val onRun: () -> Unit
)

/**
 * Thumb-first mobile Global Command Palette:
 * - Does NOT auto-focus the search field (keyboard only opens when user taps search).
 * - Opens fully expanded (`skipPartiallyExpanded = true`) so swiping never gets stuck or blocks touches.
 * - `navigationBarsPadding()` + `imePadding()` keep every row tappable above gesture bar & keyboard.
 * - `>=52dp` touch targets, haptic confirmation, stable `key` + `contentType` for 120 Hz scrolling.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommandPaletteSheet(
    actions: List<CommandPaletteAction>,
    onDismiss: () -> Unit,
    placeholder: String = "Search Hub, agents, memory…"
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val focusManager = LocalFocusManager.current
    val haptics = LocalHapticFeedback.current
    var query by remember { mutableStateOf("") }

    val filtered = remember(actions, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) actions
        else actions.mapNotNull { action ->
            val score = commandMatchScore(q, action)
            if (score > 0) action to score else null
        }.sortedByDescending { it.second }.map { it.first }
    }

    ModalBottomSheet(
        onDismissRequest = {
            focusManager.clearFocus()
            onDismiss()
        },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                        }
                    }
                },
                shape = RoundedCornerShape(14.dp)
            )
            Spacer(Modifier.height(8.dp))
            if (filtered.isEmpty()) {
                Text(
                    text = "No matching commands for \"$query\"",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp, horizontal = 4.dp)
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(bottom = 12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                ) {
                    items(
                        items = filtered,
                        key = { it.id },
                        contentType = { it.category }
                    ) { action ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clickable {
                                    focusManager.clearFocus()
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (action.keepOpen) {
                                        action.onRun()
                                    } else {
                                        onDismiss()
                                        action.onRun()
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = action.icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = action.label,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (action.hint.isNotBlank()) {
                                    Text(
                                        text = action.hint,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = action.category,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun commandMatchScore(query: String, action: CommandPaletteAction): Int {
    val label = action.label.lowercase()
    val category = action.category.lowercase()
    val hint = action.hint.lowercase()
    return when {
        label.startsWith(query) -> 100
        label.contains(query) -> 70
        category.startsWith(query) -> 55
        category.contains(query) || hint.contains(query) -> 40
        isFuzzySubsequence(query, label) -> 20
        else -> 0
    }
}

private fun isFuzzySubsequence(needle: String, haystack: String): Boolean {
    var i = 0
    for (ch in haystack) {
        if (i < needle.length && ch == needle[i]) i++
    }
    return i == needle.length
}
