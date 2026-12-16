package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.MAX_ANNOUNCEMENT_BODY_LENGTH
import com.example.announcements.MAX_ANNOUNCEMENT_BUTTON_LENGTH
import com.example.announcements.MAX_ANNOUNCEMENT_TITLE_LENGTH
import com.example.announcements.MAX_ANNOUNCEMENT_URL_LENGTH
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.normalizeUrduDigits
import com.example.qa.truncateSurrogateSafe
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.appOutlinedTextFieldColors
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleAnnouncementDialog(
    onDismiss: () -> Unit,
    onSchedule: (AnnouncementItem) -> Unit,
    nowProvider: () -> Long = { System.currentTimeMillis() },
    // Fix R2-A-P3-2 (Round 2): editing opens the dialog pre-filled for an
    // existing announcement and keeps its id on save, so every user's
    // per-announcement state (shown/dismissed/acted) survives the edit
    // instead of resetting as it did with delete + recreate.
    existingItem: AnnouncementItem? = null
) {
    val palette = AppThemeColors.palette
    // Round 1 A-P3: the daily cap is configurable (3..5, R4-D9) — the hint
    // used to hardcode "3/day" even when the owner had set 4 or 5.
    val dailyCap = AnnouncementFrequencyStore.configuredMaxShowsPerDay
    val zoneId = remember { ZoneId.systemDefault() }
    val initialNow = remember(existingItem) {
        existingItem?.let {
            Instant.ofEpochMilli(it.effectiveStartAtMillis).atZone(zoneId).toLocalDateTime()
        } ?: Instant.ofEpochMilli(nowProvider()).atZone(zoneId).toLocalDateTime().plusMinutes(2)
    }

    var title by remember(existingItem) { mutableStateOf(existingItem?.title ?: "") }
    var body by remember(existingItem) { mutableStateOf(existingItem?.body ?: "") }
    var isLinkType by remember(existingItem) { mutableStateOf(existingItem?.buttonAction == AnnouncementAction.LINK) }
    var linkUrl by remember(existingItem) { mutableStateOf(existingItem?.buttonUrl ?: "") }
    var buttonText by remember(existingItem) { mutableStateOf(existingItem?.buttonText ?: "Join") }
    var imageUrl by remember(existingItem) { mutableStateOf(existingItem?.imageUrl ?: "") }

    var selectedAudience by remember(existingItem) { mutableStateOf(existingItem?.targetAudience ?: AnnouncementAudience.ALL) }
    var inactiveDaysInput by remember(existingItem) {
        mutableStateOf(existingItem?.inactiveDaysThreshold?.toString() ?: AnnouncementItem.DEFAULT_INACTIVE_DAYS_THRESHOLD.toString())
    }

    var isScheduledForLater by remember(existingItem) { mutableStateOf(existingItem == null) }
    var selectedDate by remember(existingItem) { mutableStateOf(initialNow.toLocalDate()) }
    var selectedHour by remember(existingItem) { mutableIntStateOf(initialNow.hour) }
    var selectedMinute by remember(existingItem) { mutableIntStateOf(initialNow.minute) }
    var durationDaysInput by remember(existingItem) {
        mutableStateOf(existingItem?.let {
            val span = it.endAtMillis - it.effectiveStartAtMillis
            if (it.endAtMillis == Long.MAX_VALUE || span <= 0L) "" else (span / AnnouncementItem.ONE_DAY_MILLIS).toString()
        } ?: "")
    }

    var isUrgent by remember(existingItem) { mutableStateOf(existingItem?.isUrgent ?: false) }

    // Fix 297 (owner order 4 Dec 2026): "sirf ek martaba" — show only
    // on the start day, only once. Create-only, like Urgent; edits
    // keep the existing value (Fix 135 message-only edit).
    var showOnce by remember(existingItem) { mutableStateOf(existingItem?.showOnce ?: false) }

    // Fix R5-S-P3-3 (Round 5): pause a live announcement without
    // deleting it. Only shown on edit — a new announcement is always
    // active by default.
    var isActive by remember(existingItem) { mutableStateOf(existingItem?.active ?: true) }

    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val dateFormatter = remember { DateTimeFormatter.ofPattern("EEE, dd MMM yyyy", Locale.US) }
    val scheduledDateTime = remember(selectedDate, selectedHour, selectedMinute) {
        LocalDateTime.of(selectedDate, LocalTime.of(selectedHour, selectedMinute))
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .padding(horizontal = 20.dp, vertical = 24.dp)
                .widthIn(max = 460.dp)
                .heightIn(max = 680.dp)
                .fillMaxWidth()
                .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                .testTag("schedule_announcement_dialog")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (existingItem != null) "Edit Announcement" else "Schedule / Send Announcement",
                    style = MaterialTheme.typography.titleLarge,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (isUrgent) {
                        "URGENT: bypasses $dailyCap/day and 21/week caps; the 10-min gap still applies."
                    } else {
                        "Respects 10-min gap, max $dailyCap/day and 21/week caps."
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isUrgent) palette.accent else palette.onCardSubtext,
                    fontWeight = if (isUrgent) FontWeight.Medium else FontWeight.Normal,
                    modifier = Modifier.testTag("schedule_announcement_caps_hint")
                )

                OutlinedTextField(
                    value = title,
                    onValueChange = {
                        // Round 13 Area C (P3-2): bounded input.
                        title = it.truncateSurrogateSafe(MAX_ANNOUNCEMENT_TITLE_LENGTH)
                        validationError = null
                    },
                    label = { Text("Title (optional, emojis supported)") },
                    singleLine = true,
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("schedule_announcement_title_input")
                )

                OutlinedTextField(
                    value = body,
                    onValueChange = {
                        body = it.truncateSurrogateSafe(MAX_ANNOUNCEMENT_BODY_LENGTH)
                        validationError = null
                    },
                    label = { Text("Message text") },
                    minLines = 2,
                    maxLines = 4,
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("schedule_announcement_body_input")
                )

                // Fix 135 (Round 9 A4): message-only edit — the type/link,
                // image and audience controls below are create-only. On
                // edit they are hidden and the existing values are passed
                // through at the save site, so correcting the message can
                // no longer silently flip an announcement to URGENT,
                // re-target it, or add a link/image.
                if (existingItem == null) {
                Text(
                    text = "ANNOUNCEMENT TYPE",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCardSubtext
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MonochromeOptionChip(
                        label = "Message Only",
                        selected = !isLinkType,
                        onClick = {
                            isLinkType = false
                            validationError = null
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("schedule_announcement_type_message_only")
                    )
                    MonochromeOptionChip(
                        label = "Message + Link",
                        selected = isLinkType,
                        onClick = {
                            isLinkType = true
                            validationError = null
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("schedule_announcement_type_link")
                    )
                }

                if (isLinkType) {
                    OutlinedTextField(
                        value = linkUrl,
                        onValueChange = {
                            linkUrl = it.truncateSurrogateSafe(MAX_ANNOUNCEMENT_URL_LENGTH)
                            validationError = null
                        },
                        label = { Text("Link URL (https://...)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("schedule_announcement_link_input")
                    )

                    OutlinedTextField(
                        value = buttonText,
                        onValueChange = {
                            buttonText = it.truncateSurrogateSafe(MAX_ANNOUNCEMENT_BUTTON_LENGTH)
                            validationError = null
                        },
                        label = { Text("Button Text (e.g. Join)") },
                        singleLine = true,
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("schedule_announcement_button_text_input")
                    )
                } else {
                    Text(
                        text = "Shows as a clean message pop-up with no action button.",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext
                    )
                }

                OutlinedTextField(
                    value = imageUrl,
                    onValueChange = {
                        imageUrl = it.truncateSurrogateSafe(MAX_ANNOUNCEMENT_URL_LENGTH)
                        validationError = null
                    },
                    label = { Text("Banner Image URL (optional https://...)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("schedule_announcement_image_url_input")
                )

                HorizontalDivider(color = palette.hairline)

                Text(
                    text = "TARGET AUDIENCE",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCardSubtext
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MonochromeOptionChip(
                        label = "Everyone (All Users)",
                        selected = selectedAudience == AnnouncementAudience.ALL,
                        onClick = {
                            selectedAudience = AnnouncementAudience.ALL
                            validationError = null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("schedule_announcement_audience_all")
                    )
                    MonochromeOptionChip(
                        label = "Not Completed Daily Target Today",
                        selected = selectedAudience == AnnouncementAudience.INCOMPLETE_DAILY_TARGET,
                        onClick = {
                            selectedAudience = AnnouncementAudience.INCOMPLETE_DAILY_TARGET
                            validationError = null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("schedule_announcement_audience_incomplete")
                    )
                    MonochromeOptionChip(
                        label = "Inactive for X Days",
                        selected = selectedAudience == AnnouncementAudience.INACTIVE_DAYS,
                        onClick = {
                            selectedAudience = AnnouncementAudience.INACTIVE_DAYS
                            validationError = null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("schedule_announcement_audience_inactive")
                    )
                }

                if (selectedAudience == AnnouncementAudience.INACTIVE_DAYS) {
                    OutlinedTextField(
                        value = inactiveDaysInput,
                        onValueChange = { raw ->
                            // Round 60 Area A F4:
                            // sign/decimal paste
                            // refuses whole.
                            announcementDayCountInput(raw)
                                ?.let {
                                    inactiveDaysInput = it
                                    validationError = null
                                }
                        },
                        label = { Text("Inactive Days Threshold (default 3, max 365)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("schedule_announcement_inactive_days_input")
                    )
                }
                }

                HorizontalDivider(color = palette.hairline)

                if (existingItem == null) {
                Surface(
                    color = if (isUrgent) palette.subtleSurface else palette.cardSurface,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, if (isUrgent) palette.accent else palette.hairline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            isUrgent = !isUrgent
                            validationError = null
                        }
                        .minimumInteractiveComponentSize()
                        .testTag("schedule_announcement_urgent_toggle")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Checkbox(
                            checked = isUrgent,
                            onCheckedChange = null,
                            colors = CheckboxDefaults.colors(
                                checkedColor = palette.accent,
                                uncheckedColor = palette.onCard,
                                checkmarkColor = palette.onAccent
                            )
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "Urgent Announcement",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.onCard,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Surface(
                                    color = if (isUrgent) palette.accent else palette.cardSurface,
                                    shape = RoundedCornerShape(999.dp),
                                    border = BorderStroke(1.dp, if (isUrgent) palette.accent else palette.hairline),
                                    modifier = Modifier.testTag("schedule_announcement_urgent_badge")
                                ) {
                                    Text(
                                        text = "URGENT",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isUrgent) palette.onAccent else palette.onCardSubtext,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Text(
                                text = "Bypasses $dailyCap/day & 21/week caps; 10-min gap still applies",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.onCardSubtext
                            )
                        }
                    }
                }
                // Fix 297 (owner order 4 Dec 2026): "sirf ek martaba"
                // toggle — show only on the start day, only once.
                Surface(
                    color = if (showOnce) palette.subtleSurface else palette.cardSurface,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, if (showOnce) palette.accent else palette.hairline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            showOnce = !showOnce
                            validationError = null
                        }
                        .minimumInteractiveComponentSize()
                        .testTag("schedule_announcement_show_once_toggle")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Checkbox(
                            checked = showOnce,
                            onCheckedChange = null,
                            colors = CheckboxDefaults.colors(
                                checkedColor = palette.accent,
                                uncheckedColor = palette.onCard,
                                checkmarkColor = palette.onAccent
                            )
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "صرف ایک مرتبہ دکھائیں",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.onCard,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Surface(
                                    color = if (showOnce) palette.accent else palette.cardSurface,
                                    shape = RoundedCornerShape(999.dp),
                                    border = BorderStroke(1.dp, if (showOnce) palette.accent else palette.hairline),
                                    modifier = Modifier.testTag("schedule_announcement_show_once_badge")
                                ) {
                                    Text(
                                        text = "1X",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (showOnce) palette.onAccent else palette.onCardSubtext,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Text(
                                text = "صرف ایک دن، ایک دفعہ — اگلے دن نہیں دکھے گا",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.onCardSubtext
                            )
                        }
                    }
                }
                }

                // Fix R5-S-P3-3 (Round 5): pause a live announcement
                // without deleting it. Edit-only — a new announcement is
                // always active. Pausing cancels its alarm and blocks
                // popup / push / dispatch until the owner unpauses it.
                if (existingItem != null) {
                    Surface(
                        color = if (isActive) palette.subtleSurface else palette.cardSurface,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, if (isActive) palette.accent else palette.hairline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                isActive = !isActive
                                validationError = null
                            }
                            .minimumInteractiveComponentSize()
                            .testTag("schedule_announcement_active_toggle")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Checkbox(
                                checked = isActive,
                                onCheckedChange = null,
                                colors = CheckboxDefaults.colors(
                                    checkedColor = palette.accent,
                                    uncheckedColor = palette.onCard,
                                    checkmarkColor = palette.onAccent
                                )
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = "Active",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.onCard,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = if (isActive) {
                                        "Shows and pushes as scheduled"
                                    } else {
                                        "Paused — will not show or push until re-enabled"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.onCardSubtext
                                )
                            }
                        }
                    }
                }

                // Fix 298: show-once is create-only — on edit the owner
                // can see it but not change it (edits keep the value).
                if (existingItem != null && existingItem.showOnce) {
                    Text(
                        text = "صرف ایک مرتبہ دکھائیں — صرف ایک دن، ایک دفعہ",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("schedule_announcement_show_once_readonly")
                    )
                }

                HorizontalDivider(color = palette.hairline)

                // Fix R2-A-P3-2: an edit keeps the original schedule — the
                // date/time pickers would be ignored, so they are hidden
                // and the owner is told the window stays unchanged.
                if (existingItem == null) {
                Text(
                    text = "SEND TIME",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCardSubtext
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MonochromeOptionChip(
                        label = "Send Now",
                        selected = !isScheduledForLater,
                        onClick = {
                            isScheduledForLater = false
                            validationError = null
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("schedule_announcement_send_now")
                    )
                    MonochromeOptionChip(
                        label = "Schedule",
                        selected = isScheduledForLater,
                        onClick = {
                            isScheduledForLater = true
                            validationError = null
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("schedule_announcement_schedule_later")
                    )
                }

                if (isScheduledForLater) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        WhiteBorderPillButton(
                            text = "+2 min test",
                            onClick = {
                                val target = Instant.ofEpochMilli(nowProvider())
                                    .atZone(zoneId)
                                    .toLocalDateTime()
                                    .plusMinutes(2)
                                selectedDate = target.toLocalDate()
                                selectedHour = target.hour
                                selectedMinute = target.minute
                                validationError = null
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("schedule_announcement_preset_2min")
                        )
                        WhiteBorderPillButton(
                            text = "Next الْجُمُعَةُ",
                            onClick = {
                                val today = Instant.ofEpochMilli(nowProvider())
                                    .atZone(zoneId)
                                    .toLocalDate()
                                val nextFriday = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.FRIDAY))
                                val candidate = LocalDateTime.of(nextFriday, LocalTime.of(12, 30))
                                val nowLocal = Instant.ofEpochMilli(nowProvider())
                                    .atZone(zoneId)
                                    .toLocalDateTime()
                                val resolved = if (candidate.isAfter(nowLocal)) {
                                    candidate
                                } else {
                                    candidate.plusWeeks(1)
                                }
                                selectedDate = resolved.toLocalDate()
                                selectedHour = resolved.hour
                                selectedMinute = resolved.minute
                                validationError = null
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("schedule_announcement_preset_jumuah")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        WhiteBorderPillButton(
                            text = selectedDate.format(dateFormatter),
                            onClick = { showDatePicker = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("schedule_announcement_date_button")
                        )
                        WhiteBorderPillButton(
                            text = formatClockTime12h(selectedHour, selectedMinute),
                            onClick = { showTimePicker = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("schedule_announcement_time_button")
                        )
                    }

                    Text(
                        text = "Scheduled for: ${scheduledDateTime.format(DateTimeFormatter.ofPattern("dd MMM yyyy, h:mm a", Locale.US))}",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.testTag("schedule_announcement_scheduled_preview")
                    )
                }

                OutlinedTextField(
                    value = durationDaysInput,
                    onValueChange = { raw ->
                        announcementDayCountInput(raw)
                            ?.let {
                                durationDaysInput = it
                                validationError = null
                            }
                    },
                    label = { Text("Duration in days (default 7, max 365)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("schedule_announcement_duration_days_input")
                )
                } else {
                    Text(
                        text = "Schedule stays the same — only the message changes.",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext,
                        modifier = Modifier.testTag("schedule_announcement_edit_schedule_note")
                    )
                }

                if (validationError != null) {
                    Text(
                        text = validationError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.error,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("schedule_announcement_error")
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("schedule_announcement_cancel_button")
                    ) {
                        Text("Cancel", color = palette.onCardSubtext)
                    }
                    BlackPillButton(
                        text = if (existingItem != null) "Save Changes" else if (isScheduledForLater) "Schedule" else "Send Now",
                        onClick = {
                            val cleanTitle = title.trim()
                            val cleanBody = body.trim()
                            if (cleanTitle.isEmpty() && cleanBody.isEmpty()) {
                                validationError = "Please enter an announcement message."
                                return@BlackPillButton
                            }

                            // Round 16 Area C (P3-12): on EDIT the
                            // link/image/audience controls are
                            // hidden and their values preserved
                            // verbatim (Fix 135) — validating
                            // them blocked a message-only edit
                            // whenever the preserved link/image
                            // no longer passed today's rule
                            // (e.g. an http link saved before
                            // P3-6), with no visible field to
                            // fix. Validate only what the form
                            // actually shows: create mode.
                            val cleanLink = linkUrl.trim()
                            val cleanImage = imageUrl.trim()
                            val urlError = announcementUrlFieldError(
                                isEdit = existingItem != null,
                                isLinkType = isLinkType,
                                cleanLink = cleanLink,
                                cleanImage = cleanImage
                            )
                            if (urlError != null) {
                                validationError = urlError
                                return@BlackPillButton
                            }

                            // Round 28 Area C (P3): >365 used to
                            // clamp silently in the builder — the
                            // save now blocks with the reason.
                            val inactiveDays = if (existingItem == null &&
                                selectedAudience == AnnouncementAudience.INACTIVE_DAYS
                            ) {
                                val inactiveError =
                                    announcementInactiveDaysFieldError(inactiveDaysInput)
                                if (inactiveError != null) {
                                    validationError = inactiveError
                                    return@BlackPillButton
                                }
                                inactiveDaysInput.trim().toInt()
                            } else {
                                AnnouncementItem.DEFAULT_INACTIVE_DAYS_THRESHOLD
                            }

                            val nowMillis = nowProvider()
                            val scheduledMillis = if (isScheduledForLater) {
                                val chosenMillis = scheduledDateTime
                                    .atZone(zoneId)
                                    .toInstant()
                                    .toEpochMilli()
                                if (chosenMillis <= nowMillis) {
                                    validationError = "Please choose a future date and time."
                                    return@BlackPillButton
                                }
                                chosenMillis
                            } else {
                                0L
                            }

                            // Round 28 Area C (P3): 0 used to become
                            // 1 and 999 became 365, silently. On
                            // create (the only mode showing the
                            // field) an out-of-range value blocks
                            // the save; on edit the field is hidden
                            // and the preserved window wins in the
                            // builder, so nothing here can block a
                            // message-only edit (Round 16 rule).
                            if (existingItem == null) {
                                val durationError =
                                    announcementDurationDaysFieldError(durationDaysInput)
                                if (durationError != null) {
                                    validationError = durationError
                                    return@BlackPillButton
                                }
                            }
                            val durationDays = durationDaysInput.trim()
                                .toIntOrNull()?.coerceAtLeast(1) ?: 7

                            val item = buildAnnouncementItemFromForm(
                                title = cleanTitle,
                                body = cleanBody,
                                // Fix 135 (Round 9 A4): message-only edit —
                                // the hidden controls above keep their
                                // existing values, and the save passes them
                                // through explicitly, so an edit can never
                                // change audience / urgency / link / image.
                                isLinkType = existingItem?.let { it.buttonAction == AnnouncementAction.LINK } ?: isLinkType,
                                linkUrl = existingItem?.buttonUrl ?: cleanLink,
                                buttonText = existingItem?.buttonText ?: buttonText.trim().ifEmpty { "Join" },
                                imageUrl = existingItem?.imageUrl ?: cleanImage.ifEmpty { null },
                                targetAudience = existingItem?.targetAudience ?: selectedAudience,
                                inactiveDaysThreshold = existingItem?.inactiveDaysThreshold ?: inactiveDays,
                                scheduledAtMillis = scheduledMillis,
                                isUrgent = existingItem?.isUrgent ?: isUrgent,
                                // Fix 297: the "sirf ek martaba" toggle.
                                showOnce = existingItem?.showOnce ?: showOnce,
                                nowMillis = nowMillis,
                                durationDays = durationDays,
                                existingId = existingItem?.id,
                                existingStartAtMillis = existingItem?.effectiveStartAtMillis ?: 0L,
                                existingEndAtMillis = existingItem?.endAtMillis ?: 0L,
                                existingScheduledAtMillis = existingItem?.scheduledAtMillis ?: 0L,
                                existingMaxShowsPerDay = existingItem?.maxShowsPerDay,
                                // Round 2 Area C: an edit must not reset
                                // the weekly cap / priority, nor drop a
                                // non-LINK action (UPDATE/SHARE) to NONE.
                                existingMaxShowsPerWeek = existingItem?.maxShowsPerWeek,
                                existingPriority = existingItem?.priority,
                                existingButtonAction = existingItem?.buttonAction,
                                // Fix R5-S-P3-3 (Round 5): the pause toggle.
                                isActive = isActive,
                                existingAuthorEmail = existingItem?.authorEmail
                            )
                            onSchedule(item)
                        },
                        modifier = Modifier.testTag("schedule_announcement_submit_button")
                    )
                }
            }
        }
    }

    if (showDatePicker) {
        val initialUtcMillis = remember(selectedDate) {
            selectedDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        val todayUtcMillis = remember {
            LocalDate.now(zoneId).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = initialUtcMillis,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean {
                    return utcTimeMillis >= todayUtcMillis
                }
            }
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            selectedDate = Instant.ofEpochMilli(millis)
                                .atZone(ZoneOffset.UTC)
                                .toLocalDate()
                        }
                        showDatePicker = false
                    }
                ) {
                    Text("OK", color = palette.accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
            },
            colors = DatePickerDefaults.colors(containerColor = palette.cardSurface)
        ) {
            DatePicker(
                state = datePickerState,
                colors = DatePickerDefaults.colors(
                    containerColor = palette.cardSurface,
                    titleContentColor = palette.onCard,
                    headlineContentColor = palette.onCard,
                    weekdayContentColor = palette.onCardSubtext,
                    subheadContentColor = palette.onCard,
                    yearContentColor = palette.onCard,
                    currentYearContentColor = palette.onCard,
                    selectedYearContentColor = palette.onAccent,
                    selectedYearContainerColor = palette.accent,
                    dayContentColor = palette.onCard,
                    selectedDayContentColor = palette.onAccent,
                    selectedDayContainerColor = palette.accent,
                    todayContentColor = palette.accent,
                    todayDateBorderColor = palette.accent
                )
            )
        }
    }

    if (showTimePicker) {
        val timeState = rememberTimePickerState(
            initialHour = selectedHour,
            initialMinute = selectedMinute,
            is24Hour = false
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            title = { Text("Select Send Time", color = palette.onCard) },
            text = {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    TimePicker(
                        state = timeState,
                        colors = TimePickerDefaults.colors(
                            clockDialColor = palette.subtleSurface,
                            selectorColor = palette.accent,
                            containerColor = palette.cardSurface,
                            periodSelectorBorderColor = palette.hairline,
                            periodSelectorSelectedContainerColor = palette.accent,
                            periodSelectorSelectedContentColor = palette.onAccent,
                            periodSelectorUnselectedContainerColor = palette.cardSurface,
                            periodSelectorUnselectedContentColor = palette.onCard,
                            timeSelectorSelectedContainerColor = palette.accent,
                            timeSelectorSelectedContentColor = palette.onAccent,
                            timeSelectorUnselectedContainerColor = palette.subtleSurface,
                            timeSelectorUnselectedContentColor = palette.onCard
                        )
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { showTimePicker = false }) {
                        Text("Cancel", color = palette.onCardSubtext)
                    }
                    BlackPillButton(
                        text = "OK",
                        onClick = {
                            selectedHour = timeState.hour
                            selectedMinute = timeState.minute
                            showTimePicker = false
                        }
                    )
                }
            }
        )
    }
}

@Composable
private fun MonochromeOptionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = AppThemeColors.palette
    Surface(
        color = if (selected) palette.accent else palette.cardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, if (selected) palette.accent else palette.hairline),
        modifier = modifier
            .clickable(onClick = onClick)
            .minimumInteractiveComponentSize()
    ) {
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) palette.onAccent else palette.onCard,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }
}

/**
 * Round 16 Area C (P3-12): URL validation for the fields the
 * form SHOWS. On edit the link/image controls are hidden and
 * preserved verbatim (Fix 135), so they are never validated —
 * a preserved http link (saved before the P3-6 https rule)
 * must not block a message-only edit with no field to fix.
 * Create mode validates link (when link type) and image
 * (when present) under the strict https/no-userinfo rule.
 */
internal fun announcementUrlFieldError(
    isEdit: Boolean,
    isLinkType: Boolean,
    cleanLink: String,
    cleanImage: String
): String? {
    if (isEdit) return null
    if (isLinkType && !isValidHttpUrl(cleanLink)) {
        return "Link URL must be a valid https:// link."
    }
    if (cleanImage.isNotEmpty() && !isValidHttpUrl(cleanImage)) {
        return "Banner image URL must be a valid https:// link."
    }
    return null
}

internal fun isValidHttpUrl(url: String): Boolean =
    // Round 13 Area C (P3-11): scheme alone is not a link —
    // a real host is required ("https://" passed before).
    isValidHttpUrlWithHost(url)

/**
 * Round 29 Area C (P3): the day-count fields fold
 * Urdu/Arabic-Indic/fullwidth digits to ASCII on input
 * (the shared search fold) — Char.isDigit() admitted
 * ۹۹۹/٧/７ verbatim and the validators then failed
 * toIntOrNull() with a misleading "must be at least 1".
 * Folded on entry, ۹۹۹ shows as 999 and meets the honest
 * max-365 error; ٧ shows as a valid 7.
 */
internal fun announcementDayCountInput(
    raw: String
): String? =
    // Round 60 Area A F4: the shared
    // integer-field judge — "-30" / "1.5"
    // refuse whole instead of landing as
    // 30 / 15 days. Null = keep previous.
    com.example.groups.GroupLogic
        .integerInputOrNull(raw, 3)

/**
 * Round 28 Area C (P3): the day-count fields accept three
 * digits (999) but the builder silently clamped duration
 * and inactive-days to 365 (and duration 0 to 1) — the
 * owner saved one number and the announcement ran with
 * another, no label, no message. Honest validation now:
 * the labels state the maximum and an out-of-range value
 * blocks the save with a plain error, exactly like the
 * URL fields above. The builder clamp stays as a backstop
 * for direct callers / preserved edit values only.
 * Blank duration is still the documented default (7).
 */
internal fun announcementInactiveDaysFieldError(input: String): String? {
    // Round 29 Area C (P3): fold Urdu/Arabic-Indic/
    // fullwidth digits first — ۹۹۹ admitted by the input
    // filter failed toIntOrNull() and reported a
    // misleading "at least 1" instead of the max error;
    // ٧ is a valid 7.
    val days = normalizeUrduDigits(input.trim()).toIntOrNull()
    return when {
        days == null || days < 1 -> "Inactive days must be at least 1."
        days > AnnouncementItem.MAX_INACTIVE_DAYS_THRESHOLD ->
            "Inactive days must be ${AnnouncementItem.MAX_INACTIVE_DAYS_THRESHOLD} or less."
        else -> null
    }
}

internal fun announcementDurationDaysFieldError(input: String): String? {
    val clean = normalizeUrduDigits(input.trim())
    if (clean.isEmpty()) return null // blank = default 7
    val days = clean.toIntOrNull()
    return when {
        days == null || days < 1 -> "Duration must be at least 1 day."
        days > 365 -> "Duration must be 365 days or less."
        else -> null
    }
}

internal fun buildAnnouncementItemFromForm(
    title: String,
    body: String,
    isLinkType: Boolean,
    linkUrl: String,
    buttonText: String,
    imageUrl: String?,
    targetAudience: AnnouncementAudience,
    inactiveDaysThreshold: Int,
    scheduledAtMillis: Long,
    isUrgent: Boolean = false,
    // Fix 297: the "sirf ek martaba" option — show only on the start
    // day, only once.
    showOnce: Boolean = false,
    nowMillis: Long = System.currentTimeMillis(),
    durationDays: Int = 7,
    // Fix R2-A-P3-2: editing keeps the original id and window, so every
    // user's per-announcement state (shown/dismissed/acted) survives.
    existingId: String? = null,
    existingStartAtMillis: Long = 0L,
    existingEndAtMillis: Long = 0L,
    existingScheduledAtMillis: Long = 0L,
    // Fix R4-A-P3-8 (Round 4): editing keeps the original per-announcement
    // daily cap too — the dialog never exposes a cap, so taking the current
    // global cap on every edit silently rewrote it when the owner had
    // changed the global cap since creation.
    existingMaxShowsPerDay: Int? = null,
    // Round 2 Area C: same preservation for the weekly cap and the
    // priority (the form derives priority from urgency alone, so an
    // edit of a custom-priority item silently rewrote it), and for a
    // non-LINK button action (UPDATE/SHARE edits became NONE with no
    // button at all — the form only models LINK vs message).
    existingMaxShowsPerWeek: Int? = null,
    existingPriority: Int? = null,
    existingButtonAction: AnnouncementAction? = null,
    // Fix R5-S-P3-3 (Round 5): pause a live announcement without deleting
    // it. Defaults to active; the dialog passes the toggle's value on edit.
    isActive: Boolean = true,
    // Fix 119 (Round 7 A-P3-4): an edit must keep the ORIGINAL author —
    // the publish path stamps the editor's email when the field is blank,
    // so edits silently re-attributed the announcement.
    existingAuthorEmail: String? = null
): AnnouncementItem {
    // Round 13 Area C (P3-2): caps enforced here too, not
    // only in the text fields — existing-item pass-through
    // values and direct callers are bounded the same way.
    val cleanTitle = title.trim()
        .truncateSurrogateSafe(MAX_ANNOUNCEMENT_TITLE_LENGTH)
    val cleanBody = body.trim()
        .truncateSurrogateSafe(MAX_ANNOUNCEMENT_BODY_LENGTH)
    val cleanLink = linkUrl.trim()
    val cleanButtonText = buttonText.trim()
        .truncateSurrogateSafe(MAX_ANNOUNCEMENT_BUTTON_LENGTH)
        .ifBlank { "Join" }
    // Round 17 Area C (P3): on EDIT the hidden link/image are
    // preserved verbatim (Fix 135) — including a pre-policy
    // http link/image. The old build-from-form silently
    // stripped them (image dropped, LINK action demoted to
    // NONE) on a message-only edit. They stay stored but
    // non-openable: every display/execution surface enforces
    // strict https (parser, dialog, history, tray, LINK
    // execution), so preserving loses no safety and no data.
    // A fresh create still drops an invalid URL here (the
    // form validation blocks it before this runs).
    val isEdit = existingId != null
    val cleanImage = imageUrl?.trim()
        ?.takeIf { it.isNotEmpty() && (isEdit || isValidHttpUrl(it)) }
    val id = existingId?.takeIf { it.isNotBlank() } ?: "ann_${UUID.randomUUID()}"
    val effectiveStart = if (existingId != null && existingStartAtMillis > 0L) {
        existingStartAtMillis
    } else if (scheduledAtMillis > 0L) {
        scheduledAtMillis
    } else {
        nowMillis
    }
    // Round 14 Area C (P3-1/P3-3): bounded window — a
    // pass-through Long.MAX start/scheduled clamps to 2100
    // (only an existing end keeps the open-ended sentinel),
    // and durationDays is capped so start + duration cannot
    // overflow into a negative end.
    val boundedStart = effectiveStart.coerceAtMost(
        com.example.announcements.AnnouncementParser.MAX_TIMESTAMP_MILLIS
    )
    val effectiveEnd = if (existingId != null && existingEndAtMillis > 0L) {
        existingEndAtMillis
    } else {
        (boundedStart +
            durationDays.toLong().coerceIn(1L, 365L) *
            AnnouncementItem.ONE_DAY_MILLIS).coerceAtMost(
            com.example.announcements.AnnouncementParser.MAX_TIMESTAMP_MILLIS
        )
    }

    // Round 2 Area C: on an edit, the existing action wins — the
    // dialog passes the stored action/text/url through, and a
    // UPDATE/SHARE button must survive a title/body edit. A fresh
    // create keeps the form's LINK-or-none behaviour.
    val resolvedAction = when {
        existingId != null && existingButtonAction != null -> existingButtonAction
        isLinkType && isValidHttpUrl(cleanLink) -> AnnouncementAction.LINK
        else -> AnnouncementAction.NONE
    }
    return AnnouncementItem(
        id = id,
        title = cleanTitle,
        body = cleanBody,
        imageUrl = cleanImage,
        buttonText = if (resolvedAction != AnnouncementAction.NONE &&
            (resolvedAction != AnnouncementAction.LINK ||
                isValidHttpUrl(cleanLink) || isEdit)
        ) cleanButtonText else null,
        buttonAction = if (resolvedAction == AnnouncementAction.LINK &&
            !isValidHttpUrl(cleanLink) && !isEdit
        ) AnnouncementAction.NONE else resolvedAction,
        buttonUrl = if (resolvedAction == AnnouncementAction.LINK &&
            cleanLink.isNotEmpty() &&
            (isValidHttpUrl(cleanLink) || isEdit)
        ) cleanLink else null,
        startAtMillis = boundedStart,
        endAtMillis = effectiveEnd,
        maxShowsPerDay = (existingMaxShowsPerDay
            ?: AnnouncementFrequencyStore.configuredMaxShowsPerDay)
            .coerceIn(1, AnnouncementItem.MAX_SHOWS_PER_DAY_LIMIT),
        maxShowsPerWeek = (existingMaxShowsPerWeek
            ?: AnnouncementItem.DEFAULT_MAX_SHOWS_PER_WEEK)
            .coerceIn(1, AnnouncementItem.MAX_SHOWS_PER_WEEK_LIMIT),
        priority = (existingPriority ?: (if (isUrgent) 100 else 10))
            .coerceIn(
                AnnouncementItem.MIN_PRIORITY,
                AnnouncementItem.MAX_PRIORITY
            ),
        scheduledAtMillis = (if (existingId != null) {
            existingScheduledAtMillis
        } else {
            scheduledAtMillis
        }).coerceAtMost(
            com.example.announcements.AnnouncementParser.MAX_TIMESTAMP_MILLIS
        ),
        targetAudience = targetAudience,
        inactiveDaysThreshold = inactiveDaysThreshold.coerceIn(
            1, AnnouncementItem.MAX_INACTIVE_DAYS_THRESHOLD
        ),
        isUrgent = isUrgent,
        // Fix 297: carry the "sirf ek martaba" option.
        showOnce = showOnce,
        // Fix R5-S-P3-3 (Round 5): the pause toggle.
        active = isActive,
        // Fix 119 (Round 7 A-P3-4): keep the original author on edit.
        authorEmail = existingAuthorEmail.orEmpty(),
        // Fix R4-A-P2-1 (Round 4): every edit is flagged. The repo clears
        // the push marker (and the flag) only when the cloud doc actually
        // carries one, so an edit of a never-pushed announcement costs one
        // extra server read and nothing else — while an offline edit of a
        // pushed announcement now re-pushes once via the retry loop.
        needsRepush = existingId != null
    )
}

private fun formatClockTime12h(hour: Int, minute: Int): String {
    val amPm = if (hour >= 12) "PM" else "AM"
    val h12 = when {
        hour == 0 -> 12
        hour > 12 -> hour - 12
        else -> hour
    }
    return String.format(Locale.US, "%d:%02d %s", h12, minute, amPm)
}
