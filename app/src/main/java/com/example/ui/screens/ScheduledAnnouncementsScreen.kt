package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementItem
import com.example.qa.truncateSurrogateSafe
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.ScheduleAnnouncementDialog
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.ui.theme.AppThemeColors

// Fix R5-A-P2-1 (Round 5): the owner "Scheduled" list. A scheduled-future
// announcement could not be edited or cancelled before it fired — no
// surface listed it, while the helper that could power one
// (parseFutureScheduledAnnouncementEntries) had zero callers. This screen lists the future items from the same
// cloud fetch as the active list, and reuses the existing edit dialog
// (existingItem) and deleteAnnouncement + cancelScheduledAnnouncement
// paths, so an edit or a cancel takes effect before the alarm fires.

// Round 14 Area C (P3-2): the delete-confirm preview routes
// through this helper — a plain body.take(80) split a
// surrogate pair at the boundary (broken glyph in the dialog).
internal fun scheduledAnnouncementPreview(item: AnnouncementItem): String =
    item.title.ifBlank { item.body.truncateSurrogateSafe(80) }
        .ifBlank { "This announcement" }

@Composable
fun ScheduledAnnouncementsScreen(
    items: List<AnnouncementItem>,
    onBack: () -> Unit,
    onDeleteAnnouncement: (AnnouncementItem) -> Unit = {},
    onScheduleAnnouncement: (AnnouncementItem) -> Unit = {}
) {
    BackHandler(onBack = onBack)
    val palette = AppThemeColors.palette
    var pendingDeleteAnnouncement by remember { mutableStateOf<AnnouncementItem?>(null) }
    var editingAnnouncement by remember { mutableStateOf<AnnouncementItem?>(null) }

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("scheduled_announcements_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = palette.onCanvas
                    )
                }
                Text(
                    text = "Scheduled announcements",
                    style = MaterialTheme.typography.headlineMedium,
                    color = palette.onCanvas,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("scheduled_announcements_title")
                )
            }

            HorizontalDivider(color = palette.hairline, thickness = 1.dp)

            if (items.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        color = palette.cardSurface,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                            .testTag("scheduled_announcements_empty")
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "No scheduled announcements",
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.onCard,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Announcements scheduled for the future will appear here, where you can edit or cancel them before they go out.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.onCardSubtext
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("scheduled_announcements_list"),
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(
                        // Round 18 Area C (P3-6): last-line
                        // dedup — duplicate ids crash a keyed
                        // LazyColumn. The merge dedups too.
                        items = items.distinctBy { it.id },
                        key = { it.id }
                    ) { item ->
                        ScheduledAnnouncementCard(
                            item = item,
                            onDeleteClick = { pendingDeleteAnnouncement = item },
                            onEditClick = { editingAnnouncement = item }
                        )
                    }
                }
            }
        }
    }

    pendingDeleteAnnouncement?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteAnnouncement = null },
            containerColor = palette.cardSurface,
            titleContentColor = palette.onCard,
            textContentColor = palette.onCardSubtext,
            title = {
                Text(
                    text = "Cancel this announcement?",
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    text = scheduledAnnouncementPreview(target),
                    color = palette.onCardSubtext
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteAnnouncement = null
                        // Round 10 Area C (P2-2): no concurrent
                        // refresh here — it raced the delete and
                        // its pre-delete snapshot re-armed the
                        // deleted announcement. The ViewModel
                        // updates the list when the delete lands.
                        onDeleteAnnouncement(target)
                    },
                    modifier = Modifier.testTag("scheduled_announcements_cancel_confirm_button")
                ) {
                    Text(
                        text = "Cancel",
                        color = palette.error,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteAnnouncement = null },
                    modifier = Modifier.testTag("scheduled_announcements_cancel_dismiss_button")
                ) {
                    Text(
                        text = "Keep",
                        color = palette.onCardSubtext
                    )
                }
            }
        )
    }

    editingAnnouncement?.let { target ->
        ScheduleAnnouncementDialog(
            onDismiss = { editingAnnouncement = null },
            onSchedule = { item ->
                editingAnnouncement = null
                // Round 10 Area C (P2-2): same race as delete —
                // the ViewModel refreshes the Scheduled list
                // after the edit lands, never concurrently.
                onScheduleAnnouncement(item)
            },
            existingItem = target
        )
    }
}

// Round 30 Area C (P3): audience label wording —
// "Incomplete today" read as the announcement being
// incomplete; the audience is users whose daily target
// is incomplete. "Inactive 1 days" gets its singular.
internal fun scheduledAudienceLabel(
    audience: AnnouncementAudience,
    inactiveDaysThreshold: Int
): String = when (audience) {
    AnnouncementAudience.ALL -> "Everyone"
    AnnouncementAudience.INCOMPLETE_DAILY_TARGET ->
        "Daily target incomplete"
    AnnouncementAudience.INACTIVE_DAYS -> {
        // Round 31 Area C (P4): display the clamped
        // threshold eligibility actually uses — a stored
        // 0/negative rendered "Inactive 0 days" while
        // the gate judged 1.
        val days = inactiveDaysThreshold.coerceIn(
            1, AnnouncementItem.MAX_INACTIVE_DAYS_THRESHOLD
        )
        if (days == 1) "Inactive 1 day" else "Inactive $days days"
    }
    AnnouncementAudience.UNKNOWN ->
        "Unknown audience (not shown)"
}

@Composable
private fun ScheduledAnnouncementCard(
    item: AnnouncementItem,
    onDeleteClick: () -> Unit = {},
    onEditClick: () -> Unit = {}
) {
    val palette = AppThemeColors.palette
    val formattedStart = remember(item.effectiveStartAtMillis) {
        formatHistoryTimestamp(item.effectiveStartAtMillis)
    }
    val audienceLabel = scheduledAudienceLabel(
        item.targetAudience, item.inactiveDaysThreshold
    )
    val linkifiedBody = remember(item.body, palette.accent) {
        buildLinkifiedAnnouncementBody(item.body, linkColor = palette.accent)
    }

    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            .testTag("scheduled_announcements_card_${item.id}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (item.isUrgent) {
                    Surface(
                        color = palette.accent,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .semantics(mergeDescendants = true) {}
                            .testTag("scheduled_announcements_urgent_badge_${item.id}")
                    ) {
                        Text(
                            text = "URGENT",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.onAccent,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                // Fix 298: show the 1X badge so the owner can see a
                // show-once announcement in the list.
                if (item.showOnce) {
                    Surface(
                        color = palette.accent,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .semantics(mergeDescendants = true) {}
                            .testTag("scheduled_announcements_show_once_badge_${item.id}")
                    ) {
                        Text(
                            text = "1X",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.onAccent,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (formattedStart.isNotBlank()) {
                    Text(
                        text = "Scheduled: $formattedStart",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext,
                        modifier = Modifier.testTag("scheduled_announcements_date_${item.id}")
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                IconButton(
                    onClick = onEditClick,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("scheduled_announcements_edit_${item.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = "Edit announcement",
                        tint = palette.onCardSubtext
                    )
                }
                IconButton(
                    onClick = onDeleteClick,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("scheduled_announcements_cancel_${item.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "Cancel announcement",
                        tint = palette.onCardSubtext
                    )
                }
            }

            Text(
                text = audienceLabel,
                style = MaterialTheme.typography.labelMedium,
                color = palette.accent,
                modifier = Modifier.testTag("scheduled_announcements_audience_${item.id}")
            )

            // Fix R5-S-P3-3 (Round 5): a paused announcement stays in this
            // list so the owner can unpause it — say so plainly.
            if (!item.active) {
                Text(
                    text = "Paused — will not show or push until re-enabled",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCardSubtext,
                    modifier = Modifier.testTag("scheduled_announcements_paused_${item.id}")
                )
            }

            // Fix (Round 11 C-NEW-3): an offline-created item merged in
            // from the local store is visible but not on the cloud yet —
            // say so plainly, next to the Paused line.
            if (!item.cloudPublished || item.needsRepush) {
                Text(
                    text = "Saved on this phone — not sent yet",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCardSubtext,
                    modifier = Modifier.testTag("scheduled_announcements_unsent_${item.id}")
                )
            }

            if (item.title.isNotBlank()) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("scheduled_announcements_item_title_${item.id}")
                )
            }

            if (item.body.isNotBlank()) {
                Text(
                    text = linkifiedBody,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCard,
                    modifier = Modifier.testTag("scheduled_announcements_item_body_${item.id}")
                )
            }
        }
    }
}
