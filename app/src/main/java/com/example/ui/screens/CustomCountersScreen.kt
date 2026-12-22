package com.example.ui.screens

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.boundedDisplayCount
import com.example.boundedDisplayCustomTarget
import com.example.boundedIdForTag
import com.example.boundedNameForDisplay
import com.example.boundedStrippedNameCore
import com.example.data.local.CustomCounterEntity
import com.example.data.local.counterRowNeedsHeal
import com.example.groups.GroupLogic
import com.example.data.DuroodRepository
import com.example.ui.MainUiState
import com.example.ui.capFeedbackMessage
import com.example.ui.customCounterCapMessage
import com.example.ui.components.BlackPillButton
import com.example.ui.components.DailyProgressRing
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.OfflineSyncBadge
import com.example.ui.components.RollingNumberText
import com.example.ui.components.WhiteBorderPillButton
import com.example.ui.components.formatNumber
import com.example.ui.components.rememberReduceMotion
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.appOutlinedTextFieldColors
import java.util.Locale

@Composable
fun CustomCountersScreen(
    uiState: MainUiState,
    onBack: () -> Unit,
    onOpenCounter: (String) -> Unit,
    onCreateCounter: (name: String, targetCount: Long) -> Boolean,
    onUpdateCounter: (counterId: String, name: String, targetCount: Long, currentCount: Long, countAtDialogOpen: Long) -> Boolean,
    // Round 33 Area A F6: Boolean accepted — fence
    // refusal keeps the delete dialog open.
    onDeleteCounter: (counterId: String) -> Boolean
) {
    val palette = AppThemeColors.palette
    var showCreateDialog by remember { mutableStateOf(false) }
    var editingCounter by remember { mutableStateOf<CustomCounterEntity?>(null) }
    var deletingCounter by remember { mutableStateOf<CustomCounterEntity?>(null) }

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .widthIn(max = 600.dp)
                .align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("custom_counters_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Back",
                            tint = palette.onCanvas
                        )
                    }
                    Column {
                        Text(
                            text = "Custom Counters",
                            style = MaterialTheme.typography.headlineMedium,
                            color = palette.onCanvas,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Separate counters with your own target",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCanvasSubtext
                        )
                    }
                }
                BlackPillButton(
                    text = "+ New",
                    onClick = { showCreateDialog = true },
                    modifier = Modifier.testTag("create_custom_counter_button")
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (uiState.customCounters.isEmpty()) {
                Surface(
                    color = palette.cardSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "No custom counters yet",
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.onCard,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Create a dedicated counter with any name and target count. Counts here stay completely separate from your 1 Crore total.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCardSubtext
                        )
                        BlackPillButton(
                            text = "Create Custom Counter",
                            onClick = { showCreateDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(uiState.customCounters, key = { it.id }) { counter ->
                        CustomCounterListItem(
                            counter = counter,
                            onClick = { onOpenCounter(counter.id) },
                            onEdit = { editingCounter = counter },
                            onDelete = { deletingCounter = counter }
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateOrEditCustomCounterDialog(
            title = "New Custom Counter",
            confirmLabel = "Create",
            initialName = "",
            initialTarget = "",
            initialCount = null,
            onDismiss = { showCreateDialog = false },
            // Round 33 Area A F5: at the 1,000 cap the
            // refusal notice names the cap instead of
            // the generic "please wait".
            refusalNotice = customCounterCapMessage(
                uiState.customCounters.size,
                DuroodRepository.MAX_CUSTOM_COUNTERS
            ),
            onSave = { name, target, _ ->
                // Round 32 Area A F10: refusal keeps
                // the dialog (and typed input) open.
                val accepted = onCreateCounter(name, target)
                if (accepted) showCreateDialog = false
                accepted
            }
        )
    }

    val toEdit = editingCounter
    if (toEdit != null) {
        CreateOrEditCustomCounterDialog(
            title = "Edit Counter",
            confirmLabel = "Save",
            // F6: bounded edit seed (raw id identity
            // kept for the update; saving heals).
            initialName = boundedNameForDisplay(
                toEdit.name, "Counter"
            ),
            // Round 42 Area A F1: seed target/count
            // clamped like every display — a corrupt
            // negative count / Long.MAX target seeded
            // raw, Save stayed disabled with no error
            // (untouched fields show none), and the
            // field disagreed with the clamped card.
            initialTarget = boundedDisplayCustomTarget(
                toEdit.targetCount
            ).toString(),
            initialCount = boundedDisplayCount(
                toEdit.currentCount
            ),
            onDismiss = { editingCounter = null },
            onSave = { name, target, count ->
                // R3-P2-35: toEdit is the snapshot captured when the dialog
                // opened — its count is the open-time count the delta is
                // measured against.
                // Round 32 Area A F10: refusal keeps
                // the dialog (and typed input) open.
                // F1: the dialog-open baseline is the
                // SAME clamped count the field seeded
                // from — an unchanged Save measures a
                // zero delta, never a huge corrupt-row
                // jump in onUpdateCustomCounter.
                val openCount = boundedDisplayCount(
                    toEdit.currentCount
                )
                val accepted = onUpdateCounter(toEdit.id, name, target, count ?: openCount, openCount)
                if (accepted) editingCounter = null
                accepted
            }
        )
    }

    val toDelete = deletingCounter
    if (toDelete != null) {
        var deleteRefused by remember(toDelete.id) {
            mutableStateOf(false)
        }
        AlertDialog(
            onDismissRequest = { deletingCounter = null },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.testTag("delete_custom_counter_dialog"),
            title = {
                Text(
                    text = "Delete Zikr?",
                    color = palette.onCard,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.testTag("delete_custom_counter_dialog_title")
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = boundedNameForDisplay(
                            toDelete.name, "Counter"
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("delete_custom_counter_name")
                    )
                    Text(
                        text = "Total count: ${formatNumber(
                            boundedDisplayCount(toDelete.currentCount)
                        )}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.testTag("delete_custom_counter_count")
                    )
                    Text(
                        text = "This will permanently delete this zikr and its counts",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCardSubtext,
                        modifier = Modifier.testTag("delete_custom_counter_warning")
                    )
                    // Round 33 Area A F6: fence refusal
                    // keeps this dialog open and says so.
                    if (deleteRefused) {
                        Text(
                            text = "Could not delete right now — please wait and try again.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.error,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.testTag(
                                "delete_custom_counter_refused_notice"
                            )
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { deletingCounter = null },
                        modifier = Modifier.testTag("cancel_delete_custom_counter")
                    ) {
                        Text("Cancel", color = palette.onCardSubtext)
                    }
                    BlackPillButton(
                        text = "Delete",
                        onClick = {
                            // Round 33 Area A F6: close
                            // only on acceptance.
                            if (onDeleteCounter(toDelete.id)) {
                                deletingCounter = null
                            } else {
                                deleteRefused = true
                            }
                        },
                        modifier = Modifier.testTag("confirm_delete_custom_counter")
                    )
                }
            }
        )
    }
}

@Composable
private fun CustomCounterListItem(
    counter: CustomCounterEntity,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val palette = AppThemeColors.palette
    // Round 41 Area A F4: corrupt current/target
    // clamped for every render/judgement here;
    // raw row untouched.
    val displayCurrent = boundedDisplayCount(counter.currentCount)
    val displayTarget = boundedDisplayCustomTarget(counter.targetCount)
    val fraction = (displayCurrent.toDouble() / displayTarget.toDouble())
        .toFloat()
        .coerceIn(0f, 1f)
    // Round 1 Area A: never show 100.0% before the counter completes.
    val percentLabel = String.format(
        Locale.US, "%.1f%%",
        if (displayCurrent < displayTarget) minOf(fraction * 100f, 99.9f) else fraction * 100f
    )

    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            .clip(RoundedCornerShape(16.dp))
            // Round 27 Area A F3: button role + named action
            // (edit/delete IconButtons inside stay their
            // own separate actions).
            .clickable(
                role = Role.Button,
                onClickLabel = "Open " +
                    boundedNameForDisplay(counter.name, "Counter"),
                onClick = onClick
            )
            .testTag(
                "custom_counter_card_" +
                    boundedIdForTag(counter.id)
            )
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = boundedNameForDisplay(
                            counter.name, "Counter"
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${formatNumber(displayCurrent)} / ${formatNumber(displayTarget)} · $percentLabel",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCardSubtext
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onEdit,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag(
                                "custom_counter_rename_" +
                                    boundedIdForTag(counter.id)
                            )
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            // Round 28 Area A F7(c): the
                            // pencil opens the full edit
                            // dialog (name/target/count),
                            // not rename-only.
                            contentDescription = "Edit " +
                                boundedNameForDisplay(
                                    counter.name, "Counter"
                                ),
                            tint = palette.onCard
                        )
                    }
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag(
                                "custom_counter_delete_" +
                                    boundedIdForTag(counter.id)
                            )
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete " +
                                boundedNameForDisplay(
                                    counter.name, "Counter"
                                ),
                            tint = palette.onCard
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .background(palette.track, RoundedCornerShape(999.dp))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction.coerceAtLeast(if (displayCurrent > 0L) 0.01f else 0f))
                        .fillMaxHeight()
                        .background(palette.accent, RoundedCornerShape(999.dp))
                )
            }
        }
    }
}

@Composable
fun CustomCounterDetailScreen(
    counterId: String,
    uiState: MainUiState,
    onBack: () -> Unit,
    // Round 28 Area A F9: accepted-signal callbacks —
    // vibration fires from them, after the VM fence/cap
    // accepts, never before (see CounterScreen).
    onTapPlusOne: (onAccepted: () -> Unit) -> Unit,
    onAddCustomAmount: (Long, onAccepted: () -> Unit) -> Boolean,
    onUpdateCounter: (name: String, targetCount: Long, currentCount: Long, countAtDialogOpen: Long) -> Boolean
) {
    val palette = AppThemeColors.palette
    val counter = uiState.customCounters.firstOrNull { it.id == counterId }
    val context = LocalContext.current
    val reduceMotion = rememberReduceMotion()

    var showCustomAmountDialog by remember { mutableStateOf(false) }
    var showEditDialog by remember { mutableStateOf(false) }

    if (counter == null) {
        Box(modifier = Modifier.fillMaxSize()) {
            FaintGridBackground()
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Counter not found",
                    style = MaterialTheme.typography.titleLarge,
                    color = palette.onCanvas
                )
                BlackPillButton(text = "Go Back", onClick = onBack)
            }
        }
        return
    }

    val tapInteraction = remember { MutableInteractionSource() }
    val tapPressed by tapInteraction.collectIsPressedAsState()
    val buttonScale by animateFloatAsState(
        targetValue = if (tapPressed) 0.96f else 1f,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 150, easing = FastOutSlowInEasing),
        label = "custom_tap_scale"
    )

    // Round 41 Area A F4: clamped display pair.
    val displayCurrent = boundedDisplayCount(counter.currentCount)
    val displayTarget = boundedDisplayCustomTarget(counter.targetCount)
    val progressFraction = (displayCurrent.toDouble() / displayTarget.toDouble())
        .toFloat()
        .coerceIn(0f, 1f)
    // Round 1 Area A: never show 100.0% before the counter completes.
    val percentLabel = String.format(
        Locale.US, "%.1f%%",
        if (displayCurrent < displayTarget) minOf(progressFraction * 100f, 99.9f) else progressFraction * 100f
    )
    val remaining = (displayTarget - displayCurrent).coerceAtLeast(0L)

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground(reduceMotion = reduceMotion)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .widthIn(max = 560.dp)
                .align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("custom_detail_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Back",
                            tint = palette.onCanvas
                        )
                    }
                    OfflineSyncBadge(
                        isOnline = uiState.isOnline,
                        hasPendingSync = uiState.hasPendingSync,
                        isSyncing = uiState.isSyncing,
                        lastSyncedAtMillis = uiState.profile?.lastSyncedAtMillis ?: 0L,
                        pendingSyncDuroodCount = uiState.pendingSyncDuroodCount,
                        pendingSyncDaysCount = uiState.pendingSyncDaysCount
                    )
                    IconButton(
                        onClick = { showEditDialog = true },
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = "Edit Counter",
                            tint = palette.onCanvas
                        )
                    }
                }

                Text(
                    text = boundedNameForDisplay(
                        counter.name, "Counter"
                    ).uppercase(Locale.US),
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCanvasSubtext,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                RollingNumberText(
                    value = displayCurrent,
                    style = MaterialTheme.typography.displayMedium,
                    reduceMotion = reduceMotion,
                    color = palette.onCanvas
                )

                Text(
                    text = if (remaining == 0L) {
                        "Target: ${formatNumber(displayTarget)} · Complete"
                    } else {
                        "Target: ${formatNumber(displayTarget)} · $percentLabel (${formatNumber(remaining)} left)"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (remaining == 0L) palette.onCanvas else palette.onCanvasSubtext,
                    fontWeight = if (remaining == 0L) FontWeight.SemiBold else FontWeight.Normal
                )
            }

            DailyProgressRing(
                todayCount = displayCurrent,
                dailyTarget = displayTarget,
                reduceMotion = reduceMotion,
                modifier = Modifier.size(264.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(216.dp)
                        .graphicsLayer {
                            scaleX = buttonScale
                            scaleY = buttonScale
                        }
                        .clip(CircleShape)
                        .background(palette.accent)
                        .clickable(
                            interactionSource = tapInteraction,
                            indication = null,
                            role = Role.Button
                        ) {
                            // Round 28 Area A F9: was a
                            // double buzz (framework
                            // TextHandleMove + custom
                            // vibration — main counter
                            // dropped that in Fix 122) fired
                            // BEFORE the VM fence decided, so
                            // a refused tap buzzed like a
                            // counted one. One custom
                            // vibration, on acceptance only.
                            val willComplete = (displayCurrent + 1L) == displayTarget
                            onTapPlusOne {
                                triggerCustomTapVibration(context, strong = willComplete)
                            }
                        }
                        .semantics {
                            contentDescription =
                                "Tap to add 1 to " +
                                    boundedNameForDisplay(
                                        counter.name, "Counter"
                                    )
                        }
                        .testTag("custom_counter_tap_button")
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "+1",
                            style = MaterialTheme.typography.displayLarge,
                            color = palette.onAccent,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "TAP",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.onAccent.copy(alpha = 0.78f)
                        )
                    }
                }
            }

            WhiteBorderPillButton(
                text = "+ Custom Amount",
                onClick = { showCustomAmountDialog = true },
                reduceMotion = reduceMotion,
                modifier = Modifier
                    .fillMaxWidth(0.78f)
                    .testTag("custom_counter_amount_button")
            )
        }
    }

    if (showCustomAmountDialog) {
        CustomCounterAmountDialog(
            counterName = boundedNameForDisplay(
                counter.name, "Counter"
            ),
            // Round 33 Area A F5: permanent cap gets
            // the cap message, not "please wait".
            // Round 43 Area A F2 + Round 45 F2:
            // exact-cap only, and only when the row
            // needs no heal — corrupt over-cap and
            // at-cap-with-corrupt-fields confirm
            // through to the DAO heal (see
            // MainViewModel).
            refusalNotice = if (
                counter.currentCount ==
                DuroodRepository.MAX_COUNT &&
                !counterRowNeedsHeal(counter)
            ) {
                capFeedbackMessage(
                    requested = 1L, added = 0L
                )
            } else {
                null
            },
            onDismiss = { showCustomAmountDialog = false },
            onConfirm = { amount ->
                // Round 28 Area A F9: buzz on acceptance
                // only (see tap above).
                // Round 32 Area A F10: refusal (fence,
                // or the counter already at the cap)
                // keeps the dialog and typed amount.
                if (counter.currentCount == 100_000_000L &&
                    !counterRowNeedsHeal(counter)
                ) {
                    false
                } else {
                    val accepted = onAddCustomAmount(amount) {
                        triggerCustomTapVibration(context, strong = true)
                    }
                    if (accepted) {
                        showCustomAmountDialog = false
                    }
                    accepted
                }
            }
        )
    }

    if (showEditDialog) {
        // R3-P2-35: capture the count once, when the dialog opens. Passing
        // the live counter.currentCount as initialCount would re-init the
        // dialog's input on every tap made while it is open (remember is
        // keyed on initialCount) and lose the open-time baseline.
        // Round 4 Area A P3: capture the WHOLE counter, not just the
        // count — name/target were still live, so a sync/rename
        // landing while typing re-initialised those fields (remember
        // is keyed on the initial values) and wiped the user's edit.
        val openCounter = remember { counter }
        // Round 42 Area A F1: clamped seed AND the
        // same clamped baseline (see list edit) —
        // unchanged Save = zero delta.
        val openCount = boundedDisplayCount(
            openCounter.currentCount
        )
        CreateOrEditCustomCounterDialog(
            title = "Edit Counter",
            confirmLabel = "Save",
            initialName = boundedNameForDisplay(
                openCounter.name, "Counter"
            ),
            initialTarget = boundedDisplayCustomTarget(
                openCounter.targetCount
            ).toString(),
            initialCount = openCount,
            onDismiss = { showEditDialog = false },
            onSave = { name, target, count ->
                // Round 32 Area A F10: refusal keeps
                // the dialog (and typed input) open.
                val accepted = onUpdateCounter(name, target, count ?: openCount, openCount)
                if (accepted) showEditDialog = false
                accepted
            }
        )
    }
}

@Composable
private fun CreateOrEditCustomCounterDialog(
    title: String,
    confirmLabel: String,
    initialName: String,
    initialTarget: String,
    initialCount: Long?,
    onDismiss: () -> Unit,
    // Round 33 Area A F5: specific refusal wording
    // (e.g. the counter cap); null = generic notice.
    refusalNotice: String? = null,
    // Round 32 Area A F10: Boolean accepted — refusal
    // keeps the dialog open with the typed input.
    onSave: (name: String, targetCount: Long, currentCount: Long?) -> Boolean
) {
    val palette = AppThemeColors.palette
    var nameInput by remember(initialName) { mutableStateOf(initialName) }
    var targetInput by remember(initialTarget) { mutableStateOf(initialTarget) }
    var countInput by remember(initialCount) { mutableStateOf(initialCount?.toString().orEmpty()) }

    // Round 56 Area A F2: judge the CLEANED name —
    // invisible-only is blank (error shown, Save
    // disabled, typed input kept).
    val cleanName = boundedStrippedNameCore(nameInput)
        .orEmpty()
    val parsedTarget = targetInput.toLongOrNull()?.takeIf { it in 1L..100_000_000L }
    val parsedCount = if (initialCount != null) {
        countInput.toLongOrNull()?.takeIf { it in 0L..100_000_000L }
    } else {
        0L
    }
    // Round 20 Area A P3-5: typed over the 100,000,000
    // max warns and blocks Save — take(9) used to
    // silently truncate 1000000000 to a valid-looking
    // 100000000.
    val targetOverMax =
        (targetInput.toLongOrNull() ?: 0L) > 100_000_000L
    val countOverMax =
        (countInput.toLongOrNull() ?: 0L) > 100_000_000L
    // Round 22 Area A P3-2: touched-only errors — the
    // create dialog used to open with blank name/target
    // already red. An error shows once its field was
    // edited or Save was attempted while invalid.
    var nameTouched by remember(initialName) { mutableStateOf(false) }
    var targetTouched by remember(initialTarget) { mutableStateOf(false) }
    var countTouched by remember(initialCount) { mutableStateOf(false) }
    var submitAttempted by remember { mutableStateOf(false) }
    var saveRefused by remember { mutableStateOf(false) }
    val showNameError = showFieldError(
        cleanName.isEmpty(), nameTouched, submitAttempted
    )
    val showTargetError = showFieldError(
        targetOverMax || targetInput.isBlank() ||
            targetInput.toLongOrNull() == 0L,
        targetTouched, submitAttempted
    )
    val showCountError = showFieldError(
        countOverMax || countInput.isBlank(),
        countTouched, submitAttempted
    )
    val saveEnabled = cleanName.isNotEmpty() &&
        parsedTarget != null && parsedCount != null

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = palette.onCard
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = {
                        // Round 35 Area A F6: raw-length
                        // cap too (whitespace paste);
                        // shortening always allowed.
                        // Round 38 Area A F3: touched
                        // flips only on an ACCEPTED edit
                        // (like target/count below) — a
                        // refused blank mega-paste left
                        // the value unchanged but turned
                        // the untouched blank name red.
                        if (acceptNameInput(it, nameInput, 80)) {
                            nameTouched = true
                            nameInput = it
                        }
                    },
                    label = { Text("Counter Name") },
                    // P3-7: blank name explains the
                    // disabled Save; P3-2: only once
                    // touched / Save attempted.
                    isError = showNameError,
                    supportingText = if (showNameError) {
                        { Text("Enter a counter name.") }
                    } else {
                        null
                    },
                    singleLine = true,
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_counter_name_input")
                )
                OutlinedTextField(
                    value = targetInput,
                    onValueChange = { raw ->
                        // Round 37 Area A F2: raw cap
                        // before normalization (see
                        // MAX_NUMERIC_INPUT_RAW_CHARS).
                        if (acceptCappedInput(
                                raw, targetInput,
                                MAX_NUMERIC_INPUT_RAW_CHARS
                            )
                        ) {
                            GroupLogic.integerInputOrNull(
                                raw, 12
                            )?.let {
                                targetTouched = true
                                targetInput = it
                            }
                        }
                    },
                    label = { Text("Target Count") },
                    isError = showTargetError,
                    supportingText = when {
                        !showTargetError -> null
                        targetOverMax -> {
                            { Text("Maximum is 100,000,000.") }
                        }
                        // P3-7: empty/zero target explains
                        // the disabled Save.
                        targetInput.isBlank() -> {
                            { Text("Enter a target count.") }
                        }
                        targetInput.toLongOrNull() == 0L -> {
                            { Text("Target must be at least 1.") }
                        }
                        else -> null
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_counter_target_input")
                )
                if (initialCount != null) {
                    OutlinedTextField(
                        value = countInput,
                        onValueChange = { raw ->
                            if (acceptCappedInput(
                                    raw, countInput,
                                    MAX_NUMERIC_INPUT_RAW_CHARS
                                )
                            ) {
                                GroupLogic
                                    .integerInputOrNull(
                                        raw, 12
                                    )?.let {
                                        countTouched = true
                                        countInput = it
                                    }
                            }
                        },
                        label = { Text("Current Count") },
                        isError = showCountError,
                        supportingText = when {
                            !showCountError -> null
                            countOverMax -> {
                                { Text("Maximum is 100,000,000.") }
                            }
                            countInput.isBlank() -> {
                                { Text("Enter the current count.") }
                            }
                            else -> null
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("custom_counter_current_input")
                    )
                }
                if (saveRefused) {
                    Text(
                        text = refusalNotice
                            ?: "Could not save right now — please wait and try again.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.error,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.testTag(
                            "custom_counter_save_refused_notice"
                        )
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
                // P3-2: disabled Save still takes the tap
                // as a submit attempt via the wrapper, so
                // untouched blank fields reveal why.
                // Round 23 Area A P3: labeled Role.Button
                // wrapper, one semantics node (see
                // SubmitAttemptWrapper).
                SubmitAttemptWrapper(
                    actionLabel = confirmLabel,
                    attemptEnabled = !saveEnabled,
                    testTag = "save_custom_counter_button",
                    onAttempt = { submitAttempted = true }
                ) {
                    // Round 24 Area A F1: enabled pill
                    // with disabled styling while invalid
                    // (tap = submit attempt, no Disabled
                    // semantics merging into the wrapper);
                    // testTag on the wrapper until valid.
                    BlackPillButton(
                        text = confirmLabel,
                        visualDisabled = !saveEnabled,
                        onClick = {
                            if (saveEnabled &&
                                cleanName.isNotEmpty() &&
                                parsedTarget != null &&
                                parsedCount != null
                            ) {
                                saveRefused = !onSave(
                                    cleanName,
                                    parsedTarget,
                                    parsedCount
                                )
                            } else if (!saveEnabled) {
                                submitAttempted = true
                            }
                        },
                        modifier = if (saveEnabled) {
                            Modifier.testTag(
                                "save_custom_counter_button"
                            )
                        } else {
                            Modifier
                        }
                    )
                }
            }
        }
    )
}

@Composable
private fun CustomCounterAmountDialog(
    counterName: String,
    refusalNotice: String? = null,
    onDismiss: () -> Unit,
    // Round 32 Area A F10: Boolean accepted.
    onConfirm: (Long) -> Boolean
) {
    val palette = AppThemeColors.palette
    var input by remember { mutableStateOf("") }
    var refused by remember { mutableStateOf(false) }
    val parsed = input.toLongOrNull()?.takeIf { it in 1L..1_000_000L }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        title = {
            Text(
                text = "Add Custom Amount",
                style = MaterialTheme.typography.titleLarge,
                color = palette.onCard
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "How many would you like to add to $counterName?",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCardSubtext
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { raw ->
                        if (acceptCappedInput(
                                raw, input,
                                MAX_NUMERIC_INPUT_RAW_CHARS
                            )
                        ) {
                            GroupLogic.integerInputOrNull(
                                raw, 9
                            )?.let {
                                refused = false
                                input = it
                            }
                        }
                    },
                    label = { Text("Enter Amount") },
                    // Round 29 Area A F7: the range hint
                    // is the field's supporting text (with
                    // isError when out of range), like the
                    // other dialogs — it was a detached
                    // Text TalkBack read unassociated.
                    // (Round 3 P3 wording preserved: say
                    // the limit instead of silently
                    // truncating a longer amount.)
                    supportingText = {
                        Text(
                            text = if (input.isNotEmpty() &&
                                parsed == null
                            ) {
                                "Enter an amount from 1 to 1,000,000."
                            } else {
                                "Maximum 1,000,000."
                            },
                            color = palette.onCardSubtext
                        )
                    },
                    isError = input.isNotEmpty() && parsed == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_counter_amount_input")
                )
                if (refused) {
                    Text(
                        text = refusalNotice
                            ?: "Could not add right now — please wait and try again.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.error,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.testTag(
                            "custom_counter_amount_refused_notice"
                        )
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
                BlackPillButton(
                    text = "Add",
                    enabled = parsed != null,
                    onClick = {
                        val amount = parsed
                        if (amount != null) {
                            // Caller closes on acceptance;
                            // refusal stays open here.
                            refused = !onConfirm(amount)
                        }
                    },
                    modifier = Modifier.testTag("confirm_custom_counter_amount_button")
                )
            }
        }
    )
}

private fun triggerCustomTapVibration(context: Context, strong: Boolean) {
    try {
        val durationMs = if (strong) 45L else 18L
        val amplitude = if (strong) 180 else 70
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator?.vibrate(
                VibrationEffect.createOneShot(durationMs, amplitude)
            )
        } else {
            @Suppress("DEPRECATION")
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(durationMs, amplitude))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(durationMs)
            }
        }
    } catch (_: Exception) {
    }
}
