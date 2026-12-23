package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.EmojiEvents
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.boundedIdForTag
import com.example.boundedCleanedNameOrNull
import com.example.boundedNameForDisplay
import com.example.floating.FloatingCounterManager
import com.example.floating.SmallOneCroreLogoGlyph
import com.example.groups.GroupCelebrationNotice
import com.example.groups.GroupCelebrationType
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.MAX_GROUP_OWNERS
import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.InviteLink
import com.example.groups.ShareInviteOutcome
import com.example.groups.MemberHistoryDoc
import com.example.groups.memberPeriodCountForDisplay
import com.example.groups.noPeriodTargetLabel
import com.example.groups.periodDeferredNote
import com.example.groups.periodTargetKindLabel
import com.example.groups.periodTotals
import com.example.groups.targetPeriodRange
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.WhiteBorderPillButton
import com.example.ui.components.formatNumber
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.appOutlinedTextFieldColors
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun HomeMyGroupsCard(
    groups: List<GroupItem>,
    onOpenGroups: () -> Unit,
    modifier: Modifier = Modifier,
    // Round 6 Area B P3 (hub counting): occupied slots, not
    // raw list size (pending delete/leave frees the slot).
    slotCount: Int = groups.distinctBy { it.id }.size
) {
    val palette = AppThemeColors.palette
    val distinctGroups = groups.distinctBy { it.id }
    val leadGroup = distinctGroups.firstOrNull()
    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onOpenGroups)
            .testTag("home_my_groups_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(42.dp)
                    .background(if (groups.isNotEmpty()) palette.accent else palette.subtleSurface, RoundedCornerShape(10.dp))
                    .border(1.dp, if (groups.isNotEmpty()) palette.accent else palette.hairline, RoundedCornerShape(10.dp))
            ) {
                Icon(
                    imageVector = Icons.Outlined.Groups,
                    contentDescription = "My Groups",
                    tint = if (groups.isNotEmpty()) palette.onAccent else palette.onCard,
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "My Groups",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold
                    )
                    Surface(
                        color = palette.subtleSurface,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .border(1.dp, palette.hairline, RoundedCornerShape(999.dp))
                    ) {
                        Text(
                            text = groupSlotBadgeText(slotCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.onCard,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                .testTag("home_my_groups_count")
                        )
                    }
                }
                Text(
                    text = if (leadGroup != null) {
                        val rest = if (distinctGroups.size > 1) " (+${distinctGroups.size - 1} more)" else ""
                        // Round 41 Area B F1: bounded
                        // display/semantics name — the
                        // raw mega name rode this Text
                        // whole (maxLines ellipsized
                        // the pixels, TalkBack spoke
                        // all of it). Raw identity
                        // untouched.
                        "${boundedNameForDisplay(leadGroup.name, "Group")}$rest · ${formatNumber(leadGroup.effectiveGroupTotal)} total"
                    } else {
                        "Create a group or join with an invite code"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.onCardSubtext,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = "Open My Groups",
                tint = palette.onCard,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/**
 * Round 7 Area B P3 (hub slot stale / already-member join
 * enable): Join stays enabled for a valid code even when
 * the slot count reads full — the count can be stale (a
 * slot freed in the cloud, refresh still running) and a
 * code for a group the user already belongs to consumes
 * no slot at all (restore/rejoin). The repository join
 * rechecks max-5 against the cloud list and answers
 * GROUP_LIMIT honestly, so enabling here cannot over-join.
 */
internal fun hubJoinEnabled(
    joinCodeInput: String,
    isJoiningGroup: Boolean
): Boolean =
    // Round 8 Share S3: EXACTLY six — the old >= 4 enabled
    // Join for 4/5-char fragments and 7+ char strings that
    // extractInviteCodeInput could not resolve to a code, so
    // the tap only ever answered "invalid code".
    GroupLogic.extractInviteCodeInput(joinCodeInput).length == 6 &&
        !isJoiningGroup

/**
 * Round 8 Share S3 (create stale enable): Create stays
 * enabled even when the slot count reads full — like Join
 * (Round 7), the count can be stale (a slot freed in the
 * cloud, refresh still running, a pending leave/delete not
 * yet reflected), and the repository create rechecks max-5
 * against the cloud list and answers honestly. Disabling
 * here stranded a user with a free slot behind a stale
 * count with no way to even attempt.
 */
internal fun hubCreateEnabled(slotCount: Int): Boolean = true

/**
 * Round 31 Area B F6: slot-count labels stay honest
 * past the max. A user can legitimately hold 6+
 * groups (joined before the cap, restored, another
 * device), and "$slotCount of 5" / "6 / 5" read as
 * a contradiction. At or under the max the familiar
 * fraction stands; past it the actual count leads
 * with the max beside it.
 */
internal fun groupSlotCountText(slotCount: Int): String =
    if (slotCount <= GroupLogic.MAX_GROUPS_PER_USER) {
        "$slotCount of ${GroupLogic.MAX_GROUPS_PER_USER} group slots used"
    } else {
        "$slotCount groups (max ${GroupLogic.MAX_GROUPS_PER_USER})"
    }

internal fun groupSlotBadgeText(slotCount: Int): String =
    if (slotCount <= GroupLogic.MAX_GROUPS_PER_USER) {
        "$slotCount / ${GroupLogic.MAX_GROUPS_PER_USER}"
    } else {
        "$slotCount groups (max ${GroupLogic.MAX_GROUPS_PER_USER})"
    }

/**
 * Round 31 Area B F6: the limit notice names the
 * ACTUAL count — it always said "You are in 5
 * groups (max)" even at 6+, contradicting the
 * header above it.
 */
internal fun groupLimitNoticeText(slotCount: Int): String =
    "You are in $slotCount groups " +
        "(max ${GroupLogic.MAX_GROUPS_PER_USER}). " +
        "Open a group and tap Leave Group to free a slot."

/**
 * Round 31 Area B F6: the create dialog's target
 * heading / amount label follow the SELECTED
 * period — they always said WEEKLY / "Weekly target
 * amount" even with Monthly or Custom chosen.
 */
internal fun periodTargetHeading(kind: GroupPeriodKind): String =
    "${periodTargetKindLabel(kind).uppercase()} TARGET"

internal fun periodTargetAmountLabel(kind: GroupPeriodKind): String =
    "${periodTargetKindLabel(kind)} target amount"

/**
 * Round 30 Area B F2: the clear-removed-members result
 * toast, or null when it must not show. The repository
 * call is actor-fenced, but the result toast posted
 * unconditionally after the await — a sign-out/switch
 * during it posted the old account's result over the
 * next session. The caller captures the actor at tap
 * and rechecks after the await (the adjust-status
 * pattern); only the same still-signed-in actor sees
 * the result.
 */
internal fun clearRemovedToastMessage(
    cleared: Boolean,
    actorStillCurrent: Boolean
): String? = when {
    !actorStillCurrent -> null
    cleared ->
        "Removed members can join again with the invite link or code."
    else -> "Could not update — check internet and try again."
}

/** True when [joinCodeInput] resolves to a group already joined. */
internal fun hubJoinCodeAlreadyMember(
    joinCodeInput: String,
    groups: List<GroupItem>
): Boolean {
    val code = GroupLogic.extractInviteCodeInput(joinCodeInput)
    return code.length == 6 && groups.any {
        GroupLogic.normalizeInviteCode(it.inviteCode) == code
    }
}

/**
 * Round 25 Area A F3: the hub/detail status banner,
 * rendered in the STICKY header (outside the scrolling
 * list/column, and on the detail spinner branch too).
 * It used to sit at the top of the scroll content —
 * and not render at all while the detail showed its
 * loading spinner — while AppNavigation marked the
 * status consumed purely from the route, so a status
 * set from an action far below (or during loading)
 * was consumed unseen and never snackbared on leaving.
 * Sticky = actually shown whenever the route is
 * composed, which is what makes the route-level
 * consume true. Tap dismisses (generation-guarded).
 */
@Composable
internal fun GroupStatusBanner(
    statusMessage: String,
    statusMessageGeneration: Long,
    testTag: String,
    onClearStatusMessage: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = AppThemeColors.palette
    Surface(
        color = palette.subtleSurface,
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, palette.strongBorder, RoundedCornerShape(12.dp))
            // Round 26 Area A F1: the dismiss tap was a
            // nameless clickable — TalkBack read the message
            // text with no hint it could be dismissed, and
            // no button role. Label + role name the action;
            // the message text stays readable as content.
            .clickable(
                onClickLabel = "Dismiss message",
                role = Role.Button
            ) {
                onClearStatusMessage(statusMessageGeneration)
            }
            .testTag(testTag)
    ) {
        Text(
            text = statusMessage,
            style = MaterialTheme.typography.bodySmall,
            color = palette.onCard,
            modifier = Modifier.padding(14.dp)
        )
    }
}

@Composable
fun GroupsHubScreen(
    groups: List<GroupItem>,
    groupsLoaded: Boolean = false,
    slotCount: Int = groups.distinctBy { it.id }.size,
    statusMessage: String?,
    // Round 24 Area A F2: banner tap clears only the
    // shown generation, never a newer replacement.
    statusMessageGeneration: Long = 0L,
    isJoiningGroup: Boolean = false,
    onClearStatusMessage: (Long) -> Unit,
    onBack: () -> Unit,
    onOpenGroup: (String) -> Unit,
    onCreateGroup: (name: String, type: GroupType, zikrName: String?, targetCount: Long, weeklyTargetCount: Long?, targetPeriodKind: GroupPeriodKind, targetPeriodStartDateKey: String, targetPeriodEndDateKey: String) -> Unit,
    onJoinByCode: (String) -> Unit
) {
    BackHandler(onBack = onBack)
    val palette = AppThemeColors.palette

    var joinCodeInput by remember { mutableStateOf("") }
    var showCreateDialog by remember { mutableStateOf(false) }
    val atGroupLimit = slotCount >= GroupLogic.MAX_GROUPS_PER_USER
    val groupIdsSnapshot = remember(groups) { groups.map { it.id }.toSet() }
    var previousGroupIds by remember { mutableStateOf(groupIdsSnapshot) }
    androidx.compose.runtime.LaunchedEffect(groupIdsSnapshot) {
        if (groupIdsSnapshot.any { it !in previousGroupIds }) {
            joinCodeInput = ""
        }
        previousGroupIds = groupIdsSnapshot
    }

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground()

        // Fix R5-U-P3-5 (Round 5): the hub composed every group row eagerly
        // in a scrolling Column — every other list in the app is a keyed
        // lazy list. The static sections are items; the group cards are
        // keyed items, so a long group list only composes what is on screen.
        // Round 25 Area A F3: header + status banner are
        // STICKY above the list (see GroupStatusBanner) —
        // a status from an action scrolled far below is
        // shown where the user is, not consumed offscreen
        // at the top of the list.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .align(Alignment.TopCenter)
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("groups_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = palette.onCanvas
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "My Groups",
                        style = MaterialTheme.typography.headlineMedium,
                        color = palette.onCanvas
                    )
                    Text(
                        text = groupSlotCountText(slotCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCanvasSubtext
                    )
                    // Fix 156 (Round 10 L2-P3-2): groups have synced to
                    // the cloud since 30 Nov — the old "saved on this
                    // phone only" line was untrue. Say what is true: the
                    // cloud holds the groups and counts sync automatically.
                    Text(
                        text = "Groups sync to the cloud — counts update automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCanvasSubtext
                    )
                }
            }

            if (!statusMessage.isNullOrBlank()) {
                GroupStatusBanner(
                    statusMessage = statusMessage,
                    statusMessageGeneration =
                        statusMessageGeneration,
                    testTag = "groups_status_banner",
                    onClearStatusMessage = onClearStatusMessage
                )
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("groups_list"),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
            // Join with invite code card
            item {
            Surface(
                color = palette.cardSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "JOIN WITH CODE",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCardSubtext
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = joinCodeInput,
                            // P1-5: a pasted invite LINK (~63 chars) or
                            // share message must reach extractInviteCodeInput
                            // whole — the old uppercase().take(48) cut the
                            // code off the end of the link before extract
                            // ever saw it. Cap only against absurd pastes.
                            onValueChange = {
                                joinCodeInput = it.take(512)
                                // Fix 163: typing/pasting a new
                                // code or link clears the stale
                                // status banner — a previous
                                // attempt's "Invalid code" used
                                // to sit above a valid paste and
                                // read as this attempt's result.
                                if (!statusMessage.isNullOrBlank()) {
                                    onClearStatusMessage(
                                        statusMessageGeneration
                                    )
                                }
                            },
                            placeholder = { Text("Enter invite code or paste invite link") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                            colors = appOutlinedTextFieldColors(),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("groups_join_code_input")
                        )
                        BlackPillButton(
                            text = if (isJoiningGroup) "Joining..." else "Join",
                            enabled = hubJoinEnabled(joinCodeInput, isJoiningGroup),
                            onClick = {
                                onJoinByCode(joinCodeInput)
                            },
                            modifier = Modifier.testTag("groups_join_button")
                        )
                    }
                    if (atGroupLimit &&
                        !hubJoinCodeAlreadyMember(joinCodeInput, groups)
                    ) {
                        Text(
                            text = groupLimitNoticeText(slotCount),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.onCardSubtext,
                            modifier = Modifier.testTag("groups_limit_notice")
                        )
                    }
                }
            }
            }

            item {
            BlackPillButton(
                text = "Create Group",
                enabled = hubCreateEnabled(slotCount),
                onClick = { showCreateDialog = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("groups_create_button")
            )
            }

            // Fix 129 (Round 8 P3-4): the empty state used to flash on a
            // cold start while the groups were still loading — only show
            // it once the first load has landed.
            if (groupsLoaded && groups.isEmpty()) {
                item {
                Surface(
                    color = palette.cardSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                        .testTag("groups_empty_state")
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Groups,
                            contentDescription = null,
                            tint = palette.onCard,
                            modifier = Modifier.size(32.dp)
                        )
                        Text(
                            text = "No groups joined yet",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.onCard,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Create a group for Durood or any Zikr with a shared target, or enter a friend's invite code above.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.onCardSubtext,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                }
            } else {
                item {
                    Text(
                        text = "YOUR GROUPS",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCanvasSubtext
                    )
                }
                items(
                    items = groups,
                    key = { it.id }
                ) { group ->
                    GroupSummaryCard(
                        group = group,
                        onClick = { onOpenGroup(group.id) }
                    )
                }
            }
            }
        }
    }

    if (showCreateDialog) {
        CreateGroupDialog(
            onDismiss = { showCreateDialog = false },
            onCreate = { name, type, zikrName, target, weeklyTarget, periodKind, startKey, endKey ->
                showCreateDialog = false
                onCreateGroup(name, type, zikrName, target, weeklyTarget, periodKind, startKey, endKey)
            }
        )
    }
}

@Composable
private fun GroupSummaryCard(
    group: GroupItem,
    onClick: () -> Unit
) {
    val palette = AppThemeColors.palette
    // Round 40 Area B: bounded display/a11y name
    // (80 + ellipsis) and bounded id testTags — a
    // corrupt mega name/id never renders, speaks or
    // rides a semantics tag whole. Raw group
    // name/id (identity, actions) untouched.
    val displayGroupName = boundedNameForDisplay(group.name, "Group")
    // Round 41 Area B F1: exact-or-bounded code
    // display — a corrupt mega inviteCode rendered
    // / spoke whole here and on the detail chip.
    // Raw code (copy/share/join identity) untouched.
    val displayInviteCode =
        GroupLogic.boundedInviteCodeForDisplay(group.inviteCode)
    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("group_card_${boundedIdForTag(group.id)}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Surface(
                        color = if (group.type == GroupType.MAIN_DUROOD) palette.accent else palette.subtleSurface,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.border(
                            1.dp,
                            if (group.type == GroupType.MAIN_DUROOD) palette.accent else palette.hairline,
                            RoundedCornerShape(999.dp)
                        )
                    ) {
                        Text(
                            text = boundedNameForDisplay(
                                group.effectiveZikrName, "Durood"
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (group.type == GroupType.MAIN_DUROOD) palette.onAccent else palette.onCard,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                .testTag("group_card_zikr_pill_${boundedIdForTag(group.id)}")
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = displayGroupName,
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "Open $displayGroupName",
                    tint = palette.onCard
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .background(palette.track, RoundedCornerShape(999.dp))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(
                            group.targetProgressFraction.coerceAtLeast(
                                if (group.effectiveGroupTotal > 0L) 0.02f else 0f
                            )
                        )
                        .fillMaxHeight()
                        .background(palette.accent, RoundedCornerShape(999.dp))
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${formatNumber(group.effectiveGroupTotal)} / ${formatNumber(group.effectiveTargetCount)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "${formatGroupMemberCount(group.memberCount)} · Code $displayInviteCode",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCardSubtext
                )
            }
        }
    }
}

internal fun formatGroupMemberCount(count: Int): String {
    return "$count ${if (count == 1) "member" else "members"}"
}

// Fix 155 (Round 10 L2-P3-1): the Make/Remove owner tap the confirm
// dialog below is confirming — one accidental tap used to promote or
// demote a member with no undo signal.
private data class PendingOwnerAction(
    val memberUserId: String,
    val displayName: String,
    val isRemove: Boolean
)

// Fix 244 (2 Dec 2026, owner order): the owner removing a member from the
// group — confirm first, like the owner actions above; the member leaves
// the group and all their group data is deleted from the cloud.
private data class PendingMemberRemoval(
    val memberUserId: String,
    val displayName: String
)

@Composable
fun GroupDetailScreen(
    group: GroupItem?,
    currentUserId: String,
    currentDate: LocalDate,
    isRefreshing: Boolean = false,
    // Fix 142 (Round 9 L2-P1-2): the detail screen never showed any
    // status — both false success and real failures were invisible.
    // Same banner as the hub + the member whose owner change is in
    // flight (its row goes busy instead of looking dead).
    statusMessage: String? = null,
    statusMessageGeneration: Long = 0L,
    onClearStatusMessage: (Long) -> Unit = {},
    ownerActionBusyUserId: String? = null,
    isFloatingButtonEnabled: Boolean? = null,
    onToggleFloatingButton: ((GroupItem) -> Unit)? = null,
    onScreenOpen: () -> Unit = {},
    onScreenClose: () -> Unit = {},
    onRefresh: () -> Unit = {},
    onBack: () -> Unit,
    onRenameGroup: (groupId: String, newName: String) -> Unit = { _, _ -> },
    onAddGroupOwner: (groupId: String, memberUserId: String, memberDisplayName: String) -> Unit = { _, _, _ -> },
    onRemoveGroupOwner: (groupId: String, memberUserId: String, memberDisplayName: String) -> Unit = { _, _, _ -> },
    onRemoveGroupMember: (groupId: String, memberUserId: String, memberDisplayName: String) -> Unit = { _, _, _ -> },
    onLeaveGroup: (String) -> Unit,
    onDeleteGroup: (String) -> Unit = {},
    onAdjustMainGroupCount: (groupId: String, delta: Long) -> Unit = { _, _ -> },
    onIncrementCustomZikr: (groupId: String, delta: Long) -> Unit,
    // Fix 313: tap a member to open their Durood history (MAIN_DUROOD
    // groups only — custom-zikr groups have no daily history).
    onOpenMemberHistory: (groupId: String, memberUserId: String) -> Unit = { _, _ -> },
    // Fix 321: the GROUP history button (owner order 9 Dec 2026) —
    // combined totals + per-member blocks. The "Members' history"
    // button from Fix 320 was never asked for and is deleted.
    onOpenGroupHistory: (groupId: String) -> Unit = {},
    // Fix 314: period histories for the Week / Month / Custom totals +
    // the weekly-target setter (owner only, enforced in the ViewModel).
    // Fix 324 Item 6 (G2): the setter also carries the target's period
    // (null kind = don't change the period).
    periodHistories: Map<String, MemberHistoryDoc> = emptyMap(),
    periodHistoriesLoading: Boolean = false,
    periodHistoriesError: String? = null,
    // Round 39 Area B N3: honest partial period load.
    periodHistoriesDeferredCount: Int = 0,
    onRetryPeriodHistories: () -> Unit = {},
    onSetWeeklyTarget: (groupId: String, target: Long?, targetPeriodKind: GroupPeriodKind?, targetPeriodStartDateKey: String, targetPeriodEndDateKey: String) -> Unit = { _, _, _, _, _ -> }
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val palette = AppThemeColors.palette
    val floatingState by FloatingCounterManager.state.collectAsStateWithLifecycle()

    val activeGroupId = group?.id
    androidx.compose.runtime.DisposableEffect(activeGroupId, currentUserId) {
        if (!activeGroupId.isNullOrBlank()) {
            onScreenOpen()
        }
        onDispose {
            if (!activeGroupId.isNullOrBlank()) {
                onScreenClose()
            }
        }
    }

    // Round 14 Area B P3-7: every dialog/input/confirm
    // state below is keyed by (group, account) — unkeyed
    // remember carried an open leave/delete/owner/remove
    // confirmation, rename/target input, or custom amount
    // into a DIFFERENT group (or account) when the detail
    // recomposed in place, and confirming acted there.
    var showLeaveConfirm by remember(activeGroupId, currentUserId) { mutableStateOf(false) }
    var showDeleteConfirm by remember(activeGroupId, currentUserId) { mutableStateOf(false) }
    // Fix 155 (Round 10 L2-P3-1): the member whose Make/Remove owner tap
    // is awaiting confirmation (null when no dialog is open).
    var pendingOwnerAction by remember(activeGroupId, currentUserId) { mutableStateOf<PendingOwnerAction?>(null) }
    // Fix 244: the member whose removal an owner is confirming.
    var pendingRemoveMember by remember(activeGroupId, currentUserId) { mutableStateOf<PendingMemberRemoval?>(null) }
    var showRenameDialog by remember(activeGroupId, currentUserId) { mutableStateOf(false) }
    var renameInput by remember(activeGroupId, currentUserId) { mutableStateOf("") }
    // Fix 314: weekly-target state (MAIN_DUROOD only). The dialog's
    // custom range defaults to today..today+6 (a target looks forward).
    // Fix 324 Item 6 (G2): the period is the GROUP's target period,
    // not a view selection — the chips are gone. The dialog keeps its
    // own period state below (targetPeriodKind / targetCustomStart /
    // targetCustomEnd), initialised from the group when it opens.
    var showTargetDialog by remember(activeGroupId, currentUserId) { mutableStateOf(false) }
    var targetInput by remember(activeGroupId, currentUserId) { mutableStateOf("") }
    var targetPeriodKind by remember(activeGroupId, currentUserId) { mutableStateOf(GroupPeriodKind.WEEK) }
    var targetCustomStart by remember(activeGroupId, currentUserId) { mutableStateOf(LocalDate.now()) }
    var targetCustomEnd by remember(activeGroupId, currentUserId) { mutableStateOf(LocalDate.now().plusDays(6)) }
    var showTargetStartPicker by remember(activeGroupId, currentUserId) { mutableStateOf(false) }
    var showTargetEndPicker by remember(activeGroupId, currentUserId) { mutableStateOf(false) }
    var showMainCustomDialog by remember(activeGroupId, currentUserId) { mutableStateOf(false) }
    var mainCustomAmountText by remember(activeGroupId, currentUserId) { mutableStateOf("") }
    var mainCustomIsReduce by remember(activeGroupId, currentUserId) { mutableStateOf(false) }
    var copiedFeedbackTick by remember(activeGroupId, currentUserId) { mutableIntStateOf(0) }
    var showCopiedBanner by remember(activeGroupId, currentUserId) { mutableStateOf(false) }
    // Owner order (Round 21): tapping the code copies the
    // full invite LINK, verified published first — the
    // verify/publish runs async, so the tap launches it.
    val copyInviteScope = rememberCoroutineScope()

    LaunchedEffect(copiedFeedbackTick) {
        if (copiedFeedbackTick > 0) {
            showCopiedBanner = true
            delay(2000L)
            showCopiedBanner = false
        }
    }

    // Round 40 Area B: one bounded display name
    // (80 + ellipsis) for the header and every
    // dialog below — a corrupt mega name never
    // renders/speaks whole. Raw group.name stays
    // the identity for actions; the rename seed
    // is bounded separately so saving heals it.
    // Hoisted out of the Box below: the dialogs
    // compose after it, outside its scope.
    val displayGroupName =
        boundedNameForDisplay(group?.name, "Group")

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground()

        if (group == null ||
            group.members.none { it.userId == currentUserId }
        ) {
            // Round 24 Area B P3: absence is judged on the
            // fresh roster too — a removed viewer / auth
            // switch with the group still composed from a
            // stale list auto-backs like a deleted group,
            // instead of rendering the roster + retained
            // period histories to a non-member.
            var didAutoReturn by remember(group?.id, currentUserId) {
                mutableStateOf(false)
            }
            androidx.compose.runtime.LaunchedEffect(group?.id, currentUserId) {
                // R3-P2-34: grace delay — a transient null (hub/server
                // refresh rewrite) must not kick the user out of the detail
                // screen. Only auto-back if the group stays absent; a
                // reappearing group cancels this effect. Genuinely deleted
                // groups still pop after the delay.
                delay(1500L)
                if (!didAutoReturn) {
                    didAutoReturn = true
                    onBack()
                }
            }
            // Loading placeholder while the group is momentarily absent.
            // Round 25 Area A F3: the status banner renders
            // here too — this branch used to show only the
            // spinner while AppNavigation consumed the
            // status from the route alone, so it was never
            // shown anywhere (no banner, no snackbar on
            // leaving). Sticky banner above the spinner.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp)
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                if (!statusMessage.isNullOrBlank()) {
                    GroupStatusBanner(
                        statusMessage = statusMessage,
                        statusMessageGeneration =
                            statusMessageGeneration,
                        testTag = "group_detail_status_banner",
                        onClearStatusMessage =
                            onClearStatusMessage
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        color = AppThemeColors.palette.onCard
                    )
                }
            }
            return@Box
        }

        val todayKey = currentDate.toString()
        val isOwner = group.isOwner(currentUserId)
        // Round 41 Area B F1: exact-or-bounded code
        // for the chip text + TalkBack below; the
        // copy action still prepares / rechecks the
        // raw exact code (full-link contract).
        val displayInviteCode =
            GroupLogic.boundedInviteCodeForDisplay(group.inviteCode)
        val rankedMembers = remember(group, todayKey) { group.rankedMembers(todayKey) }
        // Round 38 Area B F5: capped compose — the
        // detail column eagerly composed every ranked
        // member row (rules allow 10,000). Compose the
        // first page, grow on "Show more"; normal
        // groups under the page size render exactly
        // as before.
        var visibleMemberCount by remember(group.id) {
            mutableStateOf(GROUP_DETAIL_MEMBER_PAGE_SIZE)
        }
        val visibleRankedMembers =
            rankedMembers.take(visibleMemberCount)
        val ownerIds = remember(group) { group.effectiveOwnerUserIds() }
        // Fix 154 (Round 10 L2-P2-2): Fix 142's banner shows the failure
        // once, but the screen then kept showing the optimistic owner
        // count with no hint the change never reached the cloud — until
        // a later refresh flipped it back with no explanation. While an
        // owner change is pending sync, the count is labelled pending
        // below. Recomputed whenever the group or the status message
        // changes (the failure banner is the recomposition trigger after
        // a failed tap; a reload recomputes it after a successful sync).
        val ownerSyncPending = remember(group, statusMessage) {
            GroupRepository.isOwnerSyncPending(context, group.id)
        }
        val ownersFull = ownerIds.size >= MAX_GROUP_OWNERS
        val celebrations = remember(group, currentUserId, currentDate) {
            GroupLogic.computeCelebrations(group, currentUserId, currentDate)
        }

        // Fix 324 Item 6 (G2): the period is the group's TARGET period
        // (Week → ISO week; Month → calendar month; Custom → the
        // stored range) — one source of truth for the section and the
        // ranking rows.
        val (periodStart, periodEnd, periodLabel) = remember(group, currentDate) {
            targetPeriodRange(group, currentDate)
        }
        // Fix 326 Item 4: the group period total is no longer shown
        // anywhere (the section's bar, % and status line all use the
        // all-time total) — only the per-member period counts are kept.
        val (_, periodPerMember) = remember(group, periodHistories, periodStart, periodEnd) {
            periodTotals(periodHistories, group.members.map { it.userId }, periodStart, periodEnd)
        }
        // Fix 320: instant this-week counts from the synced members[]
        // weekly counts — the ranking rows render immediately from
        // them and refine when histories arrive, instead of waiting
        // behind a full-card spinner.
        val currentWeekKey = remember(currentDate) { GroupLogic.currentIsoWeekKey(currentDate) }
        val instantWeekPerMember = remember(group, currentWeekKey) {
            group.members.associate { it.userId to it.effectiveWeeklyCount(currentWeekKey) }
        }
        // Fix 320: one member's count for this period; null while the
        // histories are still loading (Month / Custom) so a 0 is never
        // shown for unloaded data. This week always has the instant
        // members[] value.
        fun memberPeriodCount(userId: String): Long? = memberPeriodCountForDisplay(
            groupType = group.type,
            periodKind = group.targetPeriodKind,
            historiesLoading = periodHistoriesLoading,
            hasHistory = userId in periodHistories,
            periodCount = periodPerMember[userId],
            instantWeeklyCount = instantWeekPerMember[userId] ?: 0L
        )
        val weeklyTarget = group.weeklyTargetCount

        // Round 25 Area A F3: header + status banner are
        // STICKY above the scrolling content (see
        // GroupStatusBanner) — actions far below (leave /
        // delete / owner changes) report in view, not in
        // a banner scrolled off the top.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .align(Alignment.TopCenter)
                .padding(horizontal = 24.dp)
                .padding(top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("group_detail_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = palette.onCanvas
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayGroupName,
                        style = MaterialTheme.typography.headlineSmall,
                        color = palette.onCanvas,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = boundedNameForDisplay(
                            group.effectiveZikrName, "Durood"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCanvasSubtext,
                        modifier = Modifier.testTag("group_detail_zikr_label")
                    )
                }
                if (isOwner) {
                    IconButton(
                        onClick = {
                            // Bounded seed (Area A edit
                            // pattern): a corrupt mega
                            // name edits/saves bounded,
                            // healing the row on save.
                            renameInput = boundedNameForDisplay(
                                group.name, ""
                            )
                            showRenameDialog = true
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("group_edit_name_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = "Rename group",
                            tint = palette.onCanvas,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = !isRefreshing,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("group_detail_refresh_button")
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            color = palette.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "Refresh group",
                            tint = palette.onCanvas,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            // Fix 142 (Round 9 L2-P1-2): status banner on the detail
            // screen, same style as the hub — group sync failures and
            // owner-change results are visible here, where the actions
            // happen. Tap dismisses. Round 25 F3: sticky
            // (above the scroll column opened next).
            if (!statusMessage.isNullOrBlank()) {
                GroupStatusBanner(
                    statusMessage = statusMessage,
                    statusMessageGeneration =
                        statusMessageGeneration,
                    testTag = "group_detail_status_banner",
                    onClearStatusMessage = onClearStatusMessage
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
            // Group Total + Member Count Card
            Surface(
                color = palette.cardSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "GROUP TOTAL",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.onCardSubtext
                        )
                        Surface(
                            color = palette.accent,
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text(
                                text = formatGroupMemberCount(group.memberCount),
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.onAccent,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                                    .testTag("group_member_count")
                            )
                        }
                    }

                    Text(
                        text = formatNumber(group.effectiveGroupTotal),
                        style = MaterialTheme.typography.displayMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.testTag("group_total_value")
                    )

                    // Fix 324 Item 6 (G2): the bar and the % share one
                    // basis — the all-time total against the CURRENT
                    // target amount (the weekly target when set, else
                    // the lifetime target as before). The owner example:
                    // 11 / 115,000 = 0.01%.
                    // Same basis as the hub card (effectiveTargetCount):
                    // all-time total against the current target amount.
                    val targetFraction = group.targetProgressFraction
                    val targetPercent = String.format(Locale.US, "%.2f%%", targetFraction * 100f)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .background(palette.track, RoundedCornerShape(999.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(
                                    targetFraction.coerceAtLeast(
                                        if (group.effectiveGroupTotal > 0L) 0.02f else 0f
                                    )
                                )
                                .fillMaxHeight()
                                .background(palette.accent, RoundedCornerShape(999.dp))
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Fix 324 Item 6 (G2): the target line — "{Type}
                        // target {amount} ({%})". Tapping it (OWNER ONLY)
                        // opens the target dialog at that spot; non-owners
                        // see plain text and the tap does nothing.
                        val targetKindLabel =
                            periodTargetKindLabel(group.targetPeriodKind)
                        val targetRangeSuffix = if (group.targetPeriodKind == GroupPeriodKind.CUSTOM && weeklyTarget != null) {
                            val shortFmt = DateTimeFormatter.ofPattern("d MMM", Locale.US)
                            " · ${periodStart.format(shortFmt)} – ${periodEnd.format(shortFmt)}"
                        } else {
                            ""
                        }
                        val targetLineText = if (group.type != GroupType.MAIN_DUROOD) {
                            // Custom-zikr groups have no weekly target —
                            // the lifetime target line, as before.
                            "Target: ${formatNumber(group.targetCount)} (${group.progressPercentFormatted})"
                        } else if (weeklyTarget != null && weeklyTarget > 0L) {
                            "$targetKindLabel target ${formatNumber(weeklyTarget)}$targetRangeSuffix ($targetPercent)"
                        } else {
                            // Round 32 Area B F3: no-target
                            // label follows the period kind
                            // (was always "weekly").
                            noPeriodTargetLabel(
                                group.targetPeriodKind, isOwner
                            )
                        }
                        Text(
                            text = targetLineText,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.onCardSubtext,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                                .then(
                                    if (isOwner && group.type == GroupType.MAIN_DUROOD) {
                                        Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable(
                                                role = Role.Button,
                                                onClickLabel = "Change target"
                                            ) {
                                                targetInput = weeklyTarget?.toString() ?: ""
                                                targetPeriodKind = group.targetPeriodKind
                                                targetCustomStart = runCatching { LocalDate.parse(group.targetPeriodStartDateKey) }.getOrNull()
                                                    ?: LocalDate.now()
                                                targetCustomEnd = runCatching { LocalDate.parse(group.targetPeriodEndDateKey) }.getOrNull()
                                                    ?: LocalDate.now().plusDays(6)
                                                showTargetDialog = true
                                            }
                                    } else {
                                        Modifier
                                    }
                                )
                                .testTag("group_target_text")
                        )
                        if (isOwner && group.type == GroupType.MAIN_DUROOD) {
                            Icon(
                                imageVector = Icons.Outlined.Edit,
                                contentDescription = null,
                                tint = palette.onCardSubtext,
                                modifier = Modifier
                                    .size(14.dp)
                                    .padding(end = 8.dp)
                                    .testTag("group_target_edit_icon")
                            )
                        }
                        Surface(
                            color = palette.subtleSurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, palette.hairline, RoundedCornerShape(8.dp))
                                .minimumInteractiveComponentSize()
                                .clickable(
                                    role = Role.Button,
                                    onClickLabel = "Copy invite link"
                                ) {
                                    val tappedGroup = group
                                    copyInviteScope.launch {
                                        val prepared = GroupRepository
                                            .prepareInviteLinkCopy(
                                                context,
                                                tappedGroup,
                                                currentUserId
                                            )
                                        // Round 25 Area B P3:
                                        // prepare→clipboard gap —
                                        // re-judge membership +
                                        // exact code synchronously
                                        // at the clipboard write; a
                                        // removal/switch/rotation
                                        // since prepare copies
                                        // nothing. Full link only,
                                        // as before.
                                        val finalOutcome =
                                            if (prepared.outcome ==
                                                CopyInviteLinkOutcome.Ready
                                            ) {
                                                GroupRepository
                                                    .preparedInviteLinkCopyStillValid(
                                                        context,
                                                        tappedGroup.id,
                                                        currentUserId,
                                                        prepared.inviteCode
                                                    )
                                            } else {
                                                prepared.outcome
                                            }
                                        when (finalOutcome) {
                                            CopyInviteLinkOutcome.Ready -> {
                                                if (copyInviteLinkToClipboard(
                                                        context,
                                                        prepared.inviteCode
                                                    )
                                                ) {
                                                    copiedFeedbackTick++
                                                } else {
                                                    Toast.makeText(
                                                        context,
                                                        "Could not copy the invite link. Please try again.",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                }
                                            }
                                            CopyInviteLinkOutcome.NotReady ->
                                                Toast.makeText(
                                                    context,
                                                    "Invite link is not ready yet. Please reconnect and try again.",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            CopyInviteLinkOutcome.BlockedCollision ->
                                                Toast.makeText(
                                                    context,
                                                    "This invite link could not be copied. Please try again after reconnecting.",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            CopyInviteLinkOutcome.BlockedInvalidCode ->
                                                Toast.makeText(
                                                    context,
                                                    "This group's invite link is not valid yet. Please try again after reconnecting.",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            CopyInviteLinkOutcome.BlockedNotMember ->
                                                Toast.makeText(
                                                    context,
                                                    "You are no longer a member of this group.",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            CopyInviteLinkOutcome.AlreadyBusy ->
                                                Toast.makeText(
                                                    context,
                                                    "Please wait a moment and try again.",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                        }
                                    }
                                }
                                .semantics {
                                    contentDescription = "Invite link $displayInviteCode, tap to copy invite link"
                                }
                                .testTag("group_invite_code_label")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    // Round 43 Area B F4: the
                                    // chip names what the tap
                                    // copies — the invite LINK
                                    // (code stays visible) —
                                    // never "Code:", which
                                    // promised a bare code.
                                    text = inviteLinkChipLabel(
                                        displayInviteCode
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.onCard,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Icon(
                                    imageVector = Icons.Outlined.ContentCopy,
                                    contentDescription = null,
                                    tint = palette.onCard,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }

                    // Fix 326 Item 4: the status line shares the bar
                    // + % basis — the ALL-TIME total against the
                    // target amount (owner's example: 11 / 115,000 =
                    // 0.01%). The old line used the current-period
                    // total, so the card showed 0.03% next to
                    // "114,950 to go" — two bases in one card.
                    // Round 18 Area B P3-6: MAIN_DUROOD only, like
                    // the target line above and effectiveTargetCount
                    // — a custom-zikr group carrying a stale weekly
                    // target showed the lifetime "Target:" line and
                    // a contradictory weekly "to go" line together.
                    if (group.type == GroupType.MAIN_DUROOD &&
                        weeklyTarget != null && weeklyTarget > 0L
                    ) {
                        Text(
                            text = if (group.effectiveGroupTotal >= weeklyTarget) {
                                "Target complete"
                            } else {
                                "${formatNumber(weeklyTarget - group.effectiveGroupTotal)} to go"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.onCardSubtext,
                            modifier = Modifier.testTag("group_target_status_text")
                        )
                    }

                    Text(
                        text = "Counts added or reduced here update only this group and your contribution inside it — separate from your personal Durood, global totals, and badges.",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext
                    )
                }
            }

            // Fix 324 Item 6 (G2): the Group history button lives
            // directly below the GROUP TOTAL section, bigger — the
            // WEEKLY TARGET & PERIODS card (chips, THIS WEEK block,
            // second bar/line, PREVIOUS WEEKS, custom pickers, Change
            // button) is removed; the target now lives on the section
            // above. MAIN_DUROOD only — custom-zikr groups have no
            // daily history to sum.
            if (group.type == GroupType.MAIN_DUROOD) {
                WhiteBorderPillButton(
                    text = "Group history",
                    onClick = { group?.let { onOpenGroupHistory(it.id) } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .testTag("group_history_button")
                )

                if (periodHistoriesError != null) {
                    Text(
                        text = periodHistoriesError,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext
                    )
                    BlackPillButton(
                        text = "Retry",
                        onClick = onRetryPeriodHistories,
                        modifier = Modifier.testTag("group_period_retry_button")
                    )
                }
                // Round 43 Area B F2: truthful partial
                // note (periodDeferredNote) — the old
                // "top members" claim was false under
                // join-order budget allocation.
                periodDeferredNote(
                    periodHistoriesDeferredCount
                )?.let { deferredNote ->
                    Text(
                        text = deferredNote,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext,
                        modifier = Modifier.testTag(
                            "group_period_deferred_note"
                        )
                    )
                }
            }

            // P1-5: Share invite — link + code message via the
            // (previously dead) launchMergedWhatsAppInvite. Shown for
            // every group type; anyone holding the link/code can join.
            val shareScope = rememberCoroutineScope()
            // Round 9 Area B Share P3: busy state is the
            // repository's (survives leaving/re-entering; the
            // publish itself runs in the repository scope).
            val shareBusyGroupIds by GroupRepository
                .shareInviteBusyGroupIds.collectAsStateWithLifecycle()
            val shareInviteBusy = group.id in shareBusyGroupIds
            WhiteBorderPillButton(
                text = if (shareInviteBusy) "Sharing..." else "Share invite",
                enabled = !shareInviteBusy,
                onClick = {
                    if (shareInviteBusy) return@WhiteBorderPillButton
                    shareScope.launch {
                        // Round 3 Area B P3-12: warn when the
                        // invite lookup could not be published
                        // — the shared link may not resolve yet
                        // (it retries on refresh). The share
                        // still goes out. Round 9 Share P2: a
                        // known code collision BLOCKS the share
                        // (the code belongs to another group).
                        when (GroupRepository
                            .launchMergedWhatsAppInvite(context, group, currentUserId)) {
                            ShareInviteOutcome.Unpublished ->
                                Toast.makeText(
                                    context,
                                    "Invite link may not work yet — it will sync automatically. Share again after reconnecting if it does not open.",
                                    Toast.LENGTH_LONG
                                ).show()
                            ShareInviteOutcome.BlockedCollision ->
                                Toast.makeText(
                                    context,
                                    "This invite code could not be shared. Please try again after reconnecting.",
                                    Toast.LENGTH_LONG
                                ).show()
                            ShareInviteOutcome.BlockedInvalidCode ->
                                Toast.makeText(
                                    context,
                                    "This group's invite code is not valid yet. Please try again after reconnecting.",
                                    Toast.LENGTH_LONG
                                ).show()
                            ShareInviteOutcome.BlockedNotMember ->
                                Toast.makeText(
                                    context,
                                    "You are no longer a member of this group.",
                                    Toast.LENGTH_LONG
                                ).show()
                            // Round 25: neither WhatsApp
                            // nor the chooser launched —
                            // say so honestly instead of
                            // silent nothing.
                            ShareInviteOutcome.LaunchFailed ->
                                Toast.makeText(
                                    context,
                                    "Could not open sharing. Please try again.",
                                    Toast.LENGTH_LONG
                                ).show()
                            ShareInviteOutcome.Published,
                            ShareInviteOutcome.AlreadySharing -> Unit
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .testTag("group_share_invite_button")
            )

            // Fix 323 Item C (owner order 9 Dec 2026): "+ Custom" and
            // the Floating button sit side by side, equal halves — like
            // Home's Open Counter / Custom buttons. Not stacked.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BlackPillButton(
                    text = "+ Custom",
                    onClick = {
                        mainCustomIsReduce = false
                        mainCustomAmountText = ""
                        showMainCustomDialog = true
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("group_main_custom_button")
                )

                val groupFloatingEnabled = isFloatingButtonEnabled ?: floatingState.isGroupRunning(group.id)
                GroupFloatingButtonToggleRow(
                    groupName = group.name,
                    isEnabled = groupFloatingEnabled,
                    onToggle = {
                        if (onToggleFloatingButton != null) {
                            onToggleFloatingButton(group)
                        } else {
                            FloatingCounterManager.toggleGroupFloatingButton(context, group)
                        }
                    },
                    compact = true,
                    modifier = Modifier.weight(1f)
                )
            }

            // Fix 323 (owner order 9 Dec 2026, Q1): the two weekly ranking
            // cards are removed everywhere — computeCelebrations no longer
            // generates them. Only a target-complete notice may still show
            // here (and in the app-open popup).
            if (celebrations.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("group_celebrations_section"),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "CELEBRATIONS & REPORTS",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCanvasSubtext
                    )
                    celebrations.forEach { notice ->
                        GroupCelebrationCard(notice = notice)
                    }
                }
            }

            // Ranked Member Growth List (Name + Today + Lifetime Total, most-read first)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("group_leaderboard_list"),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "MEMBER RANKING (MOST READ FIRST)",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCanvasSubtext
                )
                Text(
                    text = "Owners: ${ownerIds.size}/$MAX_GROUP_OWNERS",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCanvasSubtext
                )
                // Fix 154 (Round 10 L2-P2-2): explicit pending state —
                // the count above is the saved-on-this-phone list until
                // this line disappears, so it is never again mistaken
                // for the cloud truth.
                if (ownerSyncPending) {
                    Text(
                        text = "Owner change saved on this phone — will sync when the connection allows.",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCanvasSubtext,
                        modifier = Modifier.testTag("group_owner_sync_pending_note")
                    )
                }
                Surface(
                    color = palette.cardSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        visibleRankedMembers.forEachIndexed { index, member ->
                            val memberIsOwner = member.userId in ownerIds
                            GroupMemberLeaderboardRow(
                                rank = index + 1,
                                member = member,
                                todayKey = todayKey,
                                isSelf = member.userId == currentUserId,
                                isOwner = memberIsOwner,
                                // Fix 313: tap a member to open their Durood
                                // history. Custom-zikr groups have no daily
                                // history, so their rows stay non-tappable.
                                onHistoryClick = if (group != null && group.type == GroupType.MAIN_DUROOD) {
                                    { onOpenMemberHistory(group.id, member.userId) }
                                } else null,
                                // Fix 320: this period's count for the
                                // member — the group's TARGET period now
                                // (see memberPeriodCount above).
                                periodCount = memberPeriodCount(member.userId),
                                periodLabel = periodLabel
                            )
                            // Multi-owner: owners manage owners from the
                            // member list. Kept outside the merged-semantics
                            // leaderboard row so the action stays its own tap
                            // target instead of making the whole row tappable.
                            // Fix 244: owners can also remove a member from
                            // the group (never themselves — Fix 320: an
                            // owner cannot remove or leave himself).
                            // Round 9 Area B P3: a sole owner is
                            // never offered "Remove owner" on
                            // their own row (it can only fail —
                            // a group must keep an owner).
                            val showRemoveMemberAction =
                                member.userId != currentUserId
                            val showOwnerAction =
                                (memberIsOwner && ownerIds.size > 1) ||
                                    (!memberIsOwner && !ownersFull)
                            if (isOwner && (showRemoveMemberAction || showOwnerAction)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = 16.dp, bottom = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End)
                                ) {
                                    // Fix 142 (Round 9 L2-P1-2): while this
                                    // member's owner change is in flight the
                                    // row shows a busy label and takes no
                                    // tap — the old plain Text + clickable
                                    // gave no feedback at all.
                                    val ownerActionBusy = ownerActionBusyUserId == member.userId
                                    if (showRemoveMemberAction) {
                                        Text(
                                            text = if (ownerActionBusy) "Saving…" else "Remove member",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (ownerActionBusy) palette.onCanvasSubtext else palette.accent,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable(enabled = !ownerActionBusy) {
                                                    pendingRemoveMember = PendingMemberRemoval(
                                                        memberUserId = member.userId,
                                                        displayName = member.displayName
                                                    )
                                                }
                                                .testTag("group_remove_member_${boundedIdForTag(member.userId)}")
                                        )
                                    }
                                    if (showOwnerAction) {
                                        Text(
                                            text = if (ownerActionBusy) "Saving…" else if (memberIsOwner) "Remove owner" else "Make owner",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (ownerActionBusy) palette.onCanvasSubtext else palette.accent,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable(enabled = !ownerActionBusy) {
                                                    // Fix 155 (Round 10
                                                    // L2-P3-1): no direct
                                                    // promote/demote — ask
                                                    // first, so one accidental
                                                    // tap cannot change owners.
                                                    pendingOwnerAction = PendingOwnerAction(
                                                        memberUserId = member.userId,
                                                        displayName = member.displayName,
                                                        isRemove = memberIsOwner
                                                    )
                                                }
                                                // Round 41 Area B F1
                                                // (audit): bounded id
                                                // tag, like the
                                                // remove-member tag
                                                // above — a corrupt
                                                // mega uid rode this
                                                // semantics tag whole.
                                                .testTag(if (memberIsOwner) "group_remove_owner_${boundedIdForTag(member.userId)}" else "group_make_owner_${boundedIdForTag(member.userId)}")
                                        )
                                    }
                                }
                            }
                            if (index < visibleRankedMembers.lastIndex) {
                                HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                            }
                        }
                    }
                }
                if (visibleRankedMembers.size < rankedMembers.size) {
                    WhiteBorderPillButton(
                        text = "Show more members " +
                            "(${rankedMembers.size - visibleRankedMembers.size} more)",
                        onClick = {
                            visibleMemberCount +=
                                GROUP_DETAIL_MEMBER_PAGE_SIZE
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("group_show_more_members_button")
                    )
                }
            }

            // Round 20 Area B P1: removed members cannot
            // rejoin until an owner clears the revocation
            // list — the re-invite escape, owner only.
            if (isOwner && group.removedUserIds.isNotEmpty()) {
                WhiteBorderPillButton(
                    text = "Allow removed members to rejoin",
                    onClick = {
                        // Round 30 Area B F2: bind the actor
                        // at tap and recheck after the await
                        // before the toast — a sign-out/switch
                        // during it must not post this
                        // account's result over the next
                        // session (adjust-status pattern).
                        val actorUserId = currentUserId
                        val groupId = group.id
                        shareScope.launch {
                            val cleared = GroupRepository
                                .clearRemovedMembers(
                                    context, actorUserId, groupId
                                )
                            val message = clearRemovedToastMessage(
                                cleared = cleared,
                                actorStillCurrent = GroupRepository
                                    .actorStillSignedIn(actorUserId)
                            )
                            if (message != null) {
                                Toast.makeText(
                                    context,
                                    message,
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("group_clear_removed_button")
                )
            }

            WhiteBorderPillButton(
                text = "Leave Group",
                onClick = { showLeaveConfirm = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("group_leave_button")
            )

            if (isOwner) {
                BlackPillButton(
                    text = "Delete Group",
                    onClick = { showDeleteConfirm = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("group_delete_button")
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            }
        }

        AnimatedVisibility(
            visible = showCopiedBanner,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(180)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 24.dp, vertical = 18.dp)
        ) {
            Box(
                modifier = Modifier
                    .shadow(4.dp, RoundedCornerShape(999.dp))
                    .background(palette.accent, RoundedCornerShape(999.dp))
                    .testTag("group_invite_copied_pill")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Check,
                        contentDescription = null,
                        tint = palette.onAccent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Invite link copied",
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.onAccent,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }

    if (showLeaveConfirm && group != null) {
        AlertDialog(
            onDismissRequest = { showLeaveConfirm = false },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                .testTag("group_leave_confirm_dialog"),
            title = {
                Text(
                    text = "Leave $displayGroupName?",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_leave_dialog_title")
                )
            },
            text = {
                Text(
                    // Fix 322 Step 12 + Round 6 Area B P3: an
                    // owner cannot leave directly, and making
                    // someone else an owner alone does not change
                    // that — another owner must remove them as
                    // owner first. Say exactly that, and offer
                    // no Leave button that only fails.
                    if (group.isOwner(currentUserId)) {
                        if (group.effectiveOwnerUserIds().size > 1) {
                            "You are an owner, so you cannot leave directly. Ask another owner to remove you as owner first, then leave."
                        } else {
                            "You are the only owner, so you cannot leave directly. Make another member an owner and ask them to remove you as owner, or delete the group."
                        }
                    } else {
                        "Leaving frees a group slot (up to ${GroupLogic.MAX_GROUPS_PER_USER} groups). You can rejoin later with the invite code."
                    },
                    color = palette.onCardSubtext
                )
            },
            confirmButton = {
                if (group.isOwner(currentUserId)) {
                    TextButton(
                        onClick = { showLeaveConfirm = false },
                        modifier = Modifier.testTag("group_leave_owner_ok_button")
                    ) {
                        Text("OK", color = palette.accent, fontWeight = FontWeight.Bold)
                    }
                } else {
                    TextButton(
                        onClick = {
                            showLeaveConfirm = false
                            onLeaveGroup(group.id)
                        },
                        modifier = Modifier.testTag("group_leave_confirm_button")
                    ) {
                        Text("Leave", color = palette.accent, fontWeight = FontWeight.Bold)
                    }
                }
            },
            dismissButton = {
                if (!group.isOwner(currentUserId)) {
                    TextButton(
                        onClick = { showLeaveConfirm = false },
                        modifier = Modifier.testTag("group_leave_cancel_button")
                    ) {
                        Text("Cancel", color = palette.onCardSubtext)
                    }
                }
            }
        )
    }

    // Fix 155 (Round 10 L2-P3-1): confirm before promoting or demoting
    // an owner — one accidental tap used to change owners with no undo
    // signal. Same AlertDialog pattern as the leave confirmation.
    if (pendingOwnerAction != null && group != null) {
        val action = pendingOwnerAction!!
        AlertDialog(
            onDismissRequest = { pendingOwnerAction = null },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                .testTag("group_owner_confirm_dialog"),
            title = {
                Text(
                    text = if (action.isRemove) "Remove ${boundedNameForDisplay(action.displayName, "Friend")} as owner?" else "Make ${boundedNameForDisplay(action.displayName, "Friend")} an owner?",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_owner_dialog_title")
                )
            },
            text = {
                Text(
                    if (action.isRemove) "${boundedNameForDisplay(action.displayName, "Friend")} will stay a member of $displayGroupName but will no longer be able to manage owners." else "${boundedNameForDisplay(action.displayName, "Friend")} will be able to manage owners of $displayGroupName (up to $MAX_GROUP_OWNERS owners).",
                    color = palette.onCardSubtext
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingOwnerAction = null
                        if (action.isRemove) {
                            onRemoveGroupOwner(group.id, action.memberUserId, action.displayName)
                        } else {
                            onAddGroupOwner(group.id, action.memberUserId, action.displayName)
                        }
                    },
                    modifier = Modifier.testTag("group_owner_confirm_button")
                ) {
                    Text(if (action.isRemove) "Remove owner" else "Make owner", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingOwnerAction = null },
                    modifier = Modifier.testTag("group_owner_cancel_button")
                ) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
            }
        )
    }

    // Fix 244: confirm before removing a member — the member leaves the
    // group and all their group data is deleted from the cloud, with no
    // undo. Same AlertDialog pattern as the owner confirmation.
    if (pendingRemoveMember != null && group != null) {
        val removal = pendingRemoveMember!!
        AlertDialog(
            onDismissRequest = { pendingRemoveMember = null },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                .testTag("group_remove_member_dialog"),
            title = {
                Text(
                    text = "Remove ${boundedNameForDisplay(removal.displayName, "Friend")} from $displayGroupName?",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_remove_member_dialog_title")
                )
            },
            text = {
                Text(
                    "${boundedNameForDisplay(removal.displayName, "Friend")} will leave the group and all their group data will be deleted from the cloud. This cannot be undone.",
                    color = palette.onCardSubtext
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRemoveMember = null
                        onRemoveGroupMember(group.id, removal.memberUserId, removal.displayName)
                    },
                    modifier = Modifier.testTag("group_remove_member_confirm_button")
                ) {
                    Text("Remove", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingRemoveMember = null },
                    modifier = Modifier.testTag("group_remove_member_cancel_button")
                ) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
            }
        )
    }

    if (showMainCustomDialog && group != null) {
        val parsedAmount = GroupLogic.parseDigitInput(mainCustomAmountText) ?: 0L
        val canSubmitMainCustom = parsedAmount > 0L
        AlertDialog(
            onDismissRequest = { showMainCustomDialog = false },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                .testTag("group_main_custom_dialog"),
            title = {
                Text(
                    text = if (mainCustomIsReduce) "Reduce Group Count" else "Add to $displayGroupName",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_main_custom_dialog_title")
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = !mainCustomIsReduce,
                            onClick = { mainCustomIsReduce = false },
                            label = { Text("Add") },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = palette.cardSurface,
                                labelColor = palette.onCard,
                                selectedContainerColor = palette.accent,
                                selectedLabelColor = palette.onAccent
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = !mainCustomIsReduce,
                                borderColor = palette.hairline,
                                selectedBorderColor = palette.accent
                            ),
                            modifier = Modifier.testTag("group_main_mode_add")
                        )
                        FilterChip(
                            selected = mainCustomIsReduce,
                            onClick = { mainCustomIsReduce = true },
                            label = { Text("Reduce") },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = palette.cardSurface,
                                labelColor = palette.onCard,
                                selectedContainerColor = palette.accent,
                                selectedLabelColor = palette.onAccent
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = mainCustomIsReduce,
                                borderColor = palette.hairline,
                                selectedBorderColor = palette.accent
                            ),
                            modifier = Modifier.testTag("group_main_mode_reduce")
                        )
                    }
                    OutlinedTextField(
                        value = mainCustomAmountText,
                        onValueChange = { input ->
                            // Round 37 Area B (Area A F2
                            // residual): judge the RAW paste
                            // against the growth cap BEFORE
                            // normalizing — normalize copied/
                            // scanned a mega-paste whole even
                            // though only 7 digits can land.
                            // In-cap semantics unchanged
                            // (normalize is length-preserving,
                            // so raw > 7 was already refused).
                            if (!acceptCappedInput(
                                    input, mainCustomAmountText,
                                    MAX_NUMERIC_INPUT_RAW_CHARS
                                )
                            ) {
                                return@OutlinedTextField
                            }
                            // Round 17 P3-9: Arabic/Urdu digits
                            // normalize to ASCII on entry.
                            // Round 60 Area A F4:
                            // shared integer judge.
                            GroupLogic.integerInputOrNull(
                                input, 7,
                                refuseOverMax = true
                            )?.let {
                                mainCustomAmountText = it
                            }
                        },
                        label = { Text("Amount") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("group_main_custom_input")
                    )
                    Text(
                        text = if (mainCustomIsReduce) {
                            "Lowers only today's count in this group (never below 0). Personal Durood is untouched."
                        } else {
                            "Adds straight to this group's total and your group contribution only."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCardSubtext
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = canSubmitMainCustom,
                    onClick = {
                        if (parsedAmount > 0L) {
                            val signedDelta = if (mainCustomIsReduce) -parsedAmount else parsedAmount
                            if (group.type == GroupType.CUSTOM_ZIKR) {
                                onIncrementCustomZikr(group.id, signedDelta)
                            } else {
                                onAdjustMainGroupCount(group.id, signedDelta)
                            }
                        }
                        mainCustomAmountText = ""
                        showMainCustomDialog = false
                    },
                    modifier = Modifier.testTag("group_main_custom_confirm")
                ) {
                    Text(
                        text = if (mainCustomIsReduce) "Reduce" else "Add",
                        color = if (canSubmitMainCustom) palette.accent else palette.onCardSubtext,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        mainCustomAmountText = ""
                        showMainCustomDialog = false
                    },
                    modifier = Modifier.testTag("group_main_custom_cancel")
                ) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
            }
        )
    }

    if (showRenameDialog && group != null) {
        // Round 56 Area A F1: cleaned rename judge —
        // invisible-only cannot save, error shown.
        val trimmedRename =
            boundedCleanedNameOrNull(renameInput, 60)
                .orEmpty()
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                .testTag("group_rename_dialog"),
            title = {
                Text(
                    text = "Rename Group",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_rename_dialog_title")
                )
            },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    // Round 57 Area A F2: cleaned-length
                    // judge (acceptNameInput) — the old
                    // truncate(60) cut BEFORE the strip,
                    // so 61 RLOs + "Noor" kept only RLOs
                    // and Noor was lost.
                    onValueChange = {
                        if (acceptNameInput(it, renameInput, 60)) {
                            renameInput = it
                        }
                    },
                    label = { Text("Group Name") },
                    isError = renameInput.isNotBlank() &&
                        trimmedRename.isEmpty(),
                    supportingText = if (
                        renameInput.isNotBlank() &&
                        trimmedRename.isEmpty()
                    ) {
                        { Text("Enter a group name.") }
                    } else {
                        null
                    },
                    singleLine = true,
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("group_rename_input")
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRenameDialog = false
                        onRenameGroup(group.id, trimmedRename)
                    },
                    enabled = trimmedRename.isNotEmpty(),
                    modifier = Modifier.testTag("group_rename_confirm_button")
                ) {
                    Text(
                        "Save",
                        color = if (trimmedRename.isNotEmpty()) palette.accent else palette.onCardSubtext,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showRenameDialog = false },
                    modifier = Modifier.testTag("group_rename_cancel_button")
                ) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
            }
        )
    }

    // Fix 314: set / remove the weekly target (owner only).
    // Fix 324 Item 6 (G2): the dialog now sets the target's TYPE +
    // amount together (same form as group creation, G1) — the type
    // chips + amount + custom range. The target line on the section
    // above opens it; only owners ever see that line as tappable.
    if (showTargetDialog && group != null) {
        val parsedTarget = GroupLogic.parseDigitInput(
            targetInput.filter { it.isDigit() }
        ) ?: 0L
        val canSave = parsedTarget in 1L..100_000_000L &&
            (targetPeriodKind != GroupPeriodKind.CUSTOM || !targetCustomStart.isAfter(targetCustomEnd))
        AlertDialog(
            onDismissRequest = { showTargetDialog = false },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                .testTag("group_weekly_target_dialog"),
            title = {
                Text(
                    text = "Set Target",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_weekly_target_dialog_title")
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = when (targetPeriodKind) {
                            GroupPeriodKind.WEEK -> "The target repeats every week. The week runs Monday to Sunday."
                            GroupPeriodKind.MONTH -> "The target repeats every calendar month."
                            GroupPeriodKind.CUSTOM -> "The target covers the dates you pick."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCardSubtext
                    )
                    TargetPeriodForm(
                        selectedKind = targetPeriodKind,
                        onKindChange = { targetPeriodKind = it },
                        amountInput = targetInput,
                        onAmountChange = { targetInput = it },
                        amountLabel = "Target amount (e.g. 100,000)",
                        amountTestTag = "group_weekly_target_input",
                        periodTestTagPrefix = "group_weekly_target_period",
                        customStart = targetCustomStart,
                        customEnd = targetCustomEnd,
                        onStartClick = { showTargetStartPicker = true },
                        onEndClick = { showTargetEndPicker = true },
                        startTestTag = "group_weekly_target_custom_start_button",
                        endTestTag = "group_weekly_target_custom_end_button"
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showTargetDialog = false
                        onSetWeeklyTarget(
                            group.id,
                            parsedTarget,
                            targetPeriodKind,
                            if (targetPeriodKind == GroupPeriodKind.CUSTOM) targetCustomStart.toString() else "",
                            if (targetPeriodKind == GroupPeriodKind.CUSTOM) targetCustomEnd.toString() else ""
                        )
                    },
                    enabled = canSave,
                    modifier = Modifier.testTag("group_weekly_target_save_button")
                ) {
                    Text(
                        "Save",
                        color = if (canSave) palette.accent else palette.onCardSubtext,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    // group is smart-cast non-null here (the dialog only
                    // opens when group != null); weeklyTarget is Box-scoped
                    // and NOT visible at this level.
                    if (group.weeklyTargetCount != null) {
                        TextButton(
                            onClick = {
                                showTargetDialog = false
                                onSetWeeklyTarget(group.id, null, null, "", "")
                            },
                            modifier = Modifier.testTag("group_weekly_target_remove_button")
                        ) {
                            Text("Remove target", color = palette.accent)
                        }
                    }
                    TextButton(
                        onClick = { showTargetDialog = false },
                        modifier = Modifier.testTag("group_weekly_target_cancel_button")
                    ) {
                        Text("Cancel", color = palette.onCardSubtext)
                    }
                }
            }
        )
    }

    // Fix 324 Item 6 (G2): the custom TARGET range allows FUTURE dates
    // (a target looks forward), unlike the history picker.
    if (showTargetStartPicker) {
        GroupPeriodDatePicker(
            initialDate = targetCustomStart,
            onDateSelected = { targetCustomStart = it; showTargetStartPicker = false },
            onDismiss = { showTargetStartPicker = false },
            allowFuture = true
        )
    }
    if (showTargetEndPicker) {
        GroupPeriodDatePicker(
            initialDate = targetCustomEnd,
            onDateSelected = { targetCustomEnd = it; showTargetEndPicker = false },
            onDismiss = { showTargetEndPicker = false },
            allowFuture = true
        )
    }

    if (showDeleteConfirm && group != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                .testTag("group_delete_confirm_dialog"),
            title = {
                Text(
                    text = "Delete $displayGroupName?",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_delete_dialog_title")
                )
            },
            text = {
                Text(
                    "Deleting removes this group permanently for all members. Members' personal Durood totals will never be touched.",
                    color = palette.onCardSubtext
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteGroup(group.id)
                    },
                    modifier = Modifier.testTag("group_delete_confirm_button")
                ) {
                    Text("Delete", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeleteConfirm = false },
                    modifier = Modifier.testTag("group_delete_cancel_button")
                ) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
            }
        )
    }
}

@Composable
internal fun GroupFloatingButtonToggleRow(
    groupName: String,
    isEnabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    // Fix 323 Item C: compact half-width form (used when the row sits
    // beside "+ Custom"). No icon, no subtitle — title "Floating" +
    // the ON/OFF pill only. Full "Floating button" does not fit next
    // to the pill at half width; it would ellipsize. Toggle stays
    // functional exactly as in the full form.
    compact: Boolean = false
) {
    val palette = AppThemeColors.palette
    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            .clickable(role = Role.Switch, onClick = onToggle)
            .semantics {
                contentDescription = "Floating button for ${boundedNameForDisplay(groupName, "Group")}"
                stateDescription = if (isEnabled) "On" else "Off"
            }
            .testTag("group_floating_button_row")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .minimumInteractiveComponentSize()
                .padding(horizontal = if (compact) 12.dp else 18.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (compact) {
                Text(
                    text = "Floating",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(palette.accent)
                    ) {
                        SmallOneCroreLogoGlyph(modifier = Modifier.size(20.dp))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Floating button",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.onCard,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "Count for this group over any app",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.onCardSubtext
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))
            }

            // Round 25 Area A F1: visual only, like Home
            // (Round 24 F3) — the row above is the one
            // labeled Role.Switch node. This pill carried
            // its own unlabeled clickable + testTag, so
            // TalkBack/keyboard landed on a second,
            // nameless toggle inside the switch. No
            // clickable and no testTag here; tests drive
            // the row tag.
            Surface(
                color = if (isEnabled) palette.accent else palette.cardSurface,
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier.border(
                    width = 1.dp,
                    color = if (isEnabled) palette.accent else palette.hairline,
                    shape = RoundedCornerShape(999.dp)
                )
            ) {
                Text(
                    text = if (isEnabled) "ON" else "OFF",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isEnabled) palette.onAccent else palette.onCard,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun GroupMemberLeaderboardRow(
    rank: Int,
    member: GroupMemberProgress,
    todayKey: String,
    isSelf: Boolean,
    isOwner: Boolean = false,
    // Fix 313: non-null = the row opens this member's Durood history.
    onHistoryClick: (() -> Unit)? = null,
    // Fix 314: this period's count (null = not loaded yet, no line).
    periodCount: Long? = null,
    periodLabel: String = "This week"
) {
    val palette = AppThemeColors.palette
    val todayVal = member.effectiveTodayCount(todayKey)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .then(if (onHistoryClick != null) Modifier.clickable { onHistoryClick() } else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag("group_member_row_${boundedIdForTag(member.userId)}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(32.dp)
                .background(if (rank <= 3) palette.accent else palette.subtleSurface, CircleShape)
                .border(1.dp, if (rank <= 3) palette.accent else palette.hairline, CircleShape)
        ) {
            Text(
                text = "#$rank",
                style = MaterialTheme.typography.labelSmall,
                color = if (rank <= 3) palette.onAccent else palette.onCard,
                fontWeight = FontWeight.Bold
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = boundedNameForDisplay(member.displayName, "Friend") + if (isSelf) " (You)" else "",
                style = MaterialTheme.typography.bodyMedium,
                color = palette.onCard,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "Today: ${formatNumber(todayVal)}",
                style = MaterialTheme.typography.labelMedium,
                color = palette.onCardSubtext
            )
            // Fix 314: this period's count for the member.
            if (periodCount != null) {
                Text(
                    text = "$periodLabel: ${formatNumber(periodCount)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCardSubtext
                )
            }
            if (isOwner) {
                Text(
                    text = "Owner",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accent,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = formatNumber(member.lifetimeTotalCount),
                style = MaterialTheme.typography.titleSmall,
                color = palette.onCard,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "total",
                style = MaterialTheme.typography.labelSmall,
                color = palette.onCardSubtext
            )
        }

        // Fix 313: the chevron marks the row as tappable — it opens the
        // member's Durood history. Non-tappable rows (custom-zikr groups)
        // show no chevron.
        if (onHistoryClick != null) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = "View history",
                tint = palette.onCardSubtext,
                modifier = Modifier.testTag("group_member_history_${boundedIdForTag(member.userId)}")
            )
        }
    }
}

@Composable
private fun GroupCelebrationCard(notice: GroupCelebrationNotice) {
    val palette = AppThemeColors.palette
    val isPrivate = notice.type == GroupCelebrationType.WEEKLY_TOP_3_PRIVATE
    Surface(
        color = if (isPrivate) palette.accent else palette.subtleSurface,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.strongBorder, RoundedCornerShape(14.dp))
            .testTag("group_celebration_card_${notice.type.wireValue}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Outlined.EmojiEvents,
                contentDescription = null,
                tint = if (isPrivate) palette.onAccent else palette.onCard,
                modifier = Modifier.size(22.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = notice.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (isPrivate) palette.onAccent else palette.onCard,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = notice.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isPrivate) palette.onAccent.copy(alpha = 0.88f) else palette.onCard
                )
            }
        }
    }
}

// Fix 324 Item 6 (G2): the target type + amount + custom-range inputs,
// shared by the create dialog (G1) and the change-target dialog — one
// form, so the two can never drift apart. Each caller renders its own
// section header above it.
@Composable
private fun TargetPeriodForm(
    selectedKind: GroupPeriodKind,
    onKindChange: (GroupPeriodKind) -> Unit,
    amountInput: String,
    onAmountChange: (String) -> Unit,
    amountLabel: String,
    amountTestTag: String,
    periodTestTagPrefix: String,
    customStart: LocalDate,
    customEnd: LocalDate,
    onStartClick: () -> Unit,
    onEndClick: () -> Unit,
    startTestTag: String,
    endTestTag: String
) {
    val palette = AppThemeColors.palette
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            GroupPeriodKind.entries.forEach { kind ->
                val kindLabel = when (kind) {
                    GroupPeriodKind.WEEK -> "Weekly"
                    GroupPeriodKind.MONTH -> "Monthly"
                    GroupPeriodKind.CUSTOM -> "Custom"
                }
                FilterChip(
                    selected = selectedKind == kind,
                    onClick = { onKindChange(kind) },
                    label = { Text(kindLabel) },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = palette.cardSurface,
                        labelColor = palette.onCard,
                        selectedContainerColor = palette.accent,
                        selectedLabelColor = palette.onAccent
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selectedKind == kind,
                        borderColor = palette.hairline,
                        selectedBorderColor = palette.accent
                    ),
                    modifier = Modifier.testTag("${periodTestTagPrefix}_${kind.name.lowercase(Locale.US)}")
                )
            }
        }
        OutlinedTextField(
            value = amountInput,
            onValueChange = { input ->
                // Round 37 Area B (Area A F2 residual):
                // raw growth cap before normalize (see
                // the main-custom amount field).
                if (!acceptCappedInput(
                        input, amountInput,
                        MAX_NUMERIC_INPUT_RAW_CHARS
                    )
                ) {
                    return@OutlinedTextField
                }
                // Round 60 Area A F4: shared
                // integer judge.
                GroupLogic.integerInputOrNull(
                    input, 9,
                    refuseOverMax = true
                )?.let { onAmountChange(it) }
            },
            label = { Text(amountLabel) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            colors = appOutlinedTextFieldColors(),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(amountTestTag)
        )
        if (selectedKind == GroupPeriodKind.CUSTOM) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                WhiteBorderPillButton(
                    text = "Start: ${customStart.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))}",
                    onClick = onStartClick,
                    modifier = Modifier
                        .weight(1f)
                        .testTag(startTestTag)
                )
                WhiteBorderPillButton(
                    text = "End: ${customEnd.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))}",
                    onClick = onEndClick,
                    modifier = Modifier
                        .weight(1f)
                        .testTag(endTestTag)
                )
            }
        }
    }
}

@Composable
fun CreateGroupDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, type: GroupType, zikrName: String?, targetCount: Long, weeklyTargetCount: Long?, targetPeriodKind: GroupPeriodKind, targetPeriodStartDateKey: String, targetPeriodEndDateKey: String) -> Unit
) {
    val palette = AppThemeColors.palette
    var name by remember { mutableStateOf("") }
    var selectedType by remember { mutableStateOf(GroupType.MAIN_DUROOD) }
    var zikrName by remember { mutableStateOf("") }
    var targetInput by remember { mutableStateOf(GroupLogic.DEFAULT_UNIFIED_GROUP_TARGET.toString()) }
    // Fix 324 Item 5 (G1): the weekly target is mandatory at creation
    // (MAIN_DUROOD only) — type + amount, with a start..end range for
    // Custom. The amount starts EMPTY so a group cannot be created
    // without choosing it; the type defaults to Weekly.
    var selectedPeriodKind by remember { mutableStateOf(GroupPeriodKind.WEEK) }
    var weeklyTargetInput by remember { mutableStateOf("") }
    var customStart by remember { mutableStateOf(LocalDate.now()) }
    var customEnd by remember { mutableStateOf(LocalDate.now().plusDays(6)) }
    var showStartPicker by remember { mutableStateOf(false) }
    var showEndPicker by remember { mutableStateOf(false) }

    val parsedTarget = GroupLogic.parseDigitInput(targetInput) ?: 0L
    val parsedWeeklyTarget = GroupLogic.parseDigitInput(weeklyTargetInput) ?: 0L
    // Round 10 Area B P3-7: targets above 100,000,000 BLOCK
    // here exactly as in the change-target dialog — the old
    // create path silently coerced them down to 100,000,000.
    val weeklyValid = selectedType == GroupType.CUSTOM_ZIKR ||
        (parsedWeeklyTarget in 1L..100_000_000L &&
            (selectedPeriodKind != GroupPeriodKind.CUSTOM || !customStart.isAfter(customEnd)))
    // Round 56 Area A F1: judge the CLEANED names —
    // invisible-only group/zikr names cannot submit
    // (error shown below, input kept).
    val cleanGroupName = boundedCleanedNameOrNull(name, 60)
        .orEmpty()
    val cleanZikrName = boundedCleanedNameOrNull(zikrName, 60)
        .orEmpty()
    val canSubmit = cleanGroupName.isNotEmpty() &&
        parsedTarget in 1L..100_000_000L &&
        (selectedType == GroupType.MAIN_DUROOD || cleanZikrName.isNotEmpty()) &&
        weeklyValid

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
            .testTag("create_group_dialog"),
        title = {
            Text(
                text = "Create Group",
                style = MaterialTheme.typography.titleMedium,
                color = palette.onCard,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("create_group_dialog_title")
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    // Round 57 Area A F2: cleaned-length
                    // judge, never truncate-before-strip
                    // (61 RLOs + "Noor" keeps Noor).
                    onValueChange = {
                        if (acceptNameInput(it, name, 60)) {
                            name = it
                        }
                    },
                    label = { Text("Group name") },
                    isError = name.isNotBlank() &&
                        cleanGroupName.isEmpty(),
                    supportingText = if (name.isNotBlank() &&
                        cleanGroupName.isEmpty()
                    ) {
                        { Text("Enter a group name.") }
                    } else {
                        null
                    },
                    singleLine = true,
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("create_group_name_input")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = selectedType == GroupType.MAIN_DUROOD,
                        onClick = { selectedType = GroupType.MAIN_DUROOD },
                        label = { Text("For Durood") },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = palette.cardSurface,
                            labelColor = palette.onCard,
                            selectedContainerColor = palette.accent,
                            selectedLabelColor = palette.onAccent
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = selectedType == GroupType.MAIN_DUROOD,
                            borderColor = palette.hairline,
                            selectedBorderColor = palette.accent
                        ),
                        modifier = Modifier.testTag("create_group_type_main")
                    )
                    FilterChip(
                        selected = selectedType == GroupType.CUSTOM_ZIKR,
                        onClick = { selectedType = GroupType.CUSTOM_ZIKR },
                        label = { Text("Other Zikr") },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = palette.cardSurface,
                            labelColor = palette.onCard,
                            selectedContainerColor = palette.accent,
                            selectedLabelColor = palette.onAccent
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = selectedType == GroupType.CUSTOM_ZIKR,
                            borderColor = palette.hairline,
                            selectedBorderColor = palette.accent
                        ),
                        modifier = Modifier.testTag("create_group_type_zikr")
                    )
                }

                Text(
                    text = "TARGET",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCardSubtext
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        Triple("50K", "50000", "create_group_target_50k"),
                        Triple("1L", "100000", "create_group_target_1l"),
                        Triple("10L", "1000000", "create_group_target_10l")
                    ).forEach { (label, value, tag) ->
                        FilterChip(
                            selected = targetInput == value,
                            onClick = { targetInput = value },
                            label = { Text(label) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = palette.cardSurface,
                                labelColor = palette.onCard,
                                selectedContainerColor = palette.accent,
                                selectedLabelColor = palette.onAccent
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = targetInput == value,
                                borderColor = palette.hairline,
                                selectedBorderColor = palette.accent
                            ),
                            modifier = Modifier.testTag(tag)
                        )
                    }
                }
                OutlinedTextField(
                    value = targetInput,
                    onValueChange = { input ->
                        // Round 37 Area B (Area A F2
                        // residual): raw growth cap before
                        // normalize (see the main-custom
                        // amount field).
                        if (!acceptCappedInput(
                                input, targetInput,
                                MAX_NUMERIC_INPUT_RAW_CHARS
                            )
                        ) {
                            return@OutlinedTextField
                        }
                        // Round 60 Area A F4:
                        // shared integer judge.
                        GroupLogic.integerInputOrNull(
                            input, 9,
                            refuseOverMax = true
                        )?.let { targetInput = it }
                    },
                    label = { Text("Group target") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("create_group_target_input")
                )

                // Fix 324 Item 5 (G1): WEEKLY TARGET — mandatory for
                // Durood groups (the dialog cannot submit without an
                // amount). Custom-zikr groups keep the lifetime
                // target only, so this section is hidden for them.
                if (selectedType == GroupType.MAIN_DUROOD) {
                    Text(
                        text = periodTargetHeading(selectedPeriodKind),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCardSubtext
                    )
                    TargetPeriodForm(
                        selectedKind = selectedPeriodKind,
                        onKindChange = { selectedPeriodKind = it },
                        amountInput = weeklyTargetInput,
                        onAmountChange = { weeklyTargetInput = it },
                        amountLabel = periodTargetAmountLabel(
                            selectedPeriodKind
                        ),
                        amountTestTag = "create_group_weekly_target_input",
                        periodTestTagPrefix = "create_group_period",
                        customStart = customStart,
                        customEnd = customEnd,
                        onStartClick = { showStartPicker = true },
                        onEndClick = { showEndPicker = true },
                        startTestTag = "create_group_custom_start_button",
                        endTestTag = "create_group_custom_end_button"
                    )
                }

                if (parsedTarget > 100_000_000L ||
                    (selectedType == GroupType.MAIN_DUROOD &&
                        parsedWeeklyTarget > 100_000_000L)
                ) {
                    Text(
                        text = "Target cannot be more than 100,000,000.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCardSubtext,
                        modifier = Modifier.testTag("create_group_target_too_big")
                    )
                }

                if (selectedType == GroupType.CUSTOM_ZIKR) {
                    OutlinedTextField(
                        value = zikrName,
                        // Round 57 Area A F2: cleaned-length
                        // judge, never truncate-before-strip.
                        onValueChange = {
                            if (acceptNameInput(it, zikrName, 60)) {
                                zikrName = it
                            }
                        },
                        label = { Text("Zikr name (e.g. سُبْحَانَ اللَّهِ)") },
                        isError = zikrName.isNotBlank() &&
                            cleanZikrName.isEmpty(),
                        supportingText = if (
                            zikrName.isNotBlank() &&
                            cleanZikrName.isEmpty()
                        ) {
                            { Text("Enter the zikr name.") }
                        } else {
                            null
                        },
                        singleLine = true,
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("create_group_zikr_name_input")
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSubmit,
                onClick = {
                    // P3-7: canSubmit already bounds both
                    // targets to 1..100,000,000 — no silent
                    // coercion of what the user typed.
                    val target = parsedTarget
                    val weeklyTarget = if (selectedType == GroupType.MAIN_DUROOD) {
                        parsedWeeklyTarget
                    } else {
                        null
                    }
                    onCreate(
                        cleanGroupName,
                        selectedType,
                        if (selectedType == GroupType.CUSTOM_ZIKR) cleanZikrName else null,
                        target,
                        weeklyTarget,
                        selectedPeriodKind,
                        if (selectedPeriodKind == GroupPeriodKind.CUSTOM) customStart.toString() else "",
                        if (selectedPeriodKind == GroupPeriodKind.CUSTOM) customEnd.toString() else ""
                    )
                },
                modifier = Modifier.testTag("create_group_submit_button")
            ) {
                Text(
                    "Create",
                    color = if (canSubmit) palette.accent else palette.onCardSubtext,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("create_group_cancel_button")
            ) {
                Text("Cancel", color = palette.onCardSubtext)
            }
        }
    )

    // Fix 324 Item 5 (G1): the custom target range allows FUTURE
    // dates (a target looks forward), unlike the history picker.
    if (showStartPicker) {
        GroupPeriodDatePicker(
            initialDate = customStart,
            onDateSelected = { customStart = it; showStartPicker = false },
            onDismiss = { showStartPicker = false },
            allowFuture = true
        )
    }
    if (showEndPicker) {
        GroupPeriodDatePicker(
            initialDate = customEnd,
            onDateSelected = { customEnd = it; showEndPicker = false },
            onDismiss = { showEndPicker = false },
            allowFuture = true
        )
    }
}

// Fix 314: a past-dates-only date picker for the custom period
// (same pattern as the announcement scheduler's picker: UTC-midnight
// millis, converted back in the device timezone).
// Fix 324 Item 6 (G2): shared by the create dialog, the target
// dialog and the history screen — package-visible, not private.
// allowFuture stays false by default (history); target ranges pass
// true (a target looks forward).
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupPeriodDatePicker(
    initialDate: LocalDate,
    onDateSelected: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
    // Fix 324 Item 5: the history picker is past-only; the custom
    // TARGET range looks forward, so it allows future dates.
    allowFuture: Boolean = false
) {
    val palette = AppThemeColors.palette
    val zoneId = java.time.ZoneId.systemDefault()
    val initialUtcMillis = remember(initialDate) {
        initialDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }
    val todayUtcMillis = remember {
        LocalDate.now(zoneId).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }
    val datePickerState = rememberDatePickerState(
        initialSelectedDateMillis = initialUtcMillis,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long): Boolean {
                return allowFuture || utcTimeMillis <= todayUtcMillis
            }
        }
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    datePickerState.selectedDateMillis?.let { millis ->
                        // P3: DatePicker millis are UTC midnight —
                        // converting in the local zone shifts the day
                        // for negative-offset zones. Read it in UTC.
                        onDateSelected(
                            Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                        )
                    }
                }
            ) {
                Text("OK", color = palette.accent, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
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
                selectedDayContainerColor = palette.accent,
                selectedDayContentColor = palette.onAccent,
                todayContentColor = palette.accent,
                todayDateBorderColor = palette.accent
            )
        )
    }
}

@Composable
fun GroupCelebrationPopupDialog(
    notice: GroupCelebrationNotice,
    onDismiss: () -> Unit
) {
    val palette = AppThemeColors.palette
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.scrim)
                .pointerInput(Unit) { detectTapGestures { onDismiss() } }
                .testTag("group_celebration_popup_dialog"),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                color = palette.cardSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .widthIn(max = 400.dp)
                    .fillMaxWidth()
                    .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                    .pointerInput(Unit) { detectTapGestures { } }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            color = palette.accent,
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text(
                                // Bounded BEFORE uppercase —
                                // uppercasing a corrupt mega
                                // name is unbounded work.
                                text = boundedNameForDisplay(
                                    notice.groupName, "Group"
                                ).uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.onAccent,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("group_celebration_popup_close")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Close group celebration",
                                tint = palette.onCard,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    Text(
                        text = notice.title,
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.onCard,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.testTag("group_celebration_popup_title")
                    )

                    Text(
                        text = notice.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCardSubtext
                    )

                    BlackPillButton(
                        text = "الْحَمْدُ لِلَّهِ",
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("group_celebration_popup_confirm")
                    )
                }
            }
        }
    }
}

/**
 * Round 43 Area B F4: visible copy-chip label. The
 * tap copies the FULL invite link (owner order),
 * so the chip says "Invite link" with the code
 * still visible for manual entry — the old
 * "Code: ABC123" promised a bare-code copy.
 * Pure for tests.
 */
internal fun inviteLinkChipLabel(displayCode: String): String =
    "Invite link · $displayCode"

/**
 * Owner order (Round 21): the copy tap copies the FULL
 * invite link, never the bare code. Only an EXACT stored
 * code (^[A-Z0-9]{6}$, the rules shape) builds a link —
 * a lowercase/padded/legacy code's normalized link can
 * be dead (invite publish compares exact), so it copies
 * nothing and the caller shows the honest message.
 * Publication itself is verified by
 * GroupRepository.prepareInviteLinkCopy before this runs.
 * Round 22 Area B P3: exact only, NO trim — the helper
 * used to trim a padded code into a link while this
 * contract (and the publish exact-compare) says a
 * padded stored code's normalized link can be dead.
 * The prepared code handed here is already exact, so
 * the owner full-link copy is unchanged.
 */
internal fun extractCopyableInviteLink(inviteCode: String): String? =
    inviteCode
        .takeIf { InviteLink.isExactInviteCode(it) }
        ?.let { InviteLink.buildInviteLink(it) }

/** Round 38 Area B F5: group-detail member page size. */
internal const val GROUP_DETAIL_MEMBER_PAGE_SIZE = 50

internal fun copyInviteLinkToClipboard(context: Context, inviteCode: String): Boolean {
    val link = extractCopyableInviteLink(inviteCode) ?: return false
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return false
    // Round 18 Area C (P3-8 twin): a throwing clipboard
    // reports failure instead of crashing / false success.
    return runCatching {
        clipboard.setPrimaryClip(
            ClipData.newPlainText("Group invite link", link)
        )
        true
    }.getOrDefault(false)
}
