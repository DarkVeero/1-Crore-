package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import com.example.announcements.AnnouncementHistoryEntry
import com.example.announcements.AnnouncementItem
import com.example.announcements.MilestoneAnnouncementManager
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.httpsUrlForOpening
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.ScheduleAnnouncementDialog
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.ui.theme.AppThemeColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MessagesHistoryScreen(
    entries: List<AnnouncementHistoryEntry>,
    historyLoaded: Boolean = false,
    onBack: () -> Unit,
    onActionClick: (AnnouncementItem) -> Unit,
    isOwner: Boolean = false,
    onDeleteAnnouncement: (AnnouncementItem) -> Unit = {},
    onScheduleAnnouncement: (AnnouncementItem) -> Unit = {}
) {
    BackHandler(onBack = onBack)
    val palette = AppThemeColors.palette
    var pendingDeleteAnnouncement by remember { mutableStateOf<AnnouncementItem?>(null) }
    // Fix R2-A-P3-2 (Round 2): owner edit flow — the dialog opens
    // pre-filled and saves under the same id.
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
                        .testTag("messages_history_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = palette.onCanvas
                    )
                }
                Text(
                    text = "Messages History",
                    style = MaterialTheme.typography.headlineMedium,
                    color = palette.onCanvas,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("messages_history_title")
                )
            }

            HorizontalDivider(color = palette.hairline, thickness = 1.dp)

            // Fix 129 (Round 8 P3-4): same cold-start flash as the groups
            // hub — only show the empty state once the first load lands.
            if (historyLoaded && entries.isEmpty()) {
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
                            .testTag("messages_history_empty")
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "No messages yet",
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.onCard,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Community updates, milestone celebrations, and dismissed announcements will appear here.",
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
                        .testTag("messages_history_list"),
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(
                        // Round 18 Area C (P3-6): last-line
                        // dedup — duplicate ids crash a keyed
                        // LazyColumn. Merges/store dedup too.
                        items = entries.distinctBy {
                            it.announcement.id
                        },
                        key = { it.announcement.id }
                    ) { entry ->
                        AnnouncementHistoryCard(
                            entry = entry,
                            onActionClick = onActionClick,
                            isOwner = isOwner,
                            onDeleteClick = { pendingDeleteAnnouncement = entry.announcement },
                            onEditClick = { editingAnnouncement = entry.announcement }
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
                    text = "Delete announcement?",
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    // Round 15 Area C (P3-1): shared surrogate-safe
                    // preview — body.take(80) split an emoji pair
                    // at the boundary (broken glyph).
                    text = scheduledAnnouncementPreview(target),
                    color = palette.onCardSubtext
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteAnnouncement = null
                        onDeleteAnnouncement(target)
                    },
                    modifier = Modifier.testTag("messages_history_delete_confirm_button")
                ) {
                    Text(
                        text = "Delete",
                        color = palette.error,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteAnnouncement = null },
                    modifier = Modifier.testTag("messages_history_delete_cancel_button")
                ) {
                    Text(
                        text = "Cancel",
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
                onScheduleAnnouncement(item)
            },
            existingItem = target
        )
    }
}

@Composable
private fun AnnouncementHistoryCard(
    entry: AnnouncementHistoryEntry,
    onActionClick: (AnnouncementItem) -> Unit,
    isOwner: Boolean = false,
    onDeleteClick: () -> Unit = {},
    onEditClick: () -> Unit = {}
) {
    val palette = AppThemeColors.palette
    val item = entry.announcement
    val canDelete = isOwner && !MilestoneAnnouncementManager.isMilestoneAnnouncementId(item.id)
    // Fix R2-A-P3-2: same owner + non-milestone rule as delete.
    val canEdit = canDelete
    val formattedDate = remember(entry.recordedAtMillis) {
        formatHistoryTimestamp(entry.recordedAtMillis)
    }
    val linkifiedBody = remember(item.body, palette.accent) {
        buildLinkifiedAnnouncementBody(item.body, linkColor = palette.accent)
    }
    // Fix (Round 11 C-NEW-4): history cards showed no banner image, so
    // pictures were not end-to-end (popup + tray notification both show
    // it). Same Coil request as AnnouncementDialog, hidden on error.
    // Fix 291: whole picture in its own aspect ratio (1:1, 9:16, 16:9,
    // anything) — no crop; height follows the image, capped at 420 dp.
    val context = LocalContext.current
    // Round 17 Area C (P3): strict-https banner, same rule as
    // the popup (Round 16 policy) — a stored http/userinfo
    // banner from an older build never loads here either.
    val bannerUrl = item.imageUrl?.trim()
        ?.takeIf { isValidHttpUrlWithHost(it) }
    var imageLoadFailed by remember(bannerUrl) { mutableStateOf(false) }
    val showBanner = bannerUrl != null && !imageLoadFailed

    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            .testTag("messages_history_card_${item.id}")
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (showBanner) {
                val imageRequest = remember(bannerUrl, context) {
                    ImageRequest.Builder(context)
                        .data(httpsUrlForOpening(bannerUrl) ?: bannerUrl)
                        .crossfade(true)
                        .build()
                }
                val bannerPainter = rememberAsyncImagePainter(
                    model = imageRequest,
                    imageLoader = remember(context) {
                        com.example.ui.components
                            .safeAnnouncementImageLoader(context)
                    },
                    onError = { imageLoadFailed = true }
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                        .background(palette.subtleSurface)
                        .testTag("messages_history_image_${item.id}")
                ) {
                    Image(
                        painter = bannerPainter,
                        contentDescription = item.title.ifBlank { "Announcement banner" },
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 168.dp, max = 420.dp)
                    )
                }
                HorizontalDivider(color = palette.hairline, thickness = 1.dp)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (item.isUrgent || formattedDate.isNotBlank() || canDelete) {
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
                                    .testTag("messages_history_urgent_badge_${item.id}")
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
                        if (formattedDate.isNotBlank()) {
                            Text(
                                text = formattedDate,
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.onCardSubtext,
                                modifier = Modifier.testTag("messages_history_date_${item.id}")
                            )
                        }
                        if (canDelete) {
                            Spacer(modifier = Modifier.weight(1f))
                            if (canEdit) {
                                IconButton(
                                    onClick = onEditClick,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("messages_history_edit_${item.id}")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Edit,
                                        contentDescription = "Edit announcement",
                                        tint = palette.onCardSubtext
                                    )
                                }
                            }
                            IconButton(
                                onClick = onDeleteClick,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("messages_history_delete_${item.id}")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Delete,
                                    contentDescription = "Delete announcement",
                                    tint = palette.onCardSubtext
                                )
                            }
                        }
                    }
                }

                if (item.title.isNotBlank()) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("messages_history_item_title_${item.id}")
                    )
                }

                if (item.body.isNotBlank()) {
                    Text(
                        text = linkifiedBody,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCard,
                        modifier = Modifier.testTag("messages_history_item_body_${item.id}")
                    )
                }

                // Fix 119 (Round 7 A-P2-2): a paused announcement's Join
                // button must not show — tapping it would resurrect it.
                if (item.hasActionButton && !item.buttonText.isNullOrBlank() && item.active) {
                    Spacer(modifier = Modifier.height(4.dp))
                    BlackPillButton(
                        text = item.buttonText,
                        onClick = { onActionClick(item) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("messages_history_action_${item.id}")
                    )
                }
            }
        }
    }
}

// Fix 316 (smoothness): the timestamp formatter was allocated on every
// call — formatHistoryTimestamp runs per announcement-history row on every
// recomposition while scrolling. One shared instance, same pattern as
// Fix 122 (MonochromeComponents) — callers are all on the main thread.
private val HISTORY_TIMESTAMP_FORMAT: SimpleDateFormat =
    SimpleDateFormat("dd MMM yyyy, h:mm a", Locale.US)

internal fun formatHistoryTimestamp(timestampMillis: Long): String {
    if (timestampMillis <= 0L) return ""
    return HISTORY_TIMESTAMP_FORMAT.format(Date(timestampMillis))
}
