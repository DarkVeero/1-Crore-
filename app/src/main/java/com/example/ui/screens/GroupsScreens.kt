package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.delay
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
import com.example.groups.MemberHistoryDoc
import com.example.groups.finishedIsoWeeks
import com.example.groups.finishedMonths
import com.example.groups.isoWeekRange
import com.example.groups.periodTotals
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.WhiteBorderPillButton
import com.example.ui.components.formatNumber
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.appOutlinedTextFieldColors
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun HomeMyGroupsCard(
    groups: List<GroupItem>,
    onOpenGroups: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = AppThemeColors.palette
    val leadGroup = groups.firstOrNull()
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
                            text = "${groups.size} / ${GroupLogic.MAX_GROUPS_PER_USER}",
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
                        val rest = if (groups.size > 1) " (+${groups.size - 1} more)" else ""
                        "${leadGroup.name}$rest · ${formatNumber(leadGroup.effectiveGroupTotal)} total"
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

@Composable
fun GroupsHubScreen(
    groups: List<GroupItem>,
    groupsLoaded: Boolean = false,
    statusMessage: String?,
    isJoiningGroup: Boolean = false,
    onClearStatusMessage: () -> Unit,
    onBack: () -> Unit,
    onOpenGroup: (String) -> Unit,
    onCreateGroup: (name: String, type: GroupType, zikrName: String?, targetCount: Long, weeklyTargetCount: Long?, targetPeriodKind: GroupPeriodKind, targetPeriodStartDateKey: String, targetPeriodEndDateKey: String) -> Unit,
    onJoinByCode: (String) -> Unit
) {
    BackHandler(onBack = onBack)
    val palette = AppThemeColors.palette

    var joinCodeInput by remember { mutableStateOf("") }
    var showCreateDialog by remember { mutableStateOf(false) }
    val atGroupLimit = groups.size >= GroupLogic.MAX_GROUPS_PER_USER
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
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .align(Alignment.TopCenter)
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .testTag("groups_list"),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            item {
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
                        text = "${groups.size} of ${GroupLogic.MAX_GROUPS_PER_USER} group slots used",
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
            }

            if (!statusMessage.isNullOrBlank()) {
                item {
                Surface(
                    color = palette.subtleSurface,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, palette.strongBorder, RoundedCornerShape(12.dp))
                        .clickable { onClearStatusMessage() }
                        .testTag("groups_status_banner")
                ) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCard,
                        modifier = Modifier.padding(14.dp)
                    )
                }
                }
            }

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
                            onValueChange = { joinCodeInput = it.uppercase().take(48) },
                            placeholder = { Text("Enter invite code") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                            colors = appOutlinedTextFieldColors(),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("groups_join_code_input")
                        )
                        BlackPillButton(
                            text = if (isJoiningGroup) "Joining..." else "Join",
                            enabled = GroupLogic.extractInviteCodeInput(joinCodeInput).length >= 4 &&
                                !atGroupLimit &&
                                !isJoiningGroup,
                            onClick = {
                                onJoinByCode(joinCodeInput)
                            },
                            modifier = Modifier.testTag("groups_join_button")
                        )
                    }
                    if (atGroupLimit) {
                        Text(
                            text = "You are in ${GroupLogic.MAX_GROUPS_PER_USER} groups (max). Open a group and tap Leave Group to free a slot.",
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
                enabled = !atGroupLimit,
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
    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("group_card_${group.id}")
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
                            text = group.effectiveZikrName,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (group.type == GroupType.MAIN_DUROOD) palette.onAccent else palette.onCard,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                .testTag("group_card_zikr_pill_${group.id}")
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = group.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "Open ${group.name}",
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
                            group.progressFraction.coerceAtLeast(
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
                    text = "${formatNumber(group.effectiveGroupTotal)} / ${formatNumber(group.targetCount)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "${formatGroupMemberCount(group.memberCount)} · Code ${group.inviteCode}",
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
    onClearStatusMessage: () -> Unit = {},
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
    periodHistories: Map<String, MemberHistoryDoc> = emptyMap(),
    periodHistoriesLoading: Boolean = false,
    periodHistoriesError: String? = null,
    onRetryPeriodHistories: () -> Unit = {},
    onSetWeeklyTarget: (groupId: String, target: Long?) -> Unit = { _, _ -> }
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val palette = AppThemeColors.palette
    val floatingState by FloatingCounterManager.state.collectAsStateWithLifecycle()

    val activeGroupId = group?.id
    androidx.compose.runtime.DisposableEffect(activeGroupId) {
        if (!activeGroupId.isNullOrBlank()) {
            onScreenOpen()
        }
        onDispose {
            if (!activeGroupId.isNullOrBlank()) {
                onScreenClose()
            }
        }
    }

    var showLeaveConfirm by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // Fix 155 (Round 10 L2-P3-1): the member whose Make/Remove owner tap
    // is awaiting confirmation (null when no dialog is open).
    var pendingOwnerAction by remember { mutableStateOf<PendingOwnerAction?>(null) }
    // Fix 244: the member whose removal an owner is confirming.
    var pendingRemoveMember by remember { mutableStateOf<PendingMemberRemoval?>(null) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameInput by remember { mutableStateOf("") }
    // Fix 314: weekly-target & period state (MAIN_DUROOD only). The
    // custom range defaults to the last 7 days including today.
    var selectedPeriod by remember { mutableStateOf(GroupPeriodKind.WEEK) }
    var customStart by remember(currentDate) { mutableStateOf(currentDate.minusDays(6)) }
    var customEnd by remember(currentDate) { mutableStateOf(currentDate) }
    var showTargetDialog by remember { mutableStateOf(false) }
    var targetInput by remember { mutableStateOf("") }
    var showStartPicker by remember { mutableStateOf(false) }
    var showEndPicker by remember { mutableStateOf(false) }
    var expandedFinishedPeriods by remember { mutableStateOf(setOf<String>()) }
    var showMainCustomDialog by remember { mutableStateOf(false) }
    var mainCustomAmountText by remember { mutableStateOf("") }
    var mainCustomIsReduce by remember { mutableStateOf(false) }
    var copiedFeedbackTick by remember { mutableIntStateOf(0) }
    var showCopiedBanner by remember { mutableStateOf(false) }

    LaunchedEffect(copiedFeedbackTick) {
        if (copiedFeedbackTick > 0) {
            showCopiedBanner = true
            delay(2000L)
            showCopiedBanner = false
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground()

        if (group == null) {
            var didAutoReturn by remember { mutableStateOf(false) }
            androidx.compose.runtime.LaunchedEffect(Unit) {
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
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = AppThemeColors.palette.onCard)
            }
            return@Box
        }

        val todayKey = currentDate.toString()
        val isOwner = group.isOwner(currentUserId)
        val rankedMembers = remember(group, todayKey) { group.rankedMembers(todayKey) }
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

        // Fix 314: period totals summed from every member's daily record
        // (self from the local group ledger, others from member_history).
        // One source of truth — Week / Month / Custom are just different
        // lenses.
        val (periodStart, periodEnd, periodLabel) = remember(selectedPeriod, customStart, customEnd, currentDate) {
            when (selectedPeriod) {
                GroupPeriodKind.WEEK -> {
                    val (start, end) = isoWeekRange(currentDate)
                    Triple(start, end, "This week")
                }
                GroupPeriodKind.MONTH -> {
                    val yearMonth = YearMonth.from(currentDate)
                    Triple(yearMonth.atDay(1), yearMonth.atEndOfMonth(), "This month")
                }
                GroupPeriodKind.CUSTOM -> {
                    val shortFmt = DateTimeFormatter.ofPattern("d MMM", Locale.US)
                    Triple(
                        customStart,
                        customEnd,
                        "Custom: ${customStart.format(shortFmt)} – ${customEnd.format(shortFmt)}"
                    )
                }
            }
        }
        val (periodGroupTotal, periodPerMember) = remember(group, periodHistories, periodStart, periodEnd) {
            periodTotals(periodHistories, group.members.map { it.userId }, periodStart, periodEnd)
        }
        // Fix 320: instant this-week total from the synced members[]
        // weekly counts — the card renders immediately from it and
        // refines when histories arrive, instead of waiting behind a
        // full-card spinner. Month / Custom have no members[] total,
        // so they keep the last-loaded histories total while loading.
        val currentWeekKey = remember(currentDate) { GroupLogic.currentIsoWeekKey(currentDate) }
        val instantWeekTotal = remember(group, currentWeekKey) {
            group.members.sumOf { it.effectiveWeeklyCount(currentWeekKey) }
        }
        val instantWeekPerMember = remember(group, currentWeekKey) {
            group.members.associate { it.userId to it.effectiveWeeklyCount(currentWeekKey) }
        }
        // Fix 322 Step 5: Month / Custom show "—" while the first load
        // is still in flight with no previous histories — the old code
        // showed a false 0 (periodGroupTotal starts at 0). Week always
        // has the instant members[] value, so it is never null.
        val displayPeriodTotal: Long? = when {
            !periodHistoriesLoading -> periodGroupTotal
            selectedPeriod == GroupPeriodKind.WEEK -> instantWeekTotal
            periodHistories.isNotEmpty() -> periodGroupTotal
            else -> null
        }
        // Fix 320: one member's count for this period; null while the
        // histories are still loading (Month / Custom) so a 0 is never
        // shown for unloaded data. This week always has the instant
        // members[] value.
        fun memberPeriodCount(userId: String): Long? = when {
            !periodHistoriesLoading -> periodPerMember[userId]
            selectedPeriod == GroupPeriodKind.WEEK -> instantWeekPerMember[userId]
            else -> null
        }
        val finishedPeriods = remember(group, periodHistories, currentDate, selectedPeriod) {
            when (selectedPeriod) {
                GroupPeriodKind.WEEK -> finishedIsoWeeks(periodHistories, currentDate)
                GroupPeriodKind.MONTH -> finishedMonths(periodHistories, currentDate)
                GroupPeriodKind.CUSTOM -> emptyList()
            }
        }
        val weeklyTarget = group.weeklyTargetCount

        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .align(Alignment.TopCenter)
                .verticalScroll(rememberScrollState())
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
                        text = group.name,
                        style = MaterialTheme.typography.headlineSmall,
                        color = palette.onCanvas,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = group.effectiveZikrName,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCanvasSubtext,
                        modifier = Modifier.testTag("group_detail_zikr_label")
                    )
                }
                if (isOwner) {
                    IconButton(
                        onClick = {
                            renameInput = group.name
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
            // happen. Tap dismisses.
            if (!statusMessage.isNullOrBlank()) {
                Surface(
                    color = palette.subtleSurface,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, palette.strongBorder, RoundedCornerShape(12.dp))
                        .clickable { onClearStatusMessage() }
                        .testTag("group_detail_status_banner")
                ) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCard,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }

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

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .background(palette.track, RoundedCornerShape(999.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(
                                    group.progressFraction.coerceAtLeast(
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
                        Text(
                            text = "Target: ${formatNumber(group.targetCount)} (${group.progressPercentFormatted})",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.onCardSubtext,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                                .testTag("group_target_text")
                        )
                        Surface(
                            color = palette.subtleSurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, palette.hairline, RoundedCornerShape(8.dp))
                                .minimumInteractiveComponentSize()
                                .clickable(
                                    role = Role.Button,
                                    onClickLabel = "Copy invite code"
                                ) {
                                    if (copyInviteCodeToClipboard(context, group.inviteCode)) {
                                        copiedFeedbackTick++
                                    }
                                }
                                .semantics {
                                    contentDescription = "Invite code ${group.inviteCode}, tap to copy"
                                }
                                .testTag("group_invite_code_label")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = "Code: ${group.inviteCode}",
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

                    Text(
                        text = "Counts added or reduced here update only this group and your contribution inside it — separate from your personal Durood, global totals, and badges.",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext
                    )
                }
            }

            // Fix 314: weekly target + Week / Month / Custom periods.
            // MAIN_DUROOD only — custom-zikr groups have no daily
            // history to sum. Same card style, spacing and header
            // components as the History screen, so it reads as one
            // family, not a bolt-on: 16.dp cards, 20.dp inner padding,
            // 12.dp inner rhythm, HistoryGroupHeader for every block.
            if (group.type == GroupType.MAIN_DUROOD) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("group_period_section"),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "WEEKLY TARGET & PERIODS",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCanvasSubtext
                    )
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
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                GroupPeriodKind.entries.forEach { kind ->
                                    val kindLabel = when (kind) {
                                        GroupPeriodKind.WEEK -> "Week"
                                        GroupPeriodKind.MONTH -> "Month"
                                        GroupPeriodKind.CUSTOM -> "Custom"
                                    }
                                    FilterChip(
                                        selected = selectedPeriod == kind,
                                        onClick = { selectedPeriod = kind },
                                        label = { Text(kindLabel) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = palette.accent,
                                            selectedLabelColor = palette.onAccent,
                                            containerColor = palette.subtleSurface,
                                            labelColor = palette.onCard
                                        ),
                                        border = FilterChipDefaults.filterChipBorder(
                                            enabled = true,
                                            selected = selectedPeriod == kind,
                                            borderColor = palette.hairline,
                                            selectedBorderColor = palette.accent
                                        ),
                                        modifier = Modifier.testTag("group_period_chip_${kind.name.lowercase(Locale.US)}")
                                    )
                                }
                            }

                            // Fix 320: the totals render immediately
                            // (members[] for this week, last-loaded totals
                            // otherwise) — loading is a small inline
                            // spinner, never a full-card replacement.
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = periodLabel.uppercase(Locale.US),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.onCardSubtext
                                )
                                if (periodHistoriesLoading) {
                                    CircularProgressIndicator(
                                        color = palette.onCard,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier
                                            .size(16.dp)
                                            .testTag("group_period_loading")
                                    )
                                }
                            }
                            Text(
                                text = displayPeriodTotal?.let { formatNumber(it) } ?: "—",
                                style = MaterialTheme.typography.displayMedium,
                                color = palette.onCard,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.testTag("group_period_total_value")
                            )

                            if (selectedPeriod == GroupPeriodKind.WEEK) {
                                if (weeklyTarget != null && weeklyTarget > 0L) {
                                    val fraction = ((displayPeriodTotal ?: 0L).toDouble() / weeklyTarget.toDouble())
                                        .toFloat().coerceIn(0f, 1f)
                                    val percent = String.format(Locale.US, "%.2f%%", fraction * 100f)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(6.dp)
                                            .background(palette.track, RoundedCornerShape(999.dp))
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(
                                                    fraction.coerceAtLeast(if ((displayPeriodTotal ?: 0L) > 0L) 0.02f else 0f)
                                                )
                                                .fillMaxHeight()
                                                .background(palette.accent, RoundedCornerShape(999.dp))
                                        )
                                    }
                                    Text(
                                        text = if ((displayPeriodTotal ?: 0L) >= weeklyTarget) {
                                            "Target: ${formatNumber(weeklyTarget)} ($percent) — Target complete"
                                        } else {
                                            "Target: ${formatNumber(weeklyTarget)} ($percent) — ${formatNumber(weeklyTarget - (displayPeriodTotal ?: 0L))} to go"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.onCardSubtext,
                                        modifier = Modifier.testTag("group_period_target_text")
                                    )
                                } else {
                                    Text(
                                        text = "No weekly target set yet.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.onCardSubtext
                                    )
                                }
                            }

                            if (selectedPeriod == GroupPeriodKind.CUSTOM) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    WhiteBorderPillButton(
                                        text = "Start: ${customStart.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))}",
                                        onClick = { showStartPicker = true },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("group_period_custom_start_button")
                                    )
                                    WhiteBorderPillButton(
                                        text = "End: ${customEnd.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))}",
                                        onClick = { showEndPicker = true },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("group_period_custom_end_button")
                                    )
                                }
                            }

                            if (isOwner) {
                                TextButton(
                                    onClick = {
                                        targetInput = weeklyTarget?.toString() ?: ""
                                        showTargetDialog = true
                                    },
                                    modifier = Modifier.testTag("group_set_weekly_target_button")
                                ) {
                                    Text(
                                        text = if (weeklyTarget == null) "Set weekly target" else "Change weekly target",
                                        color = palette.accent,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }

                            // Fix 321 (owner order 9 Dec 2026): GROUP
                            // history — combined totals + per-member
                            // blocks. The per-member history is the
                            // ranking rows below; there is no separate
                            // "Members' history" list.
                            WhiteBorderPillButton(
                                text = "Group history",
                                onClick = { group?.let { onOpenGroupHistory(it.id) } },
                                modifier = Modifier
                                    .fillMaxWidth()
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
                        }
                    }

                    if (finishedPeriods.isNotEmpty()) {
                        Text(
                            text = if (selectedPeriod == GroupPeriodKind.WEEK) "PREVIOUS WEEKS" else "PREVIOUS MONTHS",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.onCanvasSubtext
                        )
                        Surface(
                            color = palette.cardSurface,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                finishedPeriods.forEach { period ->
                                    val expanded = period.label in expandedFinishedPeriods
                                    val status = if (selectedPeriod == GroupPeriodKind.WEEK && weeklyTarget != null && weeklyTarget > 0L) {
                                        if (period.total >= weeklyTarget) "Target complete"
                                        else "${formatNumber(weeklyTarget - period.total)} short of target"
                                    } else {
                                        ""
                                    }
                                    HistoryGroupHeader(
                                        title = period.label,
                                        subtitle = period.sublabel + if (status.isNotEmpty()) " · $status" else "",
                                        total = period.total,
                                        expanded = expanded,
                                        onClick = {
                                            expandedFinishedPeriods =
                                                if (expanded) expandedFinishedPeriods - period.label
                                                else expandedFinishedPeriods + period.label
                                        }
                                    )
                                    if (expanded) {
                                        period.days.forEach { (date, count) ->
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = formatDateLabel(date.toString(), currentDate),
                                                    style = MaterialTheme.typography.titleMedium,
                                                    color = palette.onCard,
                                                    fontWeight = FontWeight.Medium
                                                )
                                                Text(
                                                    text = formatNumber(count),
                                                    style = MaterialTheme.typography.titleLarge,
                                                    color = palette.onCard,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                    HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                                }
                            }
                        }
                    }
                }
            }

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
                        rankedMembers.forEachIndexed { index, member ->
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
                                // member (Week / Month / Custom) — see
                                // memberPeriodCount above.
                                periodCount = memberPeriodCount(member.userId),
                                periodLabel = when (selectedPeriod) {
                                    GroupPeriodKind.WEEK -> "This week"
                                    GroupPeriodKind.MONTH -> "This month"
                                    GroupPeriodKind.CUSTOM -> "Custom"
                                }
                            )
                            // Multi-owner: owners manage owners from the
                            // member list. Kept outside the merged-semantics
                            // leaderboard row so the action stays its own tap
                            // target instead of making the whole row tappable.
                            // Fix 244: owners can also remove a member from
                            // the group (never themselves — Fix 320: an
                            // owner cannot remove or leave himself).
                            if (isOwner && ((memberIsOwner || !ownersFull) || member.userId != currentUserId)) {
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
                                    if (member.userId != currentUserId) {
                                        Text(
                                            text = if (ownerActionBusy) "Saving…" else "Remove member",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (ownerActionBusy) palette.onCanvasSubtext else palette.accent,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
                                                .clickable(enabled = !ownerActionBusy) {
                                                    pendingRemoveMember = PendingMemberRemoval(
                                                        memberUserId = member.userId,
                                                        displayName = member.displayName
                                                    )
                                                }
                                                .testTag("group_remove_member_${member.userId}")
                                        )
                                    }
                                    if (memberIsOwner || !ownersFull) {
                                        Text(
                                            text = if (ownerActionBusy) "Saving…" else if (memberIsOwner) "Remove owner" else "Make owner",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (ownerActionBusy) palette.onCanvasSubtext else palette.accent,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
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
                                                .testTag(if (memberIsOwner) "group_remove_owner_${member.userId}" else "group_make_owner_${member.userId}")
                                        )
                                    }
                                }
                            }
                            if (index < rankedMembers.lastIndex) {
                                HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                            }
                        }
                    }
                }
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
                        text = "Copied",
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
                    text = "Leave ${group.name}?",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_leave_dialog_title")
                )
            },
            text = {
                Text(
                    // Fix 322 Step 12: an owner tapping Leave used to
                    // find out only from the failure after tapping —
                    // owners cannot leave directly. Say so up front,
                    // in the same words as the failure itself.
                    // (isOwner lives in the detail Box scope above, so
                    // the check is recomputed here from the dialog's
                    // own non-null group.)
                    "Leaving frees a group slot (up to ${GroupLogic.MAX_GROUPS_PER_USER} groups). You can rejoin later with the invite code." +
                        if (group.isOwner(currentUserId)) " You are an owner — owners cannot leave directly. Make someone else an owner first, or delete the group." else "",
                    color = palette.onCardSubtext
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showLeaveConfirm = false
                        onLeaveGroup(group.id)
                    },
                    modifier = Modifier.testTag("group_leave_confirm_button")
                ) {
                    Text("Leave", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showLeaveConfirm = false },
                    modifier = Modifier.testTag("group_leave_cancel_button")
                ) {
                    Text("Cancel", color = palette.onCardSubtext)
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
                    text = if (action.isRemove) "Remove ${action.displayName} as owner?" else "Make ${action.displayName} an owner?",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_owner_dialog_title")
                )
            },
            text = {
                Text(
                    if (action.isRemove) "${action.displayName} will stay a member of ${group.name} but will no longer be able to manage owners." else "${action.displayName} will be able to manage owners of ${group.name} (up to $MAX_GROUP_OWNERS owners).",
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
                    text = "Remove ${removal.displayName} from ${group.name}?",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_remove_member_dialog_title")
                )
            },
            text = {
                Text(
                    "${removal.displayName} will leave the group and all their group data will be deleted from the cloud. This cannot be undone.",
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
        val parsedAmount = mainCustomAmountText.toLongOrNull() ?: 0L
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
                    text = if (mainCustomIsReduce) "Reduce Group Count" else "Add to ${group.name}",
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
                            if (input.all { it.isDigit() } && input.length <= 7) {
                                mainCustomAmountText = input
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
                            "Lowers only your count in this group (never below 0). Personal Durood is untouched."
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
        val trimmedRename = renameInput.trim()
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
                    onValueChange = { renameInput = it.take(60) },
                    label = { Text("Group Name") },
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

    // Fix 314: set / remove the weekly target (owner only). The target
    // repeats every week; the week always runs Monday–Sunday.
    if (showTargetDialog && group != null) {
        val parsedTarget = targetInput.filter { it.isDigit() }.toLongOrNull() ?: 0L
        val canSave = parsedTarget in 1L..100_000_000L
        AlertDialog(
            onDismissRequest = { showTargetDialog = false },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                .testTag("group_weekly_target_dialog"),
            title = {
                Text(
                    text = "Set Weekly Target",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("group_weekly_target_dialog_title")
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "The target repeats every week. The week runs Monday to Sunday.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCardSubtext
                    )
                    OutlinedTextField(
                        value = targetInput,
                        onValueChange = { targetInput = it.filter { ch -> ch.isDigit() }.take(9) },
                        label = { Text("Weekly target (e.g. 100,000)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("group_weekly_target_input")
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showTargetDialog = false
                        onSetWeeklyTarget(group.id, parsedTarget)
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
                                onSetWeeklyTarget(group.id, null)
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

    // Fix 314: custom period start / end pickers (past dates only).
    if (showStartPicker) {
        GroupPeriodDatePicker(
            initialDate = customStart,
            onDateSelected = { picked ->
                customStart = picked
                if (customEnd.isBefore(picked)) customEnd = picked
                showStartPicker = false
            },
            onDismiss = { showStartPicker = false }
        )
    }
    if (showEndPicker) {
        GroupPeriodDatePicker(
            initialDate = customEnd,
            onDateSelected = { picked ->
                customEnd = picked
                if (customStart.isAfter(picked)) customStart = picked
                showEndPicker = false
            },
            onDismiss = { showEndPicker = false }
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
                    text = "Delete ${group.name}?",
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
private fun GroupFloatingButtonToggleRow(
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
                contentDescription = "Floating button for $groupName"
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

            Surface(
                color = if (isEnabled) palette.accent else palette.cardSurface,
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .border(
                        width = 1.dp,
                        color = if (isEnabled) palette.accent else palette.hairline,
                        shape = RoundedCornerShape(999.dp)
                    )
                    .clickable(onClick = onToggle)
                    .testTag("group_floating_button_toggle")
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
            .testTag("group_member_row_${member.userId}"),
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
                text = if (isSelf) "${member.displayName} (You)" else member.displayName,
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
                modifier = Modifier.testTag("group_member_history_${member.userId}")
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

    val parsedTarget = targetInput.toLongOrNull() ?: 0L
    val parsedWeeklyTarget = weeklyTargetInput.toLongOrNull() ?: 0L
    val weeklyValid = selectedType == GroupType.CUSTOM_ZIKR ||
        (parsedWeeklyTarget > 0L && (selectedPeriodKind != GroupPeriodKind.CUSTOM || !customStart.isAfter(customEnd)))
    val canSubmit = name.trim().isNotEmpty() &&
        parsedTarget > 0L &&
        (selectedType == GroupType.MAIN_DUROOD || zikrName.trim().isNotEmpty()) &&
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
                    onValueChange = { name = it.take(60) },
                    label = { Text("Group name") },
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
                        if (input.all { it.isDigit() } && input.length <= 9) {
                            targetInput = input
                        }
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
                        text = "WEEKLY TARGET",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCardSubtext
                    )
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
                                selected = selectedPeriodKind == kind,
                                onClick = { selectedPeriodKind = kind },
                                label = { Text(kindLabel) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = palette.cardSurface,
                                    labelColor = palette.onCard,
                                    selectedContainerColor = palette.accent,
                                    selectedLabelColor = palette.onAccent
                                ),
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = selectedPeriodKind == kind,
                                    borderColor = palette.hairline,
                                    selectedBorderColor = palette.accent
                                ),
                                modifier = Modifier.testTag("create_group_period_${kind.name.lowercase(Locale.US)}")
                            )
                        }
                    }
                    OutlinedTextField(
                        value = weeklyTargetInput,
                        onValueChange = { input ->
                            if (input.all { it.isDigit() } && input.length <= 9) {
                                weeklyTargetInput = input
                            }
                        },
                        label = { Text("Weekly target amount") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("create_group_weekly_target_input")
                    )
                    if (selectedPeriodKind == GroupPeriodKind.CUSTOM) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            WhiteBorderPillButton(
                                text = "Start: ${customStart.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))}",
                                onClick = { showStartPicker = true },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("create_group_custom_start_button")
                            )
                            WhiteBorderPillButton(
                                text = "End: ${customEnd.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))}",
                                onClick = { showEndPicker = true },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("create_group_custom_end_button")
                            )
                        }
                    }
                }

                if (selectedType == GroupType.CUSTOM_ZIKR) {
                    OutlinedTextField(
                        value = zikrName,
                        onValueChange = { zikrName = it.take(60) },
                        label = { Text("Zikr name (e.g. سُبْحَانَ اللَّهِ)") },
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
                    val target = (targetInput.toLongOrNull() ?: GroupLogic.DEFAULT_UNIFIED_GROUP_TARGET)
                        .coerceIn(1L, 100_000_000L)
                    val weeklyTarget = if (selectedType == GroupType.MAIN_DUROOD) {
                        (weeklyTargetInput.toLongOrNull() ?: 0L).coerceIn(1L, 100_000_000L)
                    } else {
                        null
                    }
                    onCreate(
                        name.trim(),
                        selectedType,
                        if (selectedType == GroupType.CUSTOM_ZIKR) zikrName.trim() else null,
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
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GroupPeriodDatePicker(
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
                        onDateSelected(
                            Instant.ofEpochMilli(millis).atZone(zoneId).toLocalDate()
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
                                text = notice.groupName.uppercase(),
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

internal fun extractCopyableInviteCode(inviteCode: String): String = inviteCode.trim()

internal fun copyInviteCodeToClipboard(context: Context, inviteCode: String): Boolean {
    val cleanCode = extractCopyableInviteCode(inviteCode)
    if (cleanCode.isEmpty()) return false
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return false
    clipboard.setPrimaryClip(ClipData.newPlainText("Group invite code", cleanCode))
    return true
}
