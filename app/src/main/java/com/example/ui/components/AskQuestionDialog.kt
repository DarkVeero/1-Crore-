package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.theme.AppThemeColors
import kotlinx.coroutines.launch

// Fix 247 (Ask Any Question, 2 Dec 2026): the question popup.
// Medium on purpose — bigger than the announcement popup so answers stay
// readable, but never full screen. Top line states the honesty rule:
// answers are FOUND by AI in the books, never written by AI.
// Answers show minimum 3 per page when they exist (best match first —
// a Fatwa entry ranks next to a direct answer when its keywords overlap
// the question), with a Next button for more related answers. When the
// question and its answer are both fully clear, the best match stands
// alone at the top and the rest are related extras. No match at all
// shows "Not available yet" in English.

private const val QA_PAGE_SIZE = 3

@Composable
fun AskQuestionDialog(
    qaRepository: QaRepository,
    isOnline: Boolean,
    onDismiss: () -> Unit
) {
    val palette = AppThemeColors.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var queryText by remember { mutableStateOf("") }
    var isSearching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<QaEntry>>(emptyList()) }
    var page by remember { mutableIntStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val totalPages = if (results.isEmpty()) 0 else (results.size + QA_PAGE_SIZE - 1) / QA_PAGE_SIZE
    val pageEntries = results.drop(page * QA_PAGE_SIZE).take(QA_PAGE_SIZE)

    fun formatAnswerText(entry: QaEntry): String {
        return "Q: ${entry.question}\n\n${entry.answer}\n\nSource: ${entry.bookName} — ${entry.reference}"
    }

    fun copyAnswer(entry: QaEntry) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("Answer", formatAnswerText(entry)))
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }

    fun shareAnswer(entry: QaEntry) {
        val message = formatAnswerText(entry)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
        }
        val whatsappInstalled = runCatching {
            context.packageManager.getPackageInfo("com.whatsapp", 0)
            true
        }.getOrDefault(false)
        if (whatsappInstalled) {
            val waIntent = Intent(sendIntent).apply { `package` = "com.whatsapp" }
            val launched = runCatching {
                context.startActivity(waIntent)
                true
            }.getOrDefault(false)
            if (launched) return
        }
        runCatching {
            context.startActivity(Intent.createChooser(sendIntent, "Share answer"))
        }
    }

    fun runSearch() {
        val question = queryText.trim()
        if (question.isEmpty() || isSearching) return
        if (!isOnline) {
            errorMessage = "Internet needed to search answers."
            return
        }
        errorMessage = null
        isSearching = true
        scope.launch {
            try {
                val outcome = qaRepository.search(question)
                results = outcome.entries
                page = 0
                searched = true
                if (outcome.entries.isEmpty()) {
                    qaRepository.logUnanswered(question)
                }
            } catch (e: Exception) {
                errorMessage = "Could not search right now. Please try again."
            } finally {
                isSearching = false
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = true)
    ) {
        Surface(
            color = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .widthIn(max = 480.dp)
                .heightIn(max = 680.dp)
                .fillMaxWidth()
                .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                .testTag("ask_dialog")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Ask any question",
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("ask_dialog_title")
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("ask_dialog_close")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Close",
                            tint = palette.onCard
                        )
                    }
                }

                Text(
                    text = "Found by AI, not generated by AI.",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCardSubtext,
                    modifier = Modifier.testTag("ask_dialog_ai_note")
                )

                OutlinedTextField(
                    value = queryText,
                    onValueChange = { queryText = it },
                    placeholder = { Text(text = "Ask any question…") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { runSearch() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ask_dialog_search_field")
                )

                BlackPillButton(
                    text = if (isSearching) "Searching…" else "Search",
                    onClick = { runSearch() },
                    enabled = !isSearching && queryText.trim().isNotEmpty(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 20.dp,
                        vertical = 10.dp
                    ),
                    modifier = Modifier.testTag("ask_dialog_search_button")
                )

                if (isSearching) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(
                            color = palette.onCard,
                            modifier = Modifier.testTag("ask_dialog_loading")
                        )
                    }
                }

                errorMessage?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCard,
                        modifier = Modifier.testTag("ask_dialog_error")
                    )
                }

                if (searched && !isSearching && errorMessage == null) {
                    if (results.isEmpty()) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Not available yet",
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.onCard,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.testTag("ask_dialog_not_available")
                            )
                            Text(
                                text = "We will add this answer soon, In Sha Allah.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.onCardSubtext
                            )
                        }
                    } else {
                        pageEntries.forEachIndexed { index, entry ->
                            QaAnswerCard(
                                entry = entry,
                                isMainAnswer = page == 0 && index == 0,
                                onCopy = { copyAnswer(entry) },
                                onShare = { shareAnswer(entry) }
                            )
                        }
                        if (totalPages > 1) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (page > 0) {
                                    TextButton(
                                        onClick = { page-- },
                                        modifier = Modifier.testTag("ask_dialog_back_button")
                                    ) {
                                        Text(text = "Back", color = palette.onCard)
                                    }
                                } else {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                                Text(
                                    text = "Showing ${page * QA_PAGE_SIZE + 1}–${page * QA_PAGE_SIZE + pageEntries.size} of ${results.size}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.onCardSubtext
                                )
                                if (page < totalPages - 1) {
                                    TextButton(
                                        onClick = { page++ },
                                        modifier = Modifier.testTag("ask_dialog_next_button")
                                    ) {
                                        Text(text = "Next", color = palette.onCard)
                                    }
                                } else {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QaAnswerCard(
    entry: QaEntry,
    isMainAnswer: Boolean,
    onCopy: () -> Unit,
    onShare: () -> Unit
) {
    val palette = AppThemeColors.palette
    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(12.dp))
            .testTag(if (isMainAnswer) "ask_answer_main" else "ask_answer_related")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isMainAnswer) {
                Text(
                    text = "BEST ANSWER",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCardSubtext,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = entry.answer,
                style = MaterialTheme.typography.bodyLarge,
                color = palette.onCard
            )
            Text(
                text = "Source: ${entry.bookName} — ${entry.reference}",
                style = MaterialTheme.typography.labelMedium,
                color = palette.onCardSubtext
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onCopy) {
                    Text(text = "Copy", color = palette.onCard)
                }
                TextButton(onClick = onShare) {
                    Text(text = "Share on WhatsApp", color = palette.onCard)
                }
            }
        }
    }
}
