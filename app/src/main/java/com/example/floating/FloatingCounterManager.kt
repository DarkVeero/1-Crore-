package com.example.floating

import com.example.boundedNameForDisplay
import com.example.boundedNonBlankOrNull
import com.example.safeGetBoolean
import com.example.safeGetString

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.data.local.AppDatabase
import com.example.groups.GroupItem
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.sync.NetworkMonitor
import com.example.sync.SyncWorker
import com.example.ui.auth.isSignOutInFlight
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.example.widget.WidgetCountsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate

enum class FloatingTargetMode {
    MAIN,
    GROUP
}

/** Round 21 Area A P3-6: the two drag surfaces — the
 *  overlay bubble and the in-app Compose bubble. Each
 *  owns its own drag slot/token (see dragSlots). */
enum class FloatingDragSurface {
    OVERLAY,
    COMPOSE
}

data class FloatingBubbleUiState(
    val isRunning: Boolean = false,
    val mode: FloatingTargetMode = FloatingTargetMode.MAIN,
    val activeGroupId: String? = null,
    val activeGroupName: String? = null,
    val activeGroupTotal: Long = 0L,
    val sessionCount: Long = 0L,
    val flashingNumber: Long? = null,
    val tapPulseTick: Long = 0L,
    val isDragging: Boolean = false,
    val isOverCloseTarget: Boolean = false
) {
    val isMainRunning: Boolean
        get() = isRunning && mode == FloatingTargetMode.MAIN

    fun isGroupRunning(groupId: String): Boolean =
        isRunning && mode == FloatingTargetMode.GROUP && activeGroupId == groupId
}

/**
 * Manages the Floating Counter Button state (Main Durood OR one specific Main Durood group,
 * strictly mutually exclusive), tap feedback (session flash for Main, live total + pulse for Group),
 * drag-to-close target tracking at the bottom-center of the screen, and the Android overlay permission flow.
 */
object FloatingCounterManager {
    const val FLASH_DURATION_MILLIS = 750L
    const val CLOSE_TARGET_RESTING_SIZE_DP = 56f
    const val CLOSE_TARGET_HOVERED_SIZE_DP = 68f
    const val CLOSE_TARGET_HIT_RADIUS_DP = 64f
    const val CLOSE_TARGET_BOTTOM_MARGIN_DP = 44f

    private const val PREFS_NAME = "one_crore_floating_counter_prefs"
    private const val KEY_IS_RUNNING = "floating_is_running"
    private const val KEY_TARGET_MODE = "floating_target_mode"
    private const val KEY_TARGET_GROUP_ID = "floating_target_group_id"
    private const val KEY_PENDING_PERMISSION = "floating_pending_overlay_permission"
    private const val KEY_PENDING_MODE = "floating_pending_mode"
    private const val KEY_PENDING_GROUP_ID = "floating_pending_group_id"
    private const val KEY_PERMISSION_ASKED_ONCE = "floating_overlay_permission_asked_once"

    private const val MODE_MAIN_WIRE = "main"
    private const val MODE_GROUP_WIRE = "group"

    /**
     * Round 42 Area A F5: persisted group-id judge.
     * Length (writer cap 128) is checked BEFORE any
     * blank scan — a corrupt mega id was blank-
     * scanned whole and handed to getGroupById on
     * every resume. Over-cap / blank reads absent;
     * a within-cap id is kept verbatim (identity).
     * Pure for tests.
     * Round 47 Area B F3: length + non-blank was
     * not the id shape — a separator id ("a|b") or
     * a padded id (" grp ") within the cap
     * persisted at start/arm, the pill ran on a
     * corrupt group, and its tap counted into a
     * group whose pending-dirty entry the segment
     * judge refuses — the sync owed for those taps
     * was never stored and was lost. The judge is
     * now the Firestore id shape itself
     * ([GroupRepository.isValidFirestoreId]:
     * 1..128 of [A-Za-z0-9_-]), so start / arm /
     * request / pending / restore / tap all refuse
     * a non-id at this one gate; a real id is kept
     * verbatim, byte-identical to before.
     */
    internal fun boundedFloatingGroupIdOrNull(
        raw: String?
    ): String? {
        if (raw == null || raw.length > 128) return null
        return raw.takeIf {
            GroupRepository.isValidFirestoreId(it)
        }
    }

    private val groupSyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Fix 242 (2 Dec 2026): floating taps used to reach the cloud only every
    // 100th tap (or via the 15-min SyncWorker) — the other phone lagged up to
    // 99 taps behind, and Refresh on that phone could not show taps that had
    // never left this phone. Flush ~1.5s after the last tap as well (same
    // debounce as the group-detail flush), so live counting converges within
    // seconds. One job at a time: only one group pill runs at once.
    private const val FLOATING_FLUSH_DEBOUNCE_MILLIS = 1_500L
    private var floatingFlushDebounceJob: Job? = null

    private val _state = MutableStateFlow(FloatingBubbleUiState())
    val state: StateFlow<FloatingBubbleUiState> = _state.asStateFlow()

    // Round 3 Area A P2-6: pill generation. Every start/stop bumps
    // it; a tap captures it at entry and its completion may only
    // mutate state if the generation is unchanged. Without this, a
    // tap in flight across a stop/restart (or Main<->Group switch)
    // resurrected the old pill / retargeted the new one on landing.
    private val generationCounter = java.util.concurrent.atomic.AtomicLong(0L)
    val generation: Long get() = generationCounter.get()

    // Round 20 Area A P3-3: the pill generation that
    // STARTED the current drag, captured under the
    // deletion-guard lock in onDragStarted. Hover/end
    // act only while it still equals [generation] — a
    // drag that began on a pill since stopped/restarted
    // must not hover, un-drag, or (dropped on the close
    // target) STOP the new pill. Guarded by the
    // deletion-guard lock; bumpGeneration (start/stop,
    // under that lock) clears it.
    // Round 21 Area A P3-6: ONE slot served TWO
    // surfaces (overlay bubble + Compose bubble): the
    // second surface's start overwrote the first's
    // identity, the first surface's end cleared the
    // slot under the second's live drag (its dropped-
    // on-close end then no-oped), and a tap completion
    // cleared isDragging while LEAVING the generation
    // standing, so a queued stale end could still stop
    // the pill. Each surface now owns a slot holding a
    // unique drag token + the pill generation; hover/
    // end must present their surface's token, end
    // clears only its own slot, and tap completion
    // clears its surface's slot (see
    // onFloatingButtonTapped).
    internal data class DragIdentity(
        val token: Long,
        val generation: Long
    )

    private val dragSlots =
        mutableMapOf<FloatingDragSurface, DragIdentity>()
    private var nextDragToken = 0L

    private fun bumpGeneration(): Long {
        dragSlots.clear()
        return generationCounter.incrementAndGet()
    }

    /** P3-3 decision: a drag callback may act only for
     *  the generation that started the drag. */
    internal fun dragCallbackApplies(
        dragGeneration: Long?,
        currentGeneration: Long
    ): Boolean = dragGeneration != null &&
        dragGeneration == currentGeneration

    /** P3-6 decision: a hover/end callback applies only
     *  for its own surface's live token, on the pill
     *  generation that started that drag. A null token
     *  is the legacy caller form (tests): it applies
     *  only while that surface has a live drag on the
     *  current generation. */
    internal fun dragTokenApplies(
        slot: DragIdentity?,
        callbackToken: Long?,
        currentGeneration: Long
    ): Boolean = slot != null &&
        slot.generation == currentGeneration &&
        (callbackToken == null || callbackToken == slot.token)

    /** Test seam: live drag token for a surface. */
    internal fun dragTokenForTest(
        surface: FloatingDragSurface
    ): Long? = WidgetAndFloatingBridge
        .withDeletionGuardLock { dragSlots[surface]?.token }

    @Volatile
    private var overlayPermissionOverrideForTest: Boolean? = null

    fun setOverlayPermissionOverrideForTest(granted: Boolean?) {
        overlayPermissionOverrideForTest = granted
    }

    fun canDrawOverlays(context: Context): Boolean {
        overlayPermissionOverrideForTest?.let { return it }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    fun isRunning(context: Context): Boolean {
        return _state.value.isRunning || FloatingOverlayController.isOverlayShowing()
    }

    fun isMainRunning(context: Context): Boolean {
        return _state.value.isMainRunning ||
            (FloatingOverlayController.isOverlayShowing() && _state.value.mode == FloatingTargetMode.MAIN)
    }

    fun isGroupRunning(groupId: String): Boolean {
        return _state.value.isGroupRunning(groupId)
    }

    fun isPendingStartAfterPermission(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .safeGetBoolean(KEY_PENDING_PERMISSION, false)
    }

    /**
     * Round 11 Area A P2-4: the pill may only (re)start for a
     * signed-in user while no sign-out is in flight. Sign-out
     * stops the pill first, then spends up to 5s clearing
     * credentials — a Home/widget/group toggle in that window
     * restarted it under the signing-out account. The
     * in-flight flag is claimed synchronously at sign-out
     * entry, and hasRealUserId also honours the signed-out
     * marker + deletion guard.
     */
    fun canEnableFloatingButton(context: Context): Boolean =
        !isSignOutInFlight() &&
            WidgetAndFloatingBridge.hasRealUserId(context.applicationContext)

    /** Persisted pill intent (survives force-stop / process
     *  death, unlike the in-memory state + overlay). */
    internal fun isPersistedRunning(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .safeGetBoolean(KEY_IS_RUNNING, false)

    enum class PersistedRestoreAction { NONE, RESTORE, STOP }

    /**
     * Round 12 Area A P3-7: after a force-stop the service
     * and overlay are gone but the persisted target (main /
     * group) remains — reopening the app never restored it,
     * the toggle showed OFF, and tapping it started the MAIN
     * pill, losing the group target. On host resume: restore
     * the persisted target when the gate allows (signed in,
     * no sign-out/deletion, overlay permission granted);
     * when the gate refuses, STOP (clear persisted intent +
     * stop the service) instead of leaving an orphan
     * foreground service / stale running prefs.
     */
    internal fun persistedRestoreAction(
        persistedRunning: Boolean,
        actuallyRunning: Boolean,
        canDrawOverlays: Boolean,
        canEnable: Boolean
    ): PersistedRestoreAction = when {
        !persistedRunning || actuallyRunning ->
            PersistedRestoreAction.NONE
        canDrawOverlays && canEnable ->
            PersistedRestoreAction.RESTORE
        else -> PersistedRestoreAction.STOP
    }

    fun setPendingStartAfterPermission(context: Context, pending: Boolean) {
        // Arming a pending start is enabling too (widget path).
        if (pending && !canEnableFloatingButton(context)) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PENDING_PERMISSION, pending)
            .apply {
                if (pending) {
                    putString(KEY_PENDING_MODE, MODE_MAIN_WIRE)
                    remove(KEY_PENDING_GROUP_ID)
                } else {
                    remove(KEY_PENDING_MODE)
                    remove(KEY_PENDING_GROUP_ID)
                }
            }
            .apply()
    }

    private fun setPendingGroupStartAfterPermission(context: Context, groupId: String) {
        // Round 46 Area B F3: arm judge — a blank /
        // mega group id persisted unbounded, then the
        // permission return read it absent and started
        // nothing (or the mega rode prefs whole).
        // Refuse the arm; store nothing.
        if (boundedFloatingGroupIdOrNull(groupId) == null) {
            return
        }
        if (!canEnableFloatingButton(context)) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PENDING_PERMISSION, true)
            .putString(KEY_PENDING_MODE, MODE_GROUP_WIRE)
            .putString(KEY_PENDING_GROUP_ID, groupId)
            .apply()
    }

    fun hasAskedOverlayPermissionOnce(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .safeGetBoolean(KEY_PERMISSION_ASKED_ONCE, false)
    }

    private fun markOverlayPermissionAsked(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PERMISSION_ASKED_ONCE, true)
            .apply()
    }

    /**
     * Turns the Main Durood floating button ON if overlay permission is granted;
     * otherwise requests "Display over other apps" permission once and remembers to start on return.
     * Mutually exclusive: turns off any active group floating button when started.
     */
    fun requestEnableFloatingButton(
        context: Context,
        openSettingsIfNeeded: Boolean = true
    ): Boolean {
        val appContext = context.applicationContext
        // Round 7 Area A P1: no pill start (or pending-start
        // arming) during account deletion — hasRealUserId was
        // guarded, but the direct start paths were not, so a
        // widget/group toggle mid-delete resurrected the pill
        // the delete had just stopped.
        if (!canEnableFloatingButton(appContext)) return false
        if (canDrawOverlays(appContext)) {
            setPendingStartAfterPermission(appContext, false)
            return startFloatingButton(appContext)
        }
        setPendingStartAfterPermission(appContext, true)
        if (openSettingsIfNeeded) {
            markOverlayPermissionAsked(appContext)
            openOverlayPermissionSettings(context)
        }
        return false
    }

    /**
     * Turns a specific group's floating button ON if overlay permission is granted;
     * mutually exclusive with Main and other groups.
     */
    fun requestEnableGroupFloatingButton(
        context: Context,
        group: GroupItem,
        openSettingsIfNeeded: Boolean = true
    ): Boolean {
        val appContext = context.applicationContext
        // Round 46 Area B F3: refuse a blank/mega
        // group id before arming or opening settings.
        if (boundedFloatingGroupIdOrNull(group.id) == null) {
            return false
        }
        if (!canEnableFloatingButton(appContext)) return false
        if (canDrawOverlays(appContext)) {
            setPendingStartAfterPermission(appContext, false)
            return startGroupFloatingButton(appContext, group)
        }
        setPendingGroupStartAfterPermission(appContext, group.id)
        if (openSettingsIfNeeded) {
            markOverlayPermissionAsked(appContext)
            openOverlayPermissionSettings(context)
        }
        return false
    }

    fun onHostResumeCheckPermission(context: Context): Boolean {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (isPendingStartAfterPermission(appContext)) {
            val pendingMode = prefs.safeGetString(KEY_PENDING_MODE, MODE_MAIN_WIRE)
            // F5: length-judged before blank/lookup.
            val pendingGroupId = boundedFloatingGroupIdOrNull(
                prefs.safeGetString(KEY_PENDING_GROUP_ID, null)
            )
            setPendingStartAfterPermission(appContext, false)
            if (canDrawOverlays(appContext)) {
                if (pendingMode == MODE_GROUP_WIRE) {
                    // F5: an absent (over-cap/blank) group
                    // id starts NOTHING — never the Main
                    // pill in its place.
                    val targetGroup = pendingGroupId?.let {
                        GroupRepository.getGroupById(appContext, it)
                    } ?: return false
                    return startGroupFloatingButton(appContext, targetGroup)
                }
                return startFloatingButton(appContext)
            }
        } else if (isRunning(appContext) && !canDrawOverlays(appContext)) {
            stopFloatingButton(appContext)
        } else {
            // P3-7: force-stop / process-death recovery —
            // restore the persisted target on reopen, gated.
            when (persistedRestoreAction(
                persistedRunning = isPersistedRunning(appContext),
                actuallyRunning = isRunning(appContext),
                canDrawOverlays = canDrawOverlays(appContext),
                canEnable = canEnableFloatingButton(appContext)
            )) {
                PersistedRestoreAction.RESTORE ->
                    return restorePersistedFloatingMode(appContext)
                PersistedRestoreAction.STOP ->
                    stopFloatingButton(appContext)
                PersistedRestoreAction.NONE -> Unit
            }
        }
        return false
    }

    fun openOverlayPermissionSettings(context: Context): Boolean {
        return try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Round 14 Area A P3-7: an overlay recheck is current
     * only for the pill generation that scheduled it.
     */
    internal fun overlayRecheckStillCurrent(
        capturedGeneration: Long,
        currentGeneration: Long,
        persistedRunning: Boolean
    ): Boolean = capturedGeneration == currentGeneration &&
        persistedRunning

    private fun scheduleOverlayRecheck(context: Context) {
        val appContext = context.applicationContext
        // Round 14 Area A P3-7: capture the pill generation.
        // The delayed rechecks judged only the persisted
        // running flag, which a stop+restart (or a
        // main<->group switch) sets true again — the OLD
        // pill's second recheck then stopped the NEW pill
        // whose overlay was still attaching.
        val capturedGeneration = generation
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.postDelayed({
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (overlayRecheckStillCurrent(
                    capturedGeneration, generation,
                    prefs.safeGetBoolean(KEY_IS_RUNNING, false)
                ) && !FloatingOverlayController.isOverlayShowing()
            ) {
                FloatingOverlayController.showOverlayViewsIfNeeded(appContext)
                // Round 3 Area A P3: if the overlay still is not
                // showing after the retry, this is an orphan — a
                // foreground service + running prefs with no bubble.
                // Tear it down instead of leaving it running forever.
                handler.postDelayed({
                    val prefs2 = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    if (overlayRecheckStillCurrent(
                            capturedGeneration, generation,
                            prefs2.safeGetBoolean(KEY_IS_RUNNING, false)
                        ) &&
                        _state.value.isRunning &&
                        !FloatingOverlayController.isOverlayShowing()
                    ) {
                        stopFloatingButtonIfGeneration(
                            appContext, capturedGeneration
                        )
                    }
                }, 500L)
            }
        }, 500L)
    }

    // Round 2 Area A P2-7: a half-started pill must leave nothing
    // behind — overlay attached but service failed (orphan bubble
    // with no foreground service), or service started but overlay
    // failed (foreground notification with no bubble). Tear down
    // both, whichever half succeeded.
    private fun cleanupFailedStart(appContext: Context) {
        runCatching { FloatingOverlayController.removeOverlayViews() }
        runCatching {
            appContext.stopService(Intent(appContext, FloatingCounterService::class.java))
        }
    }

    fun startFloatingButton(context: Context): Boolean =
        startFloatingButton(context, restorePriorOnFailure = true)

    private fun startFloatingButton(
        context: Context,
        restorePriorOnFailure: Boolean
    ): Boolean = WidgetAndFloatingBridge.withDeletionGuardLock {
        if (!canEnableFloatingButton(context)) {
            return@withDeletionGuardLock false
        }
        startFloatingButtonLocked(context, restorePriorOnFailure)
    }

    private fun startFloatingButtonLocked(
        context: Context,
        restorePriorOnFailure: Boolean
    ): Boolean {
        // Round 4 Area A P3: switching pills (group -> main) that
        // FAILED tore down the old pill too, leaving nothing running.
        // Remember the prior pill and restore it on failure.
        val priorState = _state.value
        bumpGeneration()
        val appContext = context.applicationContext
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_IS_RUNNING, true)
            .putString(KEY_TARGET_MODE, MODE_MAIN_WIRE)
            .remove(KEY_TARGET_GROUP_ID)
            .putBoolean(KEY_PENDING_PERMISSION, false)
            .remove(KEY_PENDING_MODE)
            .remove(KEY_PENDING_GROUP_ID)
            .apply()

        _state.value = FloatingBubbleUiState(
            isRunning = true,
            mode = FloatingTargetMode.MAIN,
            activeGroupId = null,
            activeGroupName = null,
            activeGroupTotal = 0L,
            sessionCount = 0L,
            flashingNumber = null,
            tapPulseTick = 0L,
            isDragging = false,
            isOverCloseTarget = false
        )

        var overlayAttached = false
        runCatching {
            overlayAttached = FloatingOverlayController.showOverlayViewsIfNeeded(appContext)
        }

        var serviceStarted = false
        runCatching {
            val serviceIntent = Intent(appContext, FloatingCounterService::class.java).apply {
                action = FloatingCounterService.ACTION_SHOW
            }
            ContextCompat.startForegroundService(appContext, serviceIntent)
            serviceStarted = true
        }

        if (!overlayAttached || !serviceStarted) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_IS_RUNNING, false).remove(KEY_TARGET_MODE).remove(KEY_TARGET_GROUP_ID).apply()
            _state.value = FloatingBubbleUiState()
            cleanupFailedStart(appContext)
            runCatching { OneCroreWidgetProvider.updateAllWidgetsState(appContext) }
            if (restorePriorOnFailure) restorePriorPill(appContext, priorState)
            return false
        } else {
            runCatching { OneCroreWidgetProvider.updateAllWidgetsState(appContext) }
            scheduleOverlayRecheck(appContext)
            return true
        }
    }

    // Round 4 Area A P3: bring back the pill that was running before
    // a failed switch (main <-> group). The retry itself does not
    // restore again, so a persistently failing start cannot loop.
    private fun restorePriorPill(appContext: Context, priorState: FloatingBubbleUiState) {
        if (!priorState.isRunning) return
        runCatching {
            if (priorState.mode == FloatingTargetMode.GROUP &&
                boundedFloatingGroupIdOrNull(
                    priorState.activeGroupId
                ) != null
            ) {
                val group = GroupRepository.getGroupById(
                    appContext, priorState.activeGroupId!!
                )
                if (group != null) {
                    startGroupFloatingButton(
                        appContext, group, restorePriorOnFailure = false
                    )
                }
            } else if (priorState.mode == FloatingTargetMode.MAIN) {
                startFloatingButton(appContext, restorePriorOnFailure = false)
            }
        }
    }

    fun startGroupFloatingButton(context: Context, group: GroupItem): Boolean =
        startGroupFloatingButton(context, group, restorePriorOnFailure = true)

    private fun startGroupFloatingButton(
        context: Context,
        group: GroupItem,
        restorePriorOnFailure: Boolean
    ): Boolean = WidgetAndFloatingBridge.withDeletionGuardLock {
        // Round 46 Area B F3: start judge, in the one
        // funnel every caller passes. A blank id
        // persisted a GROUP pill whose tap fell
        // through to the MAIN ledger; a mega id
        // persisted unbounded and restore read it
        // absent, stopping the pill it had started.
        if (boundedFloatingGroupIdOrNull(group.id) == null) {
            return@withDeletionGuardLock false
        }
        if (!canEnableFloatingButton(context)) {
            return@withDeletionGuardLock false
        }
        // Round 31 Area A F6: refuse a KNOWN non-member
        // here, inside the one start every caller
        // funnels through. restorePersistedFloatingMode
        // already guarded (R3-P2-24), but the pending-
        // permission return and the delete-failure
        // restore restarted the pill on a stale local
        // copy of a group the user is no longer in.
        // Unknown user id defers, as before.
        val userId = WidgetAndFloatingBridge
            .getStoredActiveUserId(context.applicationContext)
        if (isKnownNonMemberForGroupPill(userId, group)) {
            return@withDeletionGuardLock false
        }
        startGroupFloatingButtonLocked(context, group, restorePriorOnFailure)
    }

    /**
     * Round 31 Area A F6: true only when the user id
     * is known AND absent from the group's members.
     * Pure for tests.
     */
    internal fun isKnownNonMemberForGroupPill(
        userId: String?,
        group: GroupItem
    ): Boolean =
        WidgetAndFloatingBridge.boundedUidOrNull(userId)
            ?.let { clean ->
                group.members.none { it.userId == clean }
            } ?: false

    private fun startGroupFloatingButtonLocked(
        context: Context,
        group: GroupItem,
        restorePriorOnFailure: Boolean
    ): Boolean {
        val priorState = _state.value
        bumpGeneration()
        val appContext = context.applicationContext
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_IS_RUNNING, true)
            .putString(KEY_TARGET_MODE, MODE_GROUP_WIRE)
            .putString(KEY_TARGET_GROUP_ID, group.id)
            .putBoolean(KEY_PENDING_PERMISSION, false)
            .remove(KEY_PENDING_MODE)
            .remove(KEY_PENDING_GROUP_ID)
            .apply()

        _state.value = FloatingBubbleUiState(
            isRunning = true,
            mode = FloatingTargetMode.GROUP,
            activeGroupId = group.id,
            // Round 42 Area B N5: bounded name form
            // stored — refresh compares bounded to
            // bounded, never mega equality.
            activeGroupName = boundedNameForDisplay(group.name, ""),
            activeGroupTotal = group.effectiveGroupTotal,
            sessionCount = 0L,
            flashingNumber = null,
            tapPulseTick = 0L,
            isDragging = false,
            isOverCloseTarget = false
        )

        var overlayAttached = false
        runCatching {
            overlayAttached = FloatingOverlayController.showOverlayViewsIfNeeded(appContext)
        }

        var serviceStarted = false
        runCatching {
            val serviceIntent = Intent(appContext, FloatingCounterService::class.java).apply {
                action = FloatingCounterService.ACTION_SHOW
            }
            ContextCompat.startForegroundService(appContext, serviceIntent)
            serviceStarted = true
        }

        // Main floating button is now OFF -> ensure home-screen widget reflects OFF state
        if (!overlayAttached || !serviceStarted) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_IS_RUNNING, false).remove(KEY_TARGET_MODE).remove(KEY_TARGET_GROUP_ID).apply()
            _state.value = FloatingBubbleUiState()
            cleanupFailedStart(appContext)
            runCatching { OneCroreWidgetProvider.updateAllWidgetsState(appContext) }
            // Round 4 Area A P3: restore the pre-switch pill — but
            // not when it WAS this same group (that start just failed).
            val priorWasSameGroup = priorState.isRunning &&
                priorState.mode == FloatingTargetMode.GROUP &&
                priorState.activeGroupId == group.id
            if (restorePriorOnFailure && !priorWasSameGroup) {
                restorePriorPill(appContext, priorState)
            }
            return false
        } else {
            runCatching { OneCroreWidgetProvider.updateAllWidgetsState(appContext) }
            scheduleOverlayRecheck(appContext)
            return true
        }
    }

    /**
     * Restore the persisted pill target. Returns true only
     * when the pill is actually running afterwards — the
     * service stops itself on false instead of staying
     * foreground with no bubble (P3-7 gated restore).
     */
    internal fun restorePersistedFloatingMode(context: Context): Boolean {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.safeGetBoolean(KEY_IS_RUNNING, false)) return false
        if (!canEnableFloatingButton(appContext) ||
            !canDrawOverlays(appContext)
        ) {
            stopFloatingButton(appContext)
            return false
        }
        val savedMode = prefs.safeGetString(KEY_TARGET_MODE, MODE_MAIN_WIRE)
        // F5: length-judged before blank/lookup.
        val savedGroupId = boundedFloatingGroupIdOrNull(
            prefs.safeGetString(KEY_TARGET_GROUP_ID, null)
        )
        if (savedMode == MODE_GROUP_WIRE) {
            val group = savedGroupId?.let {
                GroupRepository.getGroupById(appContext, it)
            }
            // F5: absent id (over-cap/blank) falls into
            // the group-null stop below — never Main.
            // R3-P2-24: the group merely existing locally is not enough — the
            // user may have left on another device, or the group was deleted
            // server-side with a stale local copy. Only restore the pill for
            // a current member. When the user id is not known yet (no stored
            // active user), defer the decision to syncActiveGroupState instead
            // of stopping a pill that may still be valid.
            val userId = WidgetAndFloatingBridge.getStoredActiveUserId(appContext)
            val knownNonMember = group != null &&
                isKnownNonMemberForGroupPill(userId, group)
            if (group != null && !knownNonMember) {
                return startGroupFloatingButton(appContext, group)
            }
            stopFloatingButton(appContext)
            return false
        }
        return startFloatingButton(appContext)
    }

    // Round 17 Area A P3-6: stop runs under the same
    // deletion-guard lock as start. Start held the lock
    // for its whole check+attach, but stop took no lock:
    // a stop landing mid-start cleared prefs/state and
    // removed the overlay, then the start finished and
    // resurrected the pill (running prefs + service) the
    // user had just stopped — and the reverse order left
    // a foreground service with no bubble. The lock is
    // reentrant, so restorePriorPill / toggles nesting
    // start/stop inside it stay safe.
    fun stopFloatingButton(context: Context) =
        WidgetAndFloatingBridge.withDeletionGuardLock {
            stopFloatingButtonLocked(context)
        }

    private fun stopFloatingButtonLocked(context: Context) {
        bumpGeneration()
        val appContext = context.applicationContext
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_IS_RUNNING, false)
            .remove(KEY_TARGET_MODE)
            .remove(KEY_TARGET_GROUP_ID)
            .putBoolean(KEY_PENDING_PERMISSION, false)
            .remove(KEY_PENDING_MODE)
            .remove(KEY_PENDING_GROUP_ID)
            .apply()

        _state.value = FloatingBubbleUiState(
            isRunning = false,
            mode = FloatingTargetMode.MAIN,
            activeGroupId = null,
            activeGroupName = null,
            activeGroupTotal = 0L,
            sessionCount = 0L,
            flashingNumber = null,
            tapPulseTick = 0L,
            isDragging = false,
            isOverCloseTarget = false
        )

        runCatching {
            FloatingOverlayController.removeOverlayViews()
        }

        runCatching {
            val serviceIntent = Intent(appContext, FloatingCounterService::class.java)
            appContext.stopService(serviceIntent)
        }

        runCatching {
            OneCroreWidgetProvider.updateAllWidgetsState(appContext)
        }
    }

    /**
     * Round 18 Area A P3-4: a check-then-stop helper may
     * stop ONLY the pill it checked. The helpers below
     * read _state outside the lock, then stopped
     * unconditionally — a different pill (another group,
     * or Main) started in between was stopped by a check
     * that never saw it. Identity = mode + group + the
     * generation captured at check time, re-verified
     * inside the deletion-guard lock (the lock start/stop
     * take) before stopping.
     */
    internal fun shouldStopGroupPill(
        state: FloatingBubbleUiState,
        expectedGroupId: String?,
        expectedGeneration: Long,
        currentGeneration: Long
    ): Boolean =
        state.isRunning &&
            state.mode == FloatingTargetMode.GROUP &&
            state.activeGroupId == expectedGroupId &&
            expectedGeneration == currentGeneration

    /**
     * Round 19 Area A P3-1: capture state + generation as
     * ONE identity. The helpers/tap read _state first and
     * generation second, outside any lock — a stop+restart
     * of the SAME group landing between the two reads
     * paired the OLD pill's state with the NEW pill's
     * generation, so the in-lock re-verify matched and the
     * check stopped (or the tap acted on) a pill it never
     * saw. Start/stop bump + set state under the deletion-
     * guard lock, so capturing the pair under the same
     * lock is atomic: the pair always names one pill.
     */
    internal fun capturePillIdentity(
    ): Pair<FloatingBubbleUiState, Long> =
        WidgetAndFloatingBridge.withDeletionGuardLock {
            _state.value to generation
        }

    /** Stop only if [expectedGeneration] is still the
     *  running pill — check + stop in one lock section,
     *  so a restart landing between them is not stopped. */
    internal fun stopFloatingButtonIfGeneration(
        context: Context,
        expectedGeneration: Long
    ) {
        WidgetAndFloatingBridge.withDeletionGuardLock {
            if (generation == expectedGeneration) {
                stopFloatingButton(context)
            }
        }
    }

    fun stopGroupFloatingButtonIfActive(context: Context) {
        val (checked, checkedGeneration) = capturePillIdentity()
        if (!checked.isRunning ||
            checked.mode != FloatingTargetMode.GROUP
        ) {
            return
        }
        WidgetAndFloatingBridge.withDeletionGuardLock {
            if (shouldStopGroupPill(
                    _state.value, checked.activeGroupId,
                    checkedGeneration, generation
                )
            ) {
                stopFloatingButton(context)
            }
        }
    }

    fun onGroupRemovedOrLeft(context: Context, groupId: String) {
        val (checked, checkedGeneration) = capturePillIdentity()
        if (!checked.isRunning ||
            checked.mode != FloatingTargetMode.GROUP ||
            checked.activeGroupId != groupId
        ) {
            return
        }
        WidgetAndFloatingBridge.withDeletionGuardLock {
            if (shouldStopGroupPill(
                    _state.value, groupId,
                    checkedGeneration, generation
                )
            ) {
                stopFloatingButton(context)
            }
        }
    }

    fun syncActiveGroupState(context: Context, currentUserId: String? = null) {
        val (current, checkedGeneration) = capturePillIdentity()
        if (!current.isRunning || current.mode != FloatingTargetMode.GROUP) return
        val groupId = current.activeGroupId ?: return
        val appContext = context.applicationContext
        val group = GroupRepository.getGroupById(appContext, groupId)
        val isMember = currentUserId.isNullOrBlank() ||
            group?.members?.any { it.userId == currentUserId } == true
        if (group == null || !isMember) {
            // P3-4: re-verify identity inside the lock —
            // the registry read above is outside it, and a
            // newly started different pill must not be
            // stopped for this group's removal.
            WidgetAndFloatingBridge.withDeletionGuardLock {
                if (shouldStopGroupPill(
                        _state.value, groupId,
                        checkedGeneration, generation
                    )
                ) {
                    stopFloatingButton(appContext)
                }
            }
            return
        }
        val latestTotal = group.effectiveGroupTotal
        val boundedGroupName =
            boundedNameForDisplay(group.name, "")
        if (latestTotal != current.activeGroupTotal ||
            boundedGroupName != current.activeGroupName
        ) {
            _state.update {
                // P3-1: same-group restart since the capture
                // is a different pill — do not stamp the old
                // pill's registry snapshot onto it.
                if (generation == checkedGeneration &&
                    it.isRunning && it.mode == FloatingTargetMode.GROUP &&
                    it.activeGroupId == groupId
                ) {
                    it.copy(activeGroupName = boundedGroupName, activeGroupTotal = latestTotal)
                } else {
                    it
                }
            }
            runCatching {
                FloatingOverlayController.syncOverlayPresentation(appContext)
            }
        }
    }

    // Fix 172 (Round 10 L5-P2-2): the Home row used to check Main-only
    // (isMainRunning) — while a GROUP pill ran, Home showed OFF and this
    // toggle started MAIN, silently retargeting later taps from the group
    // to Main Durood. Mirror the widget ("any pill running"): if anything
    // runs, a tap stops it; Main starts only when nothing runs.
    // Round 17 Area A P3-6: toggle check+act is one locked
    // section — two rapid toggles (Home + widget) both saw
    // "not running" and both started, or a toggle's stop
    // raced another toggle's start.
    fun toggleFloatingButton(context: Context): Boolean =
        WidgetAndFloatingBridge.withDeletionGuardLock {
            if (isRunning(context)) {
                stopFloatingButton(context)
                false
            } else {
                requestEnableFloatingButton(context)
            }
        }

    fun toggleGroupFloatingButton(context: Context, group: GroupItem): Boolean =
        WidgetAndFloatingBridge.withDeletionGuardLock {
            if (isGroupRunning(group.id)) {
                stopFloatingButton(context)
                false
            } else {
                requestEnableGroupFloatingButton(context, group)
            }
        }

    /**
     * Records a tap on the active floating button:
     * - In MAIN mode: increments the floating session counter (1, 2, ..., 20, 21, ...), flashes that number,
     *   and writes +1 to the shared Room database + updates the widget + enqueues cloud sync.
     * - In GROUP mode: increments ONLY that specific MAIN_DUROOD group (+1) locally with batched Firestore sync,
     *   updates the live group total on the floating pill, and NEVER touches Main Durood, other groups, or custom zikr.
     */
    /** P3-6: tap completion ends the tapping surface's
     *  drag identity with its isDragging reset — a
     *  queued stale hover/end for that drag then finds
     *  no slot and cannot stop/un-drag the pill. Caller
     *  holds the deletion-guard lock and has verified
     *  the pill generation. Returns whether any drag
     *  slot remains live (the other surface). */
    private fun clearDragSlotOnTapCompletion(
        dragSurface: FloatingDragSurface?
    ): Boolean {
        if (dragSurface == null) {
            dragSlots.clear()
        } else {
            dragSlots.remove(dragSurface)
        }
        return dragSlots.isNotEmpty()
    }

    suspend fun onFloatingButtonTapped(
        context: Context,
        db: AppDatabase = AppDatabase.getInstance(context),
        userIdOverride: String? = null,
        todayKey: String = LocalDate.now().toString(),
        // P3-6: which surface tapped — its drag slot is
        // cleared on completion. Null (legacy/tests)
        // clears every slot, matching the isDragging
        // reset completion already did.
        dragSurface: FloatingDragSurface? = null
    ): Pair<Long, WidgetCountsSnapshot> {
        val appContext = context.applicationContext
        val (current, tapGeneration) = capturePillIdentity()
        // Round 2 Area A P3-15: a tap landing after stop (queued
        // overlay event, stale compose bubble) must not count — the
        // MAIN path incremented with no pill running.
        if (!current.isRunning) {
            return current.sessionCount to WidgetCountsSnapshot(
                // Round 41 Area A F3: mega override
                // reads as absent, never trim-copied
                // into the snapshot identity.
                userId = WidgetAndFloatingBridge
                    .boundedUidOrNull(userIdOverride)
                    .orEmpty(),
                todayCount = 0L, totalCount = 0L, accepted = false
            )
        }
        // Round 46 Area B F3: a GROUP pill with a
        // blank/mega id (legacy state) refuses the
        // tap — it used to fall through to the MAIN
        // path and count into the wrong ledger.
        if (current.mode == FloatingTargetMode.GROUP &&
            boundedFloatingGroupIdOrNull(
                current.activeGroupId
            ) == null
        ) {
            return current.sessionCount to WidgetCountsSnapshot(
                userId = WidgetAndFloatingBridge
                    .boundedUidOrNull(userIdOverride)
                    .orEmpty(),
                todayCount = 0L, totalCount = 0L, accepted = false
            )
        }
        if (current.mode == FloatingTargetMode.GROUP && !current.activeGroupId.isNullOrBlank()) {
            val groupId = current.activeGroupId
            val userId = WidgetAndFloatingBridge.resolveUserId(appContext, db, userIdOverride)
            // Round 7 Area A P1: group pill taps refuse during
            // account deletion (only the MAIN path was guarded,
            // via the bridge) — a group tap mid-delete wrote
            // into the registry/ledger the delete was leaving.
            if (WidgetAndFloatingBridge.isDeletionInProgress(appContext, userId)) {
                val snap = WidgetAndFloatingBridge.readCountsFromDatabase(
                    appContext, db, userIdOverride, todayKey
                )
                return current.activeGroupTotal to snap.copy(accepted = false)
            }
            val existingGroup = GroupRepository.getGroupById(appContext, groupId)
            if (existingGroup == null) {
                stopFloatingButtonIfGeneration(appContext, tapGeneration)
                // Round 2 Area A P2-5: accepted=false so the service
                // does not pulse/vibrate for a tap that never counted.
                val snap = WidgetAndFloatingBridge.readCountsFromDatabase(appContext, db, userIdOverride, todayKey)
                return 0L to snap.copy(accepted = false)
            }
            if (existingGroup.members.none { it.userId == userId }) {
                stopFloatingButtonIfGeneration(appContext, tapGeneration)
                val snap = WidgetAndFloatingBridge.readCountsFromDatabase(appContext, db, userIdOverride, todayKey)
                return 0L to snap.copy(accepted = false)
            }
            val profileName = runCatching {
                db.userProfileDao().getProfile(userId)?.displayName
            }.getOrNull()
            val memberName = existingGroup.members.firstOrNull { it.userId == userId }?.displayName
            // Round 42 Area B N5: length before blank.
            val displayName = boundedNonBlankOrNull(profileName)
                ?: boundedNonBlankOrNull(memberName)
                ?: "Friend"

            // Round 17 Area A P2: the group tap's check+write
            // runs under deletionWriteMutex, like the MAIN
            // widget tap. The deletion check above and the
            // adjust's own deletionBlocked re-check were both
            // check-then-write with nothing beginAccountDeletion
            // waits for: the guard could commit between the
            // re-check and the registry/ledger write, and the
            // tap wrote into the account being wiped (dirty
            // flag + batch counter included). Holding the
            // mutex across re-check + adjust + dirty/batch
            // marks means the tap either lands wholly before
            // the guard (and is wiped with the account) or
            // sees it and refuses. Identity is re-verified
            // inside too — a sign-out/switch while queued
            // must not write under the old uid.
            // Round 18 Area A P2-1: the adjust's wait for
            // groupWriteMutex is BOUNDED (lockWaitMillis) —
            // slow group ops hold that mutex across network
            // calls, and queueing unboundedly here held
            // deletionWriteMutex with them, freezing
            // beginAccountDeletion's bounded wait on the
            // main thread and failing the delete. A busy
            // group refuses this tap instead.
            var batchThresholdReached = false
            val adjustResult =
                WidgetAndFloatingBridge.deletionWriteMutex.withLock {
                    if (WidgetAndFloatingBridge.isDeletionInProgress(
                            appContext, userId
                        ) ||
                        !WidgetAndFloatingBridge
                            .widgetTapIdentityStillValid(
                                userId = userId,
                                identity = WidgetAndFloatingBridge
                                    .firebaseIdentity(),
                                signedOut = WidgetAndFloatingBridge
                                    .isSignedOut(appContext),
                                storedActiveUserId =
                                    WidgetAndFloatingBridge
                                        .getStoredActiveUserId(appContext)
                            )
                    ) {
                        Result.failure(
                            IllegalStateException(
                                "Account deletion in progress — please wait."
                            )
                        )
                    } else {
                        // R3-P2-28: dispatch the tap by group
                        // type. Custom-zikr groups have their
                        // own adjust path
                        // (incrementCustomZikrGroup) with its
                        // own timestamp handling; routing them
                        // through the Main-Durood adjust
                        // bypassed it.
                        val result =
                            if (existingGroup.type ==
                                GroupType.CUSTOM_ZIKR
                            ) {
                                GroupRepository
                                    .incrementCustomZikrGroup(
                                        context = appContext,
                                        userId = userId,
                                        displayName = displayName,
                                        groupId = groupId,
                                        delta = 1L,
                                        todayDateKey = todayKey,
                                        pushToCloud = false,
                                        // Round 18 Area A P2-1:
                                        // bounded group-lock
                                        // wait under the
                                        // deletion mutex — a
                                        // slow group op must
                                        // not wedge account
                                        // deletion behind
                                        // this tap.
                                        lockWaitMillis =
                                            GroupRepository
                                                .FLOATING_TAP_GROUP_LOCK_WAIT_MILLIS
                                    )
                            } else {
                                GroupRepository.adjustMainGroupCount(
                                    context = appContext,
                                    userId = userId,
                                    displayName = displayName,
                                    groupId = groupId,
                                    delta = 1L,
                                    todayDateKey = todayKey,
                                    pushToCloud = false,
                                    // Round 18 Area A P2-1:
                                    // bounded group-lock wait
                                    // (see the custom-zikr
                                    // twin above).
                                    lockWaitMillis =
                                        GroupRepository
                                            .FLOATING_TAP_GROUP_LOCK_WAIT_MILLIS
                                )
                            }
                        if (result.isSuccess) {
                            GroupRepository.markGroupDirtyForSync(
                                appContext, groupId, userId
                            )
                            batchThresholdReached =
                                GroupRepository
                                    .recordFloatingTapForGroupBatchSync(
                                        appContext
                                    )
                        }
                        result
                    }
                }

            // R3-P2-17(b): a failed adjust must not bump the session count or
            // pulse as if the tap counted — return the last good total with
            // the state untouched (same early-return pattern as the
            // null/non-member cases above).
            if (adjustResult.isFailure) {
                val snap = WidgetAndFloatingBridge.readCountsFromDatabase(
                    appContext, db, userIdOverride, todayKey
                )
                // Round 2 Area A P2-5: accepted=false — no pulse, no
                // vibrate for a failed group tap.
                return existingGroup.effectiveGroupTotal to snap.copy(accepted = false)
            }

            val updatedGroup = adjustResult.getOrNull() ?: existingGroup
            if (adjustResult.isSuccess) {
                // Dirty/batch marks already landed inside the
                // deletion mutex above (P2).
                SyncWorker.enqueueWhenOnline(appContext)
                if (batchThresholdReached &&
                    NetworkMonitor.isCurrentlyOnline(appContext)
                ) {
                    groupSyncScope.launch {
                        runCatching {
                            GroupRepository.flushDirtyGroupsToCloud(appContext, userId)
                        }
                    }
                }
                // Fix 242 (2 Dec 2026): debounced flush — see the field above.
                // Each tap re-arms it; the flush runs 1.5s after the last tap
                // of a burst (and the 100-tap immediate flush above stays as
                // the backstop for long uninterrupted tapping). A failed flush
                // keeps the dirty flag + batch counter, so SyncWorker still
                // carries the taps later.
                floatingFlushDebounceJob?.cancel()
                floatingFlushDebounceJob = groupSyncScope.launch {
                    delay(FLOATING_FLUSH_DEBOUNCE_MILLIS)
                    if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                        runCatching {
                            GroupRepository.flushDirtyGroupsToCloud(appContext, userId)
                        }
                    }
                }
            }

            val updatedTotal = updatedGroup.effectiveGroupTotal
            // Round 3 Area A P2-6: the tap counted (group write above
            // landed), but if the pill was stopped/switched while it
            // was in flight, completion must not resurrect/retarget
            // state. Only the same generation updates the UI state.
            // Round 20 Area A P3-3: the generation check sits
            // INSIDE the update mutation, under the lock
            // start/stop bump under — checking before the
            // update let a stop+restart of the same group
            // land between check and mutation, and the old
            // tap's session/pulse stamped onto the new pill.
            WidgetAndFloatingBridge.withDeletionGuardLock {
                // P3-6: clear this surface's drag slot
                // with the completion (generation-gated).
                val dragRemains =
                    if (generation == tapGeneration) {
                        clearDragSlotOnTapCompletion(dragSurface)
                    } else {
                        dragSlots.isNotEmpty()
                    }
                // S-P3-3: atomic increment — the old read-modify-write
                // could lose a tap when two taps landed at once.
                _state.update {
                    if (generation != tapGeneration ||
                        !it.isRunning || it.mode != FloatingTargetMode.GROUP ||
                        it.activeGroupId != updatedGroup.id
                    ) {
                        it
                    } else {
                        it.copy(
                            activeGroupName = boundedNameForDisplay(
                                updatedGroup.name, ""
                            ),
                            activeGroupTotal = updatedTotal,
                            sessionCount = it.sessionCount + 1L,
                            flashingNumber = null,
                            tapPulseTick = it.tapPulseTick + 1L,
                            isDragging = dragRemains,
                            isOverCloseTarget = false
                        )
                    }
                }
            }
            runCatching {
                FloatingOverlayController.syncOverlayPresentation(appContext)
            }
            val readOnlyMainSnapshot = WidgetAndFloatingBridge.readCountsFromDatabase(
                context = appContext,
                db = db,
                userIdOverride = userIdOverride,
                todayKey = todayKey
            )
            return updatedTotal to readOnlyMainSnapshot
        }

        val snapshot = WidgetAndFloatingBridge.incrementCountAndSync(
            context = appContext,
            delta = 1L,
            db = db,
            userIdOverride = userIdOverride,
            todayKey = todayKey
        )
        // Round 1 Area A: a refused tap (signed out / no real user)
        // must not bump the session count or flash as if it counted —
        // the bridge wrote nothing. Return the unchanged session count;
        // the service checks snapshot.accepted before flashing.
        if (!snapshot.accepted) {
            return _state.value.sessionCount to snapshot
        }
        // Round 3 Area A P2-6: same generation guard as the group
        // path — a tap landing after stop/switch counted in Room but
        // must not resurrect the pill or flash on the new one.
        // Round 20 Area A P3-3: check inside the mutation
        // under the start/stop lock (group twin above) —
        // the pre-check raced a stop+restart landing
        // between it and updateAndGet.
        // S-P3-3: atomic increment via updateAndGet — the returned count
        // is the one actually committed, so rapid taps can no longer
        // compute the same nextSessionCount twice.
        val updatedState =
            WidgetAndFloatingBridge.withDeletionGuardLock {
                // P3-6: clear this surface's drag slot
                // with the completion (generation-gated).
                val dragRemains =
                    if (generation == tapGeneration) {
                        clearDragSlotOnTapCompletion(dragSurface)
                    } else {
                        dragSlots.isNotEmpty()
                    }
                _state.updateAndGet {
                    if (generation != tapGeneration ||
                        !it.isRunning ||
                        it.mode != FloatingTargetMode.MAIN
                    ) {
                        it
                    } else {
                        it.copy(
                            sessionCount = it.sessionCount + 1L,
                            flashingNumber = it.sessionCount + 1L,
                            isDragging = dragRemains,
                            isOverCloseTarget = false
                        )
                    }
                }
            }
        val nextSessionCount = updatedState.sessionCount
        return nextSessionCount to snapshot
    }

    fun onFlashFinished(
        expectedNumber: Long? = null,
        expectedGeneration: Long? = null
    ) {
        // Round 3 Area A P3: atomic — the read-copy-write could clear
        // a newer tap's flash (or resurrect a stopped pill's fields).
        // Round 20 Area A P3-3: generation checked inside
        // the mutation under the start/stop lock — a flash
        // timer from a stopped pill cleared the restarted
        // pill's flash when the numbers happened to match.
        WidgetAndFloatingBridge.withDeletionGuardLock {
            _state.update {
                if ((expectedGeneration == null ||
                        generation == expectedGeneration) &&
                    (expectedNumber == null ||
                        it.flashingNumber == expectedNumber)
                ) {
                    it.copy(flashingNumber = null)
                } else {
                    it
                }
            }
        }
    }

    /** P3-6: start a drag on [surface]; returns its
     *  unique token (null when no pill is running).
     *  The other surface's live drag is untouched. */
    fun onDragStarted(
        surface: FloatingDragSurface =
            FloatingDragSurface.OVERLAY
    ): Long? =
        WidgetAndFloatingBridge.withDeletionGuardLock {
            // P3-3: capture the dragging pill's
            // generation and set the drag state in one
            // lock section (the old read-copy-write
            // could resurrect a stopped pill's fields
            // onto its replacement).
            if (!_state.value.isRunning) {
                return@withDeletionGuardLock null
            }
            val token = ++nextDragToken
            dragSlots[surface] = DragIdentity(token, generation)
            _state.update {
                if (it.isRunning) {
                    it.copy(
                        isDragging = true,
                        isOverCloseTarget = false
                    )
                } else {
                    it
                }
            }
            token
        }

    fun onDragTargetHoverChanged(
        hovered: Boolean,
        surface: FloatingDragSurface =
            FloatingDragSurface.OVERLAY,
        token: Long? = null
    ) {
        WidgetAndFloatingBridge.withDeletionGuardLock {
            if (!dragTokenApplies(
                    dragSlots[surface], token, generation
                )
            ) {
                return@withDeletionGuardLock
            }
            _state.update {
                if (it.isRunning && it.isDragging &&
                    it.isOverCloseTarget != hovered
                ) {
                    it.copy(isOverCloseTarget = hovered)
                } else {
                    it
                }
            }
        }
    }

    fun onDragEnded(
        context: Context,
        droppedOnClose: Boolean,
        surface: FloatingDragSurface =
            FloatingDragSurface.OVERLAY,
        token: Long? = null
    ): Boolean =
        WidgetAndFloatingBridge.withDeletionGuardLock {
            // P3-3/P3-6: only the surface+token that
            // started a drag may end it, on the pill
            // generation that started it. A stale drag
            // ending over the close target stopped
            // whatever pill was running by then; a stale
            // plain end un-dragged the new pill mid-drag;
            // one surface's end cleared the other's drag.
            if (!dragTokenApplies(
                    dragSlots[surface], token, generation
                )
            ) {
                return@withDeletionGuardLock false
            }
            dragSlots.remove(surface)
            if (!_state.value.isRunning) {
                return@withDeletionGuardLock false
            }
            if (droppedOnClose) {
                stopFloatingButton(context)
                return@withDeletionGuardLock true
            }
            val dragRemains = dragSlots.isNotEmpty()
            _state.update {
                it.copy(
                    isDragging = dragRemains,
                    isOverCloseTarget = false
                )
            }
            false
        }

    /**
     * Round 15 Area A P3-7: clamp a bubble offset inside
     * its stage for the bubble's CURRENT size. Dragging
     * clamped, but a resize (group pill widening as the
     * total grows, mode switch) or a stage shrink
     * (rotation) left the offset past the edge — the
     * bubble sat partly or wholly off-screen until the
     * next drag. Non-finite input resolves to 0.
     */
    internal fun clampBubbleOffsetPx(
        offsetPx: Float,
        stagePx: Float,
        bubblePx: Float
    ): Float {
        if (!offsetPx.isFinite()) return 0f
        val maxOffset = (stagePx - bubblePx)
            .takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
        return offsetPx.coerceIn(0f, maxOffset)
    }

    fun isBubbleOverCloseTarget(
        bubbleCenterX: Float,
        bubbleCenterY: Float,
        targetCenterX: Float,
        targetCenterY: Float,
        hitRadiusPx: Float
    ): Boolean {
        if (hitRadiusPx <= 0f) return false
        val dx = bubbleCenterX - targetCenterX
        val dy = bubbleCenterY - targetCenterY
        return (dx * dx + dy * dy) <= (hitRadiusPx * hitRadiusPx)
    }

    fun resetForTest(context: Context) {
        WidgetAndFloatingBridge.withDeletionGuardLock {
            bumpGeneration()
        }
        overlayPermissionOverrideForTest = null
        runCatching { FloatingOverlayController.removeOverlayViews() }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        _state.value = FloatingBubbleUiState()
    }
}
