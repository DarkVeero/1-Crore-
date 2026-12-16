package com.example.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import com.example.R
import com.example.MAX_ERROR_DETAIL_CHARS
import com.example.boundedStrippedNameCore
import com.example.capErrorDetailText
import com.example.capErrorDetailTextOrNull
import com.example.composeCappedWithSuffix
import com.example.joinWarningsCapped
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementOwnerConfig
import com.example.data.DuroodRepository
import com.example.groups.GroupLogic
import com.example.notifications.ReminderScheduler
import com.example.ui.BackupTransferState
import com.example.ui.MainUiState
import com.example.ui.auth.mapFirebaseAuthError
import com.example.ui.auth.runAuthWithTimeout
import com.example.ui.auth.signOutUser
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.ScheduleAnnouncementDialog
import com.example.ui.components.WhiteBorderPillButton
import com.example.ui.components.formatNumber
import com.example.ui.components.formatEstimatedDuration
import com.example.ui.components.settingsSyncStatusLine
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.appOutlinedTextFieldColors
import com.example.update.AppUpdateManager
import com.google.firebase.Firebase
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.tasks.await
import java.time.LocalDate
import java.util.Locale
import kotlin.math.ceil

// Round 10 Area A P3-3: confirmed Settings operations (delete
// handoff, export generation/write, restore read, change
// password) run on this process scope, never the composition
// scope — leaving Settings used to cancel them silently mid-way
// (a confirmed delete simply never happened). Results that need
// the UI land in VM-held state / notices on return.
private val settingsAppScope =
    CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/**
 * Round 17 Area A P3-8: user-facing error detail with a
 * fallback — localizedMessage is null for many IO /
 * provider exceptions, and the notices read
 * "Backup export failed: null".
 *
 * Round 37 Area A F1: capped at this choke point — a
 * SAF/provider message, or a BackupCodec
 * require-message embedding a corrupt row's name /
 * dateKey whole, was rendered entire in the sticky
 * Settings banner and spoken entire by TalkBack.
 * The codec messages themselves are unchanged; only
 * the rendered detail is bounded (ellipsis-marked).
 */
internal fun settingsErrorDetail(error: Throwable?): String =
    capErrorDetailTextOrNull(error?.localizedMessage)
        ?: capErrorDetailTextOrNull(error?.message)
        ?: "unknown error"

/**
 * Round 23 Area A P3: dismissing the Settings banner
 * clears ONLY the source that was shown. The banner
 * shows the local notice in preference to the status
 * message, so a status arriving underneath a local
 * notice is still unseen — the X used to clear both
 * and wipe it, while the auto-dismiss timer already
 * cleared the shown source only. Timer and X now share
 * this one rule; after the shown source clears, the
 * other (if any) becomes the banner and gets its own
 * timer / X.
 *
 * Round 24 Area A F2: the status side is generation-
 * guarded too — dismissing the shown status clears
 * only that generation, never a same-text replacement
 * that arrived under/after it.
 */
internal fun dismissSettingsBanner(
    shownLocalNotice: String?,
    shownGeneration: Long,
    shownStatusGeneration: Long,
    clearNoticeIfCurrent: (String, Long) -> Unit,
    clearStatusMessageIfCurrent: (Long) -> Unit
) {
    if (shownLocalNotice != null) {
        clearNoticeIfCurrent(shownLocalNotice, shownGeneration)
    } else {
        clearStatusMessageIfCurrent(shownStatusGeneration)
    }
}

/**
 * Round 47 Area A F1: the export outcome notice
 * shown when the picker RETURNS — base result
 * ("Backup saved successfully." / failure / cancel
 * has no base) joined with the quarantine
 * warnings carried from generation. Whole
 * warnings survive while they fit the banner cap;
 * past it joinWarningsCapped summarizes the tail
 * ("+N more warning(s)") instead of truncating
 * mid-sentence or dropping it silently. Pure for
 * tests.
 */
internal fun exportNoticeWithWarnings(
    base: String?,
    warnings: List<String>
): String? = joinWarningsCapped(
    listOfNotNull(base) + warnings
)

/**
 * Round 47 Area A F1: cap for a composed export
 * FAILURE base when warnings must still join it —
 * the warnings' joined length (plus the joining
 * space) is reserved out of the banner cap, so
 * the cause detail absorbs the cut inside
 * composeCappedWithSuffix and both the kept-vs-
 * damaged suffix (Round 38 F2) and the warnings
 * survive whole. No warnings = the full cap,
 * byte-identical to before. Pure for tests.
 */
internal fun exportFailureBaseCap(
    warnings: List<String>
): Int {
    val joined = joinWarningsCapped(warnings)
        ?: return MAX_ERROR_DETAIL_CHARS
    return (MAX_ERROR_DETAIL_CHARS - joined.length - 1)
        .coerceAtLeast(0)
}

@Composable
fun SettingsScreen(
    uiState: MainUiState,
    onUpdateDisplayName: (String) -> Boolean,
    onUpdatePlan: (Int) -> Unit,
    onUpdateReminders: (Boolean, Int, Int, Int, Int) -> Unit,
    onSyncNow: () -> Unit,
    onClearStatusMessage: (Long) -> Unit,
    // Round 47 Area A F1: the export OUTCOME (JSON
    // + quarantine warnings), not bare JSON — the
    // warnings join the picker-return notice.
    onExportBackupJson:
        suspend () -> DuroodRepository.ExportOutcome,
    // Round 31 Area A F9: returns whether the restore
    // was ACCEPTED — a refusal (sign-out/delete/claim)
    // must keep the picked file for retry.
    onRestoreBackupJson: (String) -> Boolean,
    onDeleteAccount: ((() -> Unit) -> Unit) -> Unit,
    onVerifyPasswordForDelete: (suspend (String) -> Result<Unit>)? = null,
    userEmail: String? = null,
    onScheduleAnnouncement: (AnnouncementItem) -> Unit = {},
    // R4-D9: the daily announcement cap is a real owner setting (3..5/day).
    announcementDailyCap: Int = AnnouncementFrequencyStore.DEFAULT_DAILY_CAP,
    onAnnouncementDailyCapChange: (Int) -> Unit = {},
    // Round 1 P2-4: announcements saved on this phone but not yet published
    // to the cloud. Shown persistently until the retry sends them.
    pendingAnnouncementCount: Int = 0,
    // Fix R5-A-P2-1 (Round 5): open the list of scheduled-future
    // announcements, where the owner can edit or cancel before firing.
    onOpenScheduledAnnouncements: () -> Unit = {},
    // Fix R5-U-P3-4 (Round 5): the parent (AppNavigation) already
    // computes this per recomposition — hoist it in instead of a second
    // remember-once copy here, so the two can never disagree while
    // Settings is composed. Null keeps the local computation (tests).
    hasPasswordLinkedOverride: Boolean? = null,
    // Round 10 Area A P3-2: VM-held export/restore transfer state
    // (survives rotation/navigation). Null = local holder (tests).
    backupTransferState: BackupTransferState? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    var showNameDialog by remember { mutableStateOf(false) }
    var showPlanDialog by remember { mutableStateOf(false) }
    var showChangePasswordDialog by remember { mutableStateOf(false) }
    var editingReminderSlot by remember { mutableStateOf<Int?>(null) }
    var showLogoutDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showScheduleAnnouncementDialog by remember { mutableStateOf(false) }
    // Fix 166 (Round 10 L4-P2-2): dismisses the "scheduled time passed
    // while offline" notice for this Settings visit; the ids themselves
    // are cleared from prefs, so it stays gone.
    var missedWindowNoticeDismissed by remember { mutableStateOf(false) }
    // Round 9 Area A P2/P3 + Round 10 Area A P3-2/P3-3: export
    // generation/write and the restore read run on the app scope
    // above, and their in-flight state + payloads live in the
    // VM-held BackupTransferState — rotation with the picker open
    // used to lose the export bytes (empty file, no error) and
    // leaving Settings cancelled the operations silently. Logout
    // stays blocked for the whole operation.
    val transfer = backupTransferState ?: remember { BackupTransferState() }
    val pendingRestoreJson by transfer.pendingRestoreJson.collectAsState()
    val exportInFlightLocal by transfer.exportInFlight.collectAsState()
    val restoreReadInFlight by transfer.restoreReadInFlight.collectAsState()
    val exportPickerPending by transfer.exportPickerPending.collectAsState()
    // Round 11 Area A P3-1: notice is VM-held (transfer), so
    // app-scope results landing after navigation away are
    // still shown on return instead of dying with remember.
    val localNotice by transfer.notice.collectAsState()
    // Round 12 Area A P3-11: generation keys the banner timer
    // (same-text replacement restarts it) and the clear.
    val localNoticeGeneration by transfer.noticeGeneration.collectAsState()
    val deleteConfirmInFlight by transfer.deleteConfirmInFlight.collectAsState()
    fun setLocalNotice(message: String?) = transfer.setNotice(message)
    // Round 11 Area A P2-3: deleteConfirmInFlight covers the
    // credential-clear window before the VM delete fence.
    val logoutBlocked = uiState.isDeletingAccount ||
        deleteConfirmInFlight ||
        uiState.isRestoringBackup || uiState.isExportingBackup ||
        uiState.isSigningOut ||
        exportInFlightLocal || restoreReadInFlight
    // Round 29 Area A F2: profile/plan/reminder saves
    // and manual sync are refused by the VM while
    // deleting / signing out (launchSafe fence) — the
    // controls must present DISABLED in that window
    // (Round 28 pattern), not as enabled silent
    // no-ops, and an already-open dialog must not
    // close as if it saved.
    val saveBlocked = uiState.isDeletingAccount ||
        deleteConfirmInFlight || uiState.isSigningOut
    val saveBlockedMessage = if (uiState.isSigningOut &&
        !uiState.isDeletingAccount && !deleteConfirmInFlight
    ) {
        "Signing out — please wait."
    } else {
        "Account deletion in progress — please wait."
    }
    val logoutBlockedSubtitle = when {
        uiState.isSigningOut ->
            "Signing out — please wait"
        uiState.isDeletingAccount || deleteConfirmInFlight ->
            "Account deletion in progress — please wait"
        uiState.isRestoringBackup || restoreReadInFlight ->
            "Backup restore in progress — please wait"
        else -> "Backup export in progress — please wait"
    }
    val effectiveEmail = remember(userEmail) {
        userEmail ?: runCatching { Firebase.auth.currentUser?.email }.getOrNull().orEmpty()
    }
    val isOwnerToolsVisible = remember(context, effectiveEmail) {
        AnnouncementOwnerConfig.isOwnerUnlocked(context, effectiveEmail)
    }
    // Fix R5-U-P3-4 (Round 5): use the parent's value when given —
    // the remember-once copy used to disagree with the parent's
    // per-recomposition value while Settings was composed. It stays a
    // var: the change-password dialog sets it true on success.
    var hasPasswordLinked by remember(hasPasswordLinkedOverride) {
        mutableStateOf(
            hasPasswordLinkedOverride ?: (Firebase.auth.currentUser?.providerData?.any {
                it.providerId == EmailAuthProvider.PROVIDER_ID
            } == true)
        )
    }

    val profile = uiState.profile
    val remindersEnabled = profile?.remindersEnabled ?: true
    // Round 40 Area A F7: coerce corrupt stored
    // reminder times at read — 13:90 rendered as
    // "1:90 PM" and rode into the picker / re-save.
    val r1Hour = profile?.reminder1Hour?.coerceIn(0, 23) ?: 18
    val r1Min = profile?.reminder1Minute?.coerceIn(0, 59) ?: 0
    val r2Hour = profile?.reminder2Hour?.coerceIn(0, 23) ?: 21
    val r2Min = profile?.reminder2Minute?.coerceIn(0, 59) ?: 0

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            onUpdateReminders(true, r1Hour, r1Min, r2Hour, r2Min)
        } else {
            // Round 1 Area A: denying the permission must not turn the
            // reminders setting itself off — the warning row below
            // already explains notifications are blocked, and granting
            // later should find the setting as the user left it.
            setLocalNotice("Notification permission denied — enable it in Android settings for reminders.")
        }
    }

    // Round 12 Area A P3-10: a launcher throw (no activity
    // resolves the intent) used to crash the tap / strand
    // state. Every picker/permission launch below is caught
    // and surfaced as a notice instead.
    fun launchNotificationPermission() {
        try {
            notificationPermLauncher.launch(
                Manifest.permission.POST_NOTIFICATIONS
            )
        } catch (e: Exception) {
            setLocalNotice(
                "Could not open the notification permission " +
                    "request: ${settingsErrorDetail(e)}"
            )
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        // Round 9 Area A P3: the bytes were generated BEFORE
        // the picker launched (see the Export button) — picking
        // an existing file truncates it immediately, so a
        // generation failure/cancel after the pick used to
        // destroy the previous backup. Only the write remains.
        // Round 47 Area A F1: bytes + quarantine
        // warnings taken together; every return path
        // below shows the warnings in its notice.
        val payload = transfer.takeExportPayload()
        val bytes = payload.bytes
        val exportWarnings = payload.warnings
        if (uri == null) {
            // User cancelled the picker — no file was
            // chosen. Round 47 Area A F1: the
            // quarantine warning still shows (it used
            // to die with the pre-picker status);
            // no warnings = the old silent cancel.
            transfer.finishExport()
            exportNoticeWithWarnings(null, exportWarnings)
                ?.let { setLocalNotice(it) }
        } else if (bytes.isEmpty()) {
            // Round 10 Area A P3-2: a file WAS chosen (and
            // truncated by the picker) but the bytes are gone
            // (process death while the picker was open). Say so —
            // this used to leave an empty file with no error.
            transfer.finishExport()
            setLocalNotice(
                exportNoticeWithWarnings(
                    "Backup export failed: the backup " +
                        "data was lost. Please export again.",
                    exportWarnings
                )
            )
        } else {
            settingsAppScope.launch {
                try {
                    // Round 15 Area A P3-9: verified write
                    // with previous-backup rollback. SAF
                    // CreateDocument gives one uri and no
                    // directory grant, so temp+rename is
                    // impossible here; BackupFileWriter
                    // holds the previous content, writes,
                    // reads back byte-for-byte, and restores
                    // the previous backup on failure.
                    val outcome = withContext(Dispatchers.IO) {
                        com.example.data.BackupFileWriter
                            .writeVerified(
                                bytes = bytes,
                                openInput = {
                                    context.contentResolver
                                        .openInputStream(uri)
                                },
                                openOutput = {
                                    context.contentResolver
                                        .openOutputStream(uri)
                                }
                            )
                    }
                    // Round 47 Area A F1: warnings
                    // join the result notice; failure
                    // bases compose under a reserved
                    // cap so suffix + warnings survive.
                    val failureBaseCap =
                        exportFailureBaseCap(exportWarnings)
                    setLocalNotice(
                        exportNoticeWithWarnings(
                        when (outcome) {
                            is com.example.data.BackupFileWriter
                                .Outcome.Written ->
                                "Backup saved successfully."
                            // Round 38 Area A F2: suffix-
                            // aware composition — the
                            // cause detail absorbs the
                            // cap, so the kept-vs-damaged
                            // suffix always survives the
                            // banner's whole-string cap
                            // (a long cause used to eat
                            // exactly that distinction).
                            is com.example.data.BackupFileWriter
                                .Outcome.FailedPreviousRestored ->
                                composeCappedWithSuffix(
                                    prefix =
                                        "Backup export failed: ",
                                    detail = settingsErrorDetail(
                                        outcome.cause
                                    ),
                                    suffix = " Your previous " +
                                        "backup in that file " +
                                        "was kept.",
                                    maxChars = failureBaseCap
                                )
                            is com.example.data.BackupFileWriter
                                .Outcome.FailedPreviousLost ->
                                composeCappedWithSuffix(
                                    prefix =
                                        "Backup export failed: ",
                                    detail = settingsErrorDetail(
                                        outcome.cause
                                    ),
                                    suffix = " The file you " +
                                        "chose may be damaged " +
                                        "— please export again " +
                                        "to a new file.",
                                    maxChars = failureBaseCap
                                )
                            // Round 16 Area A P2-4: previous
                            // backup unreadable, or the file
                            // read empty (new file OR picker
                            // already truncated the previous
                            // backup) — never claim it was kept.
                            is com.example.data.BackupFileWriter
                                .Outcome.FailedPreviousUnknown ->
                                composeCappedWithSuffix(
                                    prefix =
                                        "Backup export failed: ",
                                    detail = settingsErrorDetail(
                                        outcome.cause
                                    ),
                                    suffix = " Your previous " +
                                        "backup in that file " +
                                        "could not be checked " +
                                        "and may not have been " +
                                        "kept — please export " +
                                        "again to a new file.",
                                    maxChars = failureBaseCap
                                )
                        },
                        exportWarnings
                        )
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Round 47 Area A F1: cause detail
                    // absorbs the reserved warning cap.
                    val prefix = "Backup export failed: "
                    val detailBudget =
                        (exportFailureBaseCap(exportWarnings) -
                            prefix.length).coerceAtLeast(0)
                    setLocalNotice(
                        exportNoticeWithWarnings(
                            prefix + capErrorDetailText(
                                settingsErrorDetail(e),
                                detailBudget.coerceAtLeast(1)
                            ),
                            exportWarnings
                        )
                    )
                } finally {
                    transfer.finishExport()
                }
            }
        }
    }

    // Round 10 Area A P3-3: generation finished while Settings
    // was not composed — launch the picker now that it is back.
    LaunchedEffect(exportPickerPending) {
        if (exportPickerPending && transfer.pendingExportBytes != null) {
            transfer.exportPickerPending.value = false
            try {
                // Round 15 Area A P3-9: time in the
                // suggested name — a same-day re-export no
                // longer defaults to replacing the earlier
                // backup file.
                val exportTime = java.time.LocalTime.now()
                    .format(
                        java.time.format.DateTimeFormatter
                            .ofPattern("HHmmss")
                    )
                exportLauncher.launch(
                    "1crore_backup_${uiState.currentDate}" +
                        "_$exportTime.json"
                )
            } catch (e: Exception) {
                // Round 12 Area A P3-10: no document provider
                // resolved the picker — the export claim (and
                // the logout block on it) was stranded forever
                // with the bytes held. Release + say so.
                // Round 47 Area A F1: the quarantine
                // warnings join this notice too.
                val launchWarnings =
                    transfer.takeExportPayload().warnings
                transfer.finishExport()
                setLocalNotice(
                    exportNoticeWithWarnings(
                        "Backup export failed: could not " +
                            "open the file picker. Please " +
                            "try again.",
                        launchWarnings
                    )
                )
            }
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            // Round 12 Area A P2-3: claim a generation for
            // this pick. A second pick supersedes this read;
            // only the latest claim may stash JSON / notice /
            // clear the in-flight flag, so a slower first
            // file can no longer overwrite the second pick.
            val restoreClaim = transfer.claimRestoreRead()
            // Round 13 Area A P3-4: -1 = a delete-confirm is
            // in flight; the pick must not stash a restore
            // mid-delete. Round 17 Area A P3-4: -1 also while
            // an export runs (mutual fence).
            if (restoreClaim < 0L) {
                setLocalNotice(
                    "Another account operation is in progress - " +
                        "restore was not read. Please try again."
                )
                return@rememberLauncherForActivityResult
            }
            settingsAppScope.launch {
                try {
                    // Round 2 Area A P2-8: read off Main, size-capped,
                    // and a null stream says so (it used to read as
                    // "Selected file is empty.").
                    val content = withContext(Dispatchers.IO) {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("Could not open the selected file.")
                        input.use {
                            com.example.data.BackupCodec.readBackupTextBounded(it)
                        }
                    }
                    if (content.isNotBlank()) {
                        transfer.stashPendingRestore(
                            content, restoreClaim
                        )
                    } else if (transfer.isRestoreClaimCurrent(restoreClaim)) {
                        setLocalNotice("Selected file is empty.")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (transfer.isRestoreClaimCurrent(restoreClaim)) {
                        setLocalNotice(
                            "Could not read file: ${settingsErrorDetail(e)}"
                        )
                    }
                } finally {
                    transfer.finishRestoreRead(restoreClaim)
                }
            }
        }
    }

    val palette = AppThemeColors.palette

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground()

        // Round 25 Area A F4: title + banner are STICKY
        // above the scrolling sections. The banner used
        // to sit at the top of the scroll content while
        // its 4s auto-clear timer ran from composition —
        // an action far below (export / restore / delete
        // / sync) set a message that expired offscreen,
        // never seen. In the sticky header the banner is
        // in view for its whole timer, wherever the user
        // is scrolled to.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
                .widthIn(max = 600.dp)
                .padding(top = 20.dp)
                .align(Alignment.TopCenter),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineLarge,
                color = palette.onCanvas
            )

            val bannerText = localNotice ?: uiState.statusMessage
            // Round 2 Area A P3-15: the timer used to clear BOTH the
            // local notice and the status message whichever was
            // showing — a status arriving under a local notice (or
            // vice versa) was wiped unseen. Clear only the source
            // that was shown, and restart when the source changes.
            // Round 12 Area A P3-11: key on the notice
            // generation too — a same-text replacement notice
            // did not restart this timer and was cleared by
            // its predecessor's deadline.
            // Round 24 Area A F2: same for the status
            // generation, but only while the status is the
            // SHOWN source — a status replacing itself
            // under a local notice must not extend the
            // notice's timer, and when the notice clears
            // the revealed status starts a fresh timer.
            val shownStatusGeneration =
                if (localNotice == null) {
                    uiState.statusMessageGeneration
                } else {
                    -1L
                }
            LaunchedEffect(
                bannerText, localNotice != null,
                localNoticeGeneration, shownStatusGeneration
            ) {
                if (bannerText != null) {
                    val shownLocalNotice =
                        if (localNotice != null) bannerText else null
                    val shownGeneration = localNoticeGeneration
                    val statusGeneration =
                        uiState.statusMessageGeneration
                    delay(4000L)
                    dismissSettingsBanner(
                        shownLocalNotice,
                        shownGeneration,
                        statusGeneration,
                        transfer::clearNoticeIfCurrent,
                        onClearStatusMessage
                    )
                }
            }
            if (bannerText != null) {
                Surface(
                    color = palette.subtleSurface,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, palette.strongBorder, RoundedCornerShape(12.dp))
                        .testTag("settings_status_banner")
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = bannerText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCard,
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 14.dp, top = 12.dp, bottom = 12.dp)
                                // Round 28 Area A F6: the
                                // banner auto-clears in 4s
                                // and never announced itself.
                                // Polite live region (the
                                // banner has a single neutral
                                // tone — no error variant to
                                // assert with), so TalkBack
                                // speaks it when it appears.
                                .semantics {
                                    liveRegion = LiveRegionMode.Polite
                                }
                        )
                        IconButton(
                            onClick = {
                                // Round 23 Area A P3: X clears
                                // only the shown source, like
                                // the timer — never the unseen
                                // status under a local notice.
                                dismissSettingsBanner(
                                    if (localNotice != null) {
                                        bannerText
                                    } else {
                                        null
                                    },
                                    localNoticeGeneration,
                                    uiState.statusMessageGeneration,
                                    transfer::clearNoticeIfCurrent,
                                    onClearStatusMessage
                                )
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("settings_banner_close_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Dismiss message",
                                tint = palette.onCard
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
            // Plan & Profile
            SettingsSectionCard(title = "PLAN & PROFILE") {
                SettingsActionRow(
                    title = "Display Name",
                    subtitle = uiState.displayName,
                    onClick = { showNameDialog = true },
                    enabled = !saveBlocked
                )
                HorizontalDivider(color = palette.hairline)
                // Round 1 Area A: years from what is LEFT, not the full
                // crore — halfway done at the same target is half the years.
                val yrs = uiState.remaining.toDouble() / (uiState.dailyTarget * 365.0)
                SettingsActionRow(
                    title = "Daily Plan",
                    // P3-3: days under a year, singular
                    // 1.0 year, target-complete instead
                    // of "≈ 0.0 years".
                    subtitle = if (uiState.remaining <= 0L) {
                        "${formatNumber(uiState.dailyTarget.toLong())} / day (Target complete)"
                    } else {
                        "${formatNumber(uiState.dailyTarget.toLong())} / day (${formatEstimatedDuration(yrs)})"
                    },
                    onClick = { showPlanDialog = true },
                    testTag = "settings_change_plan",
                    enabled = !saveBlocked
                )
            }

            // Reminders
            SettingsSectionCard(title = "DAILY REMINDERS (MAX 2 / DAY)") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Incomplete Target Alerts",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.onCard
                        )
                        Text(
                            text = "Only fires if today's ${formatNumber(uiState.dailyTarget.toLong())} target is incomplete",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.onCardSubtext
                        )
                    }
                    Switch(
                        // Round 26 Area A F2: the switch had no
                        // accessible name — TalkBack announced a
                        // bare switch next to unassociated text.
                        modifier = Modifier.semantics {
                            contentDescription = "Incomplete Target Alerts"
                        },
                        checked = remindersEnabled,
                        enabled = !saveBlocked,
                        onCheckedChange = { enable ->
                            if (enable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                val granted = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS
                                ) == PackageManager.PERMISSION_GRANTED
                                if (!granted) {
                                    launchNotificationPermission()
                                    return@Switch
                                }
                            }
                            onUpdateReminders(enable, r1Hour, r1Min, r2Hour, r2Min)
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = palette.onAccent,
                            checkedTrackColor = palette.accent,
                            uncheckedThumbColor = palette.onCard,
                            uncheckedTrackColor = palette.subtleSurface,
                            uncheckedBorderColor = palette.hairline
                        )
                    )
                }
                HorizontalDivider(color = palette.hairline)
                if (remindersEnabled && !ReminderScheduler.areNotificationsAllowed(context)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            // Round 27 Area A F3: button role —
                            // TalkBack announced plain text for
                            // this tappable warning row.
                            .clickable(
                                role = Role.Button,
                                onClickLabel = "Enable reminders"
                            ) {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.POST_NOTIFICATIONS
                                    ) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    launchNotificationPermission()
                                } else {
                                    // Fix R4-U-P2-1 (Round 4):
                                    // ACTION_APP_NOTIFICATION_SETTINGS exists only
                                    // from API 26. On API 23-25 no activity
                                    // resolves it, so startActivity threw and
                                    // runCatching swallowed it — the tap did
                                    // nothing while the row promised "tap to
                                    // enable". Open the app-details settings
                                    // page instead (same fallback
                                    // FloatingCounterManager uses for the
                                    // overlay permission on pre-M devices).
                                    runCatching {
                                        val settingsIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                            Intent(
                                                android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
                                            ).apply {
                                                putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                                            }
                                        } else {
                                            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                                data = Uri.parse("package:${context.packageName}")
                                            }
                                        }
                                        context.startActivity(settingsIntent)
                                    }
                                }
                            }
                            .minimumInteractiveComponentSize()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .testTag("settings_notifications_permission_warning"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Notifications are blocked in Android — tap to enable reminders",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.onCard,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "Allow",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.accent,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    HorizontalDivider(color = palette.hairline)
                }
                SettingsActionRow(
                    title = "Reminder 1",
                    subtitle = formatTime12h(r1Hour, r1Min),
                    onClick = { editingReminderSlot = 1 },
                    enabled = !saveBlocked
                )
                HorizontalDivider(color = palette.hairline)
                SettingsActionRow(
                    title = "Reminder 2",
                    // Fix R2-U-P3-1 (Round 2): say it on the row — when both
                    // slots share one time, slot 2 is silently stood down
                    // (Fix 52 guard), so the user must see that here.
                    // Fix R3-U-P3-2 (Round 3): only when reminders are on —
                    // with the switch off nothing rings at all.
                    subtitle = formatTime12h(r2Hour, r2Min) +
                        if (remindersEnabled && r1Hour == r2Hour && r1Min == r2Min) " — same as Reminder 1, only one will ring" else "",
                    onClick = { editingReminderSlot = 2 },
                    enabled = !saveBlocked
                )
            }

            // Cloud Sync & Backup
            SettingsSectionCard(title = "DATA & BACKUP") {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Cloud Sync",
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.onCard
                            )
                            // P3-3: never "Last synced:
                            // Not synced yet".
                            val syncStatusLine =
                                settingsSyncStatusLine(
                                    lastSyncedAtMillis = uiState.profile?.lastSyncedAtMillis ?: 0L,
                                    hasPendingSync = uiState.hasPendingSync,
                                    pendingDuroodCount = uiState.pendingSyncDuroodCount,
                                    pendingDaysCount = uiState.pendingSyncDaysCount
                                )
                            Text(
                                text = syncStatusLine,
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.onCardSubtext,
                                modifier = Modifier.testTag("settings_cloud_sync_status")
                            )
                            // R1 sync-error surfacing: the last sync failure
                            // stays visible here until the next successful
                            // sync — silent auto-syncs used to swallow it.
                            if (uiState.lastSyncErrorMessage != null) {
                                Text(
                                    text = uiState.lastSyncErrorMessage,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.error,
                                    modifier = Modifier.testTag("settings_cloud_sync_error")
                                )
                            }
                        }
                        BlackPillButton(
                            text = if (uiState.isSyncing) "Syncing..." else "Sync Now",
                            // Round 29 Area A F2: disabled
                            // while deleting/signing out —
                            // triggerSync refuses there.
                            enabled = !uiState.isSyncing &&
                                !saveBlocked,
                            onClick = onSyncNow,
                            modifier = Modifier.testTag("settings_sync_now_button")
                        )
                    }

                    HorizontalDivider(color = palette.hairline)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        WhiteBorderPillButton(
                            text = "Export Backup",
                            // Round 28 Area A F8: disabled
                            // (not an enabled silent no-op)
                            // while signing out / deleting.
                            // The export-vs-restore fence
                            // stays enabled so its notice
                            // can still show.
                            // Round 32 Area A F6: disabled
                            // while an export itself is in
                            // flight — it stayed enabled and
                            // the claim refusal was silent.
                            enabled = !uiState.isSigningOut &&
                                !deleteConfirmInFlight &&
                                !uiState.isDeletingAccount &&
                                !exportInFlightLocal &&
                                !uiState.isExportingBackup,
                            onClick = {
                                if (uiState.isSigningOut ||
                                    deleteConfirmInFlight ||
                                    uiState.isDeletingAccount
                                ) return@WhiteBorderPillButton
                                // Round 17 Area A P3-4: export /
                                // restore mutual fence — say so
                                // instead of silently refusing.
                                if (restoreReadInFlight ||
                                    uiState.isRestoringBackup
                                ) {
                                    setLocalNotice(
                                        "Backup restore is in " +
                                            "progress — please wait " +
                                            "before exporting."
                                    )
                                    return@WhiteBorderPillButton
                                }
                                // Round 11 Area A P3-1: claim
                                // synchronously — a double-tap
                                // before recomposition launched a
                                // second generation whose clear
                                // wiped the first export.
                                // Round 32 Area A F6: a lost
                                // claim says so instead of
                                // silently doing nothing.
                                val exportClaim = transfer.claimExport()
                                if (exportClaim == null) {
                                    setLocalNotice(
                                        "A backup transfer is " +
                                            "already in progress " +
                                            "— please wait."
                                    )
                                    return@WhiteBorderPillButton
                                }
                                // P3-3: app scope — leaving Settings
                                // must not cancel generation; the
                                // picker launches via the
                                // exportPickerPending effect when
                                // Settings is composed.
                                settingsAppScope.launch {
                                    try {
                                        // Generate + validate fully
                                        // BEFORE the picker: choosing
                                        // an existing file truncates
                                        // it, so generation must not
                                        // be able to fail after that.
                                        // Round 47 Area A F1:
                                        // warnings stash WITH
                                        // the bytes under the
                                        // claim; they surface
                                        // at picker return, not
                                        // as a pre-picker status.
                                        val exportOutcome =
                                            onExportBackupJson()
                                        val bytes = exportOutcome.json
                                            .toByteArray(Charsets.UTF_8)
                                        if (bytes.isEmpty()) {
                                            transfer.clearExport(
                                                exportClaim
                                            )
                                            setLocalNotice(
                                                exportNoticeWithWarnings(
                                                    "Backup export " +
                                                        "failed: " +
                                                        "Backup was " +
                                                        "empty.",
                                                    exportOutcome
                                                        .warnings
                                                )
                                            )
                                        } else if (!transfer
                                                .stashExportBytes(
                                                    bytes,
                                                    exportClaim,
                                                    exportOutcome
                                                        .warnings
                                                )
                                        ) {
                                            // Stale claim: the
                                            // bytes/warnings were
                                            // not stashed — say
                                            // so instead of a
                                            // silent no-picker.
                                            setLocalNotice(
                                                exportNoticeWithWarnings(
                                                    "Backup export " +
                                                        "failed: " +
                                                        "please try " +
                                                        "again.",
                                                    exportOutcome
                                                        .warnings
                                                )
                                            )
                                        }
                                    } catch (e: CancellationException) {
                                        transfer.clearExport(exportClaim)
                                        throw e
                                    } catch (e: Exception) {
                                        transfer.clearExport(exportClaim)
                                        setLocalNotice(
                                            "Backup export failed: ${settingsErrorDetail(e)}"
                                        )
                                    }
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("settings_export_backup_button")
                        )
                        WhiteBorderPillButton(
                            text = "Restore File",
                            // Round 28 Area A F8: see Export.
                            // Round 33 Area A minor: also
                            // disabled while a restore read
                            // / restore is already running —
                            // it stayed tappable and queued
                            // a second pick over the first.
                            enabled = !uiState.isSigningOut &&
                                !deleteConfirmInFlight &&
                                !uiState.isDeletingAccount &&
                                !restoreReadInFlight &&
                                !uiState.isRestoringBackup,
                            onClick = {
                                if (uiState.isSigningOut ||
                                    deleteConfirmInFlight ||
                                    uiState.isDeletingAccount ||
                                    restoreReadInFlight ||
                                    uiState.isRestoringBackup
                                ) {
                                    return@WhiteBorderPillButton
                                }
                                // Round 17 Area A P3-4: export /
                                // restore mutual fence (the
                                // claim re-checks on pick).
                                if (exportInFlightLocal ||
                                    uiState.isExportingBackup
                                ) {
                                    setLocalNotice(
                                        "Backup export is in " +
                                            "progress — please wait " +
                                            "before restoring."
                                    )
                                    return@WhiteBorderPillButton
                                }
                                try {
                                    restoreLauncher.launch(
                                        arrayOf(
                                            "application/json",
                                            "text/plain", "*/*"
                                        )
                                    )
                                } catch (e: Exception) {
                                    // P3-10: no file picker on
                                    // this device — say so
                                    // instead of crashing.
                                    setLocalNotice(
                                        "Could not open the file " +
                                            "picker. Please try again."
                                    )
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("settings_restore_backup_button")
                        )
                    }
                }
            }

            // Account
            SettingsSectionCard(title = "ACCOUNT") {
            Text(text = "Signed in as: $effectiveEmail", style = MaterialTheme.typography.bodyMedium, color = palette.onCardSubtext, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            // Round 1 A-P2-2: Google-only accounts see the note INSTEAD of
            // the Change Password row (user spec, 26 Nov) — a Google-only
            // account has no password to change, so the row must not show.
            if (!hasPasswordLinked) Text(text = "Google account — signed in with Google", style = MaterialTheme.typography.bodyMedium, color = palette.onCardSubtext, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                if (hasPasswordLinked) {
                    SettingsActionRow(
                        title = "Change Password",
                        subtitle = "Re-authenticate and update your password",
                        // P3-6: not an "Edit" row.
                        actionLabel = "Change",
                        // Round 30 Area A F2: fenced like
                        // name/plan/reminder (Round 29) —
                        // changing the password mid-delete /
                        // mid-sign-out raced the teardown.
                        onClick = {
                            if (!saveBlocked) {
                                showChangePasswordDialog = true
                            }
                        },
                        testTag = "settings_change_password_row",
                        enabled = !saveBlocked
                    )
                    HorizontalDivider(color = palette.hairline)
                }
                SettingsActionRow(
                    title = "Logout",
                    actionLabel = "Sign out",
                    // Round 5 Area A P2: logout is blocked while
                    // account deletion runs — signing out mid-delete
                    // stranded it half-done (tombstone written,
                    // Auth user gone from the session, retry
                    // impossible without signing back in).
                    subtitle = if (logoutBlocked) {
                        logoutBlockedSubtitle
                    } else {
                        "Sign out of this device"
                    },
                    onClick = {
                        if (!logoutBlocked) showLogoutDialog = true
                    },
                    testTag = "settings_logout_row",
                    // Round 28 Area A F8: disabled while
                    // blocked, not an enabled no-op.
                    enabled = !logoutBlocked
                )
                HorizontalDivider(color = palette.hairline)
                // Round 28 Area A F8: one blocked flag for
                // the subtitle, the tap guard and the
                // disabled semantics — they cannot drift.
                val deleteAccountBlocked = uiState.isSigningOut ||
                    deleteConfirmInFlight ||
                    uiState.isDeletingAccount ||
                    exportInFlightLocal ||
                    restoreReadInFlight ||
                    uiState.isExportingBackup ||
                    uiState.isRestoringBackup
                SettingsActionRow(
                    title = "Delete Account",
                    actionLabel = "Delete",
                    subtitle = when {
                        uiState.isSigningOut ->
                            "Signing out — please wait"
                        deleteConfirmInFlight || uiState.isDeletingAccount ->
                            "Account deletion in progress — please wait"
                        // Round 13 Area A P3-4: delete blocks
                        // while an export picker/write or a
                        // restore read runs, like logout.
                        exportInFlightLocal ||
                            uiState.isExportingBackup ->
                            "Backup export in progress — please wait"
                        restoreReadInFlight ||
                            uiState.isRestoringBackup ->
                            "Backup restore in progress — please wait"
                        else ->
                            "Permanently remove all cloud & phone data"
                    },
                    onClick = {
                        if (!deleteAccountBlocked) {
                            showDeleteDialog = true
                        }
                    },
                    testTag = "settings_delete_account_row",
                    enabled = !deleteAccountBlocked
                )
            }

            // Support & Feedback
            SettingsSectionCard(title = "SUPPORT & FEEDBACK") {
                // Fix 303 (owner order 5 Dec 2026): the Email Support row
                // is SPLIT into two half-width buttons side by side —
                // like Home's Open Counter / Custom Add pills. Left:
                // Email Support (same mail action as before). Right:
                // the "Rza Official" WhatsApp channel (title bold,
                // subtitle "WhatsApp Channel", action "Follow",
                // WhatsApp icon so users recognise it at a glance).
                // "Share this app" stays as-is below.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SupportHalfButton(
                        title = "Email Support",
                        subtitle = "1croresupport@gmail.com",
                        actionLabel = "Open",
                        onClick = {
                            try {
                                val mailtoUri = Uri.parse(
                                    "mailto:1croresupport@gmail.com?subject=" +
                                        Uri.encode("1 Crore App — Feedback")
                                )
                                val intent = Intent(Intent.ACTION_SENDTO, mailtoUri).apply {
                                    putExtra(Intent.EXTRA_EMAIL, arrayOf("1croresupport@gmail.com"))
                                    putExtra(Intent.EXTRA_SUBJECT, "1 Crore App — Feedback")
                                }
                                context.startActivity(intent)
                            } catch (_: Exception) {
                                setLocalNotice("No email app found on this device.")
                            }
                        },
                        testTag = "settings_email_support_row",
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Email,
                            contentDescription = null,
                            tint = palette.onCard,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    SupportHalfButton(
                        title = "𝗥𝘇𝗮 𝗢𝗳𝗳𝗶𝗰𝗶𝗮𝗹",
                        subtitle = "WhatsApp Channel",
                        actionLabel = "Follow",
                        onClick = {
                            try {
                                val intent = Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse("https://whatsapp.com/channel/0029VbASCFE4tRs0xSB7E61B")
                                )
                                context.startActivity(intent)
                            } catch (_: Exception) {
                                setLocalNotice("Could not open the WhatsApp channel.")
                            }
                        },
                        testTag = "settings_whatsapp_channel_row",
                        modifier = Modifier.weight(1f)
                    ) {
                        // Hand-drawn bubble (ic_whatsapp_bubble) with
                        // the phone handset inside — the WhatsApp glyph
                        // in the app's strict B&W palette.
                        Box(
                            modifier = Modifier.size(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_whatsapp_bubble),
                                contentDescription = null,
                                tint = palette.onCard,
                                modifier = Modifier.size(24.dp)
                            )
                            Icon(
                                imageVector = Icons.Filled.Call,
                                contentDescription = null,
                                tint = palette.onCard,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                }
                HorizontalDivider(color = palette.hairline)
                SettingsActionRow(
                    title = "Share this app",
                    subtitle = "1 Crore — Durood Counter & Daily Target",
                    actionLabel = "Share",
                    onClick = {
                        scope.launch {
                            AppUpdateManager.shareApp(context)
                        }
                    },
                    testTag = "settings_share_app_row"
                )
            }

            if (isOwnerToolsVisible) {
                SettingsSectionCard(title = "COMMUNITY ANNOUNCEMENTS (OWNER)") {
                    SettingsActionRow(
                        title = "Schedule / Send Announcement",
                        subtitle = "Create scheduled or targeted pop-ups & pushes",
                        actionLabel = "Create",
                        onClick = { showScheduleAnnouncementDialog = true },
                        testTag = "settings_schedule_announcement_row"
                    )
                    // Fix R5-A-P2-1 (Round 5): a scheduled announcement
                    // could not be edited or cancelled before it fired —
                    // no surface listed it. This opens that list.
                    SettingsActionRow(
                        title = "Scheduled announcements",
                        subtitle = "Edit or cancel announcements before they go out",
                        actionLabel = "View",
                        onClick = onOpenScheduledAnnouncements,
                        testTag = "settings_scheduled_announcements_row"
                    )
                    // Round 1 P2-4: persistent pending indicator — a failed
                    // cloud write used to show only a transient toast, so an
                    // owner could not tell anything was still unsent.
                    if (pendingAnnouncementCount > 0) {
                        Text(
                            text = if (pendingAnnouncementCount == 1) {
                                "1 announcement saved on this phone — will send when online"
                            } else {
                                "$pendingAnnouncementCount announcements saved on this phone — will send when online"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.accent,
                            modifier = Modifier
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .testTag("settings_pending_announcements")
                        )
                        HorizontalDivider(color = palette.hairline)
                    }
                    // Fix 166 (Round 10 L4-P2-2): a scheduled announcement
                    // whose window passed while this phone was offline
                    // publishes late to the cloud — the push never went
                    // out, so the owner must be told, not left thinking
                    // it went out on time. Read live from prefs on every
                    // recomposition (the retry records it); Dismiss
                    // clears the ids.
                    val missedWindowCount =
                        DuroodRepository.getMissedWindowAnnouncementIds(context).size
                    if (missedWindowCount > 0 && !missedWindowNoticeDismissed) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (missedWindowCount == 1) {
                                    "1 announcement missed its scheduled time while offline — sent to the cloud late, so others may have missed the push"
                                } else {
                                    "$missedWindowCount announcements missed their scheduled time while offline — sent to the cloud late, so others may have missed the push"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.accent,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("settings_missed_window_announcements")
                            )
                            TextButton(
                                onClick = {
                                    DuroodRepository.clearMissedWindowAnnouncements(context)
                                    missedWindowNoticeDismissed = true
                                }
                            ) {
                                Text("Dismiss")
                            }
                        }
                        HorizontalDivider(color = palette.hairline)
                    }
                    // R4-D9: how many announcements may show per day (3..5).
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Announcements per day",
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.onCard
                            )
                            Text(
                                text = "Max pop-ups & pushes shown daily",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.onCardSubtext
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            (AnnouncementFrequencyStore.MIN_CONFIGURABLE_DAILY_CAP..AnnouncementFrequencyStore.MAX_CONFIGURABLE_DAILY_CAP).forEach { value ->
                                FilterChip(
                                    selected = announcementDailyCap == value,
                                    onClick = { onAnnouncementDailyCapChange(value) },
                                    label = { Text("$value") },
                                    colors = FilterChipDefaults.filterChipColors(
                                        containerColor = palette.cardSurface,
                                        labelColor = palette.onCard,
                                        selectedContainerColor = palette.accent,
                                        selectedLabelColor = palette.onAccent
                                    ),
                                    border = FilterChipDefaults.filterChipBorder(
                                        enabled = true,
                                        selected = announcementDailyCap == value,
                                        borderColor = palette.hairline,
                                        selectedBorderColor = palette.accent
                                    ),
                                    modifier = Modifier.testTag("settings_announcement_daily_cap_$value")
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    if (showNameDialog) {
        EditNameDialog(
            initialName = uiState.displayName,
            saveEnabled = !saveBlocked,
            onDismiss = { showNameDialog = false },
            onSave = {
                // Round 29 Area A F2: a delete/sign-out
                // that started while this dialog was
                // open refuses the save in the VM — keep
                // the dialog open and say so instead of
                // closing as if saved.
                if (saveBlocked) {
                    setLocalNotice(saveBlockedMessage)
                } else if (onUpdateDisplayName(it)) {
                    // Round 56 Area A F2: close only on
                    // accepted save — a refused name
                    // keeps the dialog + typed input.
                    showNameDialog = false
                }
            }
        )
    }

    if (showPlanDialog) {
        EditPlanDialog(
            initialDailyTarget = uiState.dailyTarget,
            remainingCount = uiState.remaining,
            saveEnabled = !saveBlocked,
            onDismiss = { showPlanDialog = false },
            onSave = {
                if (saveBlocked) {
                    setLocalNotice(saveBlockedMessage)
                } else {
                    onUpdatePlan(it)
                    showPlanDialog = false
                }
            }
        )
    }

    if (showChangePasswordDialog) {
        ChangePasswordDialog(
            onDismiss = { showChangePasswordDialog = false },
            userEmail = effectiveEmail,
            isGoogleOnly = !hasPasswordLinked,
            // Round 30 Area A F2: a delete/sign-out
            // starting while the dialog is open fences
            // its Update the same way (dialog stays
            // open and honest, no success notice).
            submitEnabled = !saveBlocked,
            blockedMessage = if (saveBlocked) {
                saveBlockedMessage
            } else {
                null
            },
            onPasswordChanged = {
                hasPasswordLinked = true
                showChangePasswordDialog = false
                setLocalNotice("Password updated successfully.")
            }
        )
    }

    val slot = editingReminderSlot
    if (slot != null) {
        ReminderTimePickerDialog(
            initialHour = if (slot == 1) r1Hour else r2Hour,
            initialMinute = if (slot == 1) r1Min else r2Min,
            saveEnabled = !saveBlocked,
            onDismiss = { editingReminderSlot = null },
            onConfirm = { h, m ->
                if (saveBlocked) {
                    setLocalNotice(saveBlockedMessage)
                } else {
                    if (slot == 1) {
                        onUpdateReminders(remindersEnabled, h, m, r2Hour, r2Min)
                    } else {
                        onUpdateReminders(remindersEnabled, r1Hour, r1Min, h, m)
                    }
                    editingReminderSlot = null
                }
            }
        )
    }

    if (pendingRestoreJson != null) {
        // Round 32 Area A F6: a transfer already in
        // flight disables Restore (it stayed enabled;
        // the refusal banner sat behind this modal)
        // and the reason shows INSIDE the dialog. A
        // VM refusal likewise surfaces here, not only
        // on the banner behind the modal.
        val restoreBusy = uiState.isRestoringBackup ||
            uiState.isExportingBackup ||
            exportInFlightLocal || restoreReadInFlight
        var restoreRefusal by remember(pendingRestoreJson) {
            mutableStateOf<String?>(null)
        }
        AlertDialog(
            onDismissRequest = { transfer.pendingRestoreJson.value = null },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            title = { Text("Restore Backup?", color = palette.onCard) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Backup counts will merge with your phone safely. Higher local counts are never overwritten.",
                        color = palette.onCardSubtext
                    )
                    val notice = restoreRefusal ?: if (restoreBusy) {
                        "A backup transfer is in progress — please wait."
                    } else {
                        null
                    }
                    if (notice != null) {
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.error,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .testTag("restore_backup_busy_notice")
                                .semantics {
                                    liveRegion =
                                        LiveRegionMode.Assertive
                                }
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { transfer.pendingRestoreJson.value = null }) {
                        Text("Cancel", color = palette.onCardSubtext)
                    }
                    BlackPillButton(
                        text = "Restore",
                        // Round 28 Area A F8: disabled
                        // during delete, matching the guard
                        // below (was an enabled no-op).
                        // Round 31 Area A F9: sign-out too —
                        // it was missing, so the tap cleared
                        // the picked file and the VM then
                        // refused, losing the backup pick.
                        // Round 32 Area A F6: and while a
                        // backup transfer is in flight.
                        enabled = !deleteConfirmInFlight &&
                            !uiState.isDeletingAccount &&
                            !uiState.isSigningOut &&
                            !restoreBusy,
                        onClick = {
                            // Round 11 Area A P2-3: no restore
                            // in the delete-confirm window; keep
                            // the picked file for after.
                            if (deleteConfirmInFlight ||
                                uiState.isDeletingAccount ||
                                uiState.isSigningOut ||
                                restoreBusy
                            ) return@BlackPillButton
                            val json = pendingRestoreJson
                                ?: return@BlackPillButton
                            // Round 31 Area A F9: clear the
                            // pick only once the VM accepts
                            // the restore — a refusal keeps
                            // the dialog (and file) honest.
                            // Round 32 Area A F6: and says
                            // so inside the dialog.
                            if (onRestoreBackupJson(json)) {
                                transfer.pendingRestoreJson
                                    .value = null
                            } else {
                                restoreRefusal =
                                    "Restore could not start " +
                                        "right now — please " +
                                        "wait and try again."
                            }
                        }
                    )
                }
            }
        )
    }

    if (showLogoutDialog) {
        AlertDialog(
            onDismissRequest = { showLogoutDialog = false },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            title = { Text("Logout?", color = palette.onCard) },
            text = {
                Text(
                    // Fix 322 Step 8: the old text told the user to sync
                    // first but the dialog offered no way to do it — and
                    // logout never synced. Sync now runs the manual sync
                    // (same as Settings → DATA & BACKUP) and closes this
                    // dialog, so the "Synced" message is visible before
                    // logging out. UI only — sign-out itself is untouched.
                    "Tap Sync now, wait for the 'Synced' message, then log out — otherwise counts added on this phone may stay unsynced. Your local data stays safe on this phone.",
                    color = palette.onCardSubtext
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { showLogoutDialog = false }) {
                        Text("Cancel", color = palette.onCardSubtext)
                    }
                    TextButton(
                        // Round 29 Area A F2: disabled
                        // while a sync runs or a
                        // delete/sign-out fence is up —
                        // was an enabled silent no-op
                        // that also closed the dialog.
                        enabled = !uiState.isSyncing &&
                            !saveBlocked,
                        onClick = {
                            if (uiState.isSyncing ||
                                saveBlocked
                            ) {
                                return@TextButton
                            }
                            showLogoutDialog = false
                            onSyncNow()
                        }
                    ) {
                        Text("Sync now", color = palette.onCard)
                    }
                    BlackPillButton(
                        text = "Logout",
                        // Round 5 Area A P2: re-check at confirm —
                        // a delete may have started while this
                        // dialog was open.
                        enabled = !logoutBlocked,
                        onClick = {
                            if (logoutBlocked) return@BlackPillButton
                            showLogoutDialog = false
                            // Round 1 A-P2-1: sign-out cleanup (floating
                            // button, widget user, reminders) lives inside
                            // signOutUser now.
                            signOutUser(context, credentialManager, scope)
                        }
                    )
                }
            }
        )
    }

    if (showDeleteDialog) {
        DeleteAccountConfirmDialog(
            onDismiss = { showDeleteDialog = false },
        isGoogleOnly = !hasPasswordLinked,
            // Round 12 Area A P3-3: claim the delete fence at
            // verify START, not after it. During the (bounded
            // ~25s) password verify, logout/export/restore
            // were unblocked: a logout in that window cleared
            // the VM, and the confirmed delete's drop notice
            // died with it. A failed/cancelled verify releases
            // exactly its own claim token.
            onVerifyStart = { transfer.claimDeleteConfirmToken() },
            onVerifyAbandoned = { token ->
                transfer.clearDeleteConfirm(token)
            },
            onVerifyPassword = onVerifyPasswordForDelete ?: { enteredPassword ->
                val user = Firebase.auth.currentUser
                val email = user?.email
                if (user == null || email.isNullOrBlank()) {
                    Result.failure(IllegalStateException("Account session not found. Please sign in again."))
                } else {
                    try {
                        val credential = EmailAuthProvider.getCredential(email, enteredPassword)
                        // Round 1 A-P2-3: bounded — the delete re-auth used
                        // to hang with no timeout.
                        runAuthWithTimeout {
                            user.reauthenticate(credential).await()
                        }.getOrThrow()
                        Result.success(Unit)
                    } catch (e: Exception) {
                        Result.failure(IllegalArgumentException(mapFirebaseAuthError(e)))
                    }
                }
            },
            onConfirmDelete = {
                showDeleteDialog = false
                // Round 11 Area A P2-3 + Round 12 P3-3: the
                // delete-confirm fence is already claimed (at
                // verify start) and stays claimed through the
                // credential clear until the VM delete starts
                // or is dropped (with a clear message). Claim
                // here only if somehow unclaimed; a claim
                // failure with the fence down means another
                // confirm owns it — ignore this one.
                if (!transfer.deleteConfirmInFlight.value &&
                    !transfer.claimDeleteConfirm()
                ) {
                    return@DeleteAccountConfirmDialog
                }
                // P3-3: app scope — leaving Settings during the
                // credential clear used to cancel the confirmed
                // delete silently before it ever reached the VM.
                settingsAppScope.launch {
                  try {
                    // Round 9 Area A P2: bounded — an unbounded
                    // clearCredentialState in the composition
                    // scope could hang the delete tap forever,
                    // and its failure was swallowed. Surface it
                    // and continue: the delete itself must not
                    // be held hostage by credential cleanup.
                    val cleared = try {
                        withTimeoutOrNull(5_000L) {
                            credentialManager.clearCredentialState(
                                ClearCredentialStateRequest()
                            )
                            true
                        } ?: false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (!cleared) {
                        setLocalNotice(
                            "Could not clear saved sign-in state — continuing with account deletion."
                        )
                    }
                    onDeleteAccount { onSignOutLanded ->
                        // P2-1: the VM holds the delete guard
                        // until this callback fires.
                        signOutUser(
                            context, credentialManager, scope,
                            onSignOutComplete = onSignOutLanded
                        )
                    }
                  } catch (e: CancellationException) {
                    transfer.clearDeleteConfirm()
                    setLocalNotice(
                        "Account deletion did not start. Nothing was deleted."
                    )
                    throw e
                  }
                }
            }
        )
    }

    if (showScheduleAnnouncementDialog) {
        ScheduleAnnouncementDialog(
            onDismiss = { showScheduleAnnouncementDialog = false },
            onSchedule = { item ->
                showScheduleAnnouncementDialog = false
                onScheduleAnnouncement(item)
            }
        )
    }
}

internal enum class ChangePasswordSubmitOutcome {
    SUCCESS, BLOCKED
}

/**
 * Round 32 Area A F2: change-password failure
 * wording. The 15s withTimeout cancels the coroutine,
 * not the Firebase Task — an updatePassword that
 * times out may still land afterwards, so a plain
 * "Request timed out... try again" told the user the
 * change failed while the new password was already
 * live (and the old one dead at next sign-in). A
 * timeout once the update write has STARTED admits
 * it may have changed; a re-auth timeout (no write
 * yet) and every other error keep the existing
 * mapping. Pure for tests. (Wording only — the auth
 * calls themselves are untouched.)
 *
 * Round 38 Area A F1: capped here, at the Area A
 * choke point — mapFirebaseAuthError's fallback arm
 * returns the raw exception message whole, and the
 * dialog rendered (and TalkBack assertively spoke)
 * all of it. The mapper itself (sign-in code) is
 * untouched; only this call site's result is bounded.
 */
internal fun changePasswordErrorMessage(
    error: Exception,
    updateStarted: Boolean
): String =
    if (error is TimeoutCancellationException &&
        updateStarted
    ) {
        "This is taking longer than usual. Your " +
            "password may already have changed — try " +
            "signing in with the new password."
    } else {
        // Round 39 Area A F4: OrNull + generic
        // fallback (delete-path shape) — a raw
        // message that is whitespace up to the
        // cap used to render as a bare ellipsis
        // with no instruction.
        capErrorDetailTextOrNull(
            mapFirebaseAuthError(error)
        ) ?: "Could not change your password. " +
            "Please try again."
    }

/**
 * Round 31 Area A F5: the change-password sequence.
 * The save fence (delete/sign-out starting) is
 * judged live BEFORE each auth write — but once
 * updatePassword has SUCCEEDED the outcome is
 * SUCCESS regardless of the fence. The old code
 * re-judged the fence after the write and reported
 * "please wait", implying the password had not
 * changed; the old password then failed at the next
 * sign-in. Auth failures throw to the caller.
 * Extracted for tests (settings gating only; the
 * auth calls are unchanged).
 */
internal suspend fun runChangePasswordSequence(
    isSubmitEnabled: () -> Boolean,
    reauthenticate: suspend () -> Unit,
    updatePassword: suspend () -> Unit
): ChangePasswordSubmitOutcome {
    if (!isSubmitEnabled()) {
        return ChangePasswordSubmitOutcome.BLOCKED
    }
    reauthenticate()
    if (!isSubmitEnabled()) {
        return ChangePasswordSubmitOutcome.BLOCKED
    }
    updatePassword()
    return ChangePasswordSubmitOutcome.SUCCESS
}

@Composable
private fun ChangePasswordDialog(
    onDismiss: () -> Unit,
    onPasswordChanged: () -> Unit,
    userEmail: String? = null,
    isGoogleOnly: Boolean = false,
    // Round 30 Area A F2: false while deleting /
    // signing out — Update presents disabled and the
    // submit path re-checks (same pattern as the
    // name/plan/reminder dialogs, Round 29).
    submitEnabled: Boolean = true,
    blockedMessage: String? = null,
) {
    val palette = AppThemeColors.palette
    // The re-auth + update run on the app scope; the
    // fence must be judged live at each step, not as
    // captured when Update was tapped.
    val currentSubmitEnabled by
        rememberUpdatedState(submitEnabled)
    val currentBlockedMessage by
        rememberUpdatedState(blockedMessage)
    var currentPassword by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var confirmNewPassword by remember { mutableStateOf("") }
    var isSaving by remember { mutableStateOf(false) }
    var dialogError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        // P3-3: a confirmed password change cannot be dismissed
        // away mid-flight (the work itself runs on the app scope).
        onDismissRequest = { if (!isSaving) onDismiss() },
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        title = {
            Text(
                // Round 1 A-P2-2: a Google-only account has no password to
                // change — the dialog shows the note instead of the form.
                text = if (isGoogleOnly) "Google Account" else "Change Password",
                style = MaterialTheme.typography.titleLarge,
                color = palette.onCard
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(text = "Signed in as: ${userEmail.orEmpty()}", style = MaterialTheme.typography.bodyMedium, color = palette.onCardSubtext)
                if (isGoogleOnly) {
                    Text(
                        text = "Google account — signed in with Google. There is no password to change for this account.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCardSubtext
                    )
                }
                if (!isGoogleOnly) {
                    OutlinedTextField(
                        value = currentPassword,
                        onValueChange = {
                            // Round 36 Area A F2: growth-capped
                            // (see MAX_PASSWORD_INPUT_CHARS);
                            // refused whole, never truncated.
                            if (acceptCappedInput(
                                    it, currentPassword,
                                    MAX_PASSWORD_INPUT_CHARS
                                )
                            ) {
                                currentPassword = it
                                dialogError = null
                            }
                        },
                        label = { Text("Current Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("change_password_current_input")
                    )
                }
                if (!isGoogleOnly) {
                OutlinedTextField(
                    value = newPassword,
                    onValueChange = {
                        // Round 36 Area A F2: growth-capped
                        // (see MAX_PASSWORD_INPUT_CHARS);
                        // refused whole, never truncated.
                        if (acceptCappedInput(
                                it, newPassword,
                                MAX_PASSWORD_INPUT_CHARS
                            )
                        ) {
                            newPassword = it
                            dialogError = null
                        }
                    },
                    label = { Text("New Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("change_password_new_input")
                )
                OutlinedTextField(
                    value = confirmNewPassword,
                    onValueChange = {
                        // Round 36 Area A F2: growth-capped
                        // (see MAX_PASSWORD_INPUT_CHARS);
                        // refused whole, never truncated.
                        if (acceptCappedInput(
                                it, confirmNewPassword,
                                MAX_PASSWORD_INPUT_CHARS
                            )
                        ) {
                            confirmNewPassword = it
                            dialogError = null
                        }
                    },
                    label = { Text("Confirm New Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("change_password_confirm_input")
                )
                }
                if (!isGoogleOnly && blockedMessage != null) {
                    Text(
                        text = blockedMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.error,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .testTag(
                                "change_password_blocked_notice"
                            )
                            .semantics {
                                liveRegion =
                                    LiveRegionMode.Assertive
                            }
                    )
                }
                if (dialogError != null) {
                    Text(
                        text = dialogError.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.error,
                        fontWeight = FontWeight.Medium,
                        // Round 29 Area A F7: announce
                        // the error when it appears —
                        // it was a silent visual-only
                        // change for TalkBack.
                        modifier = Modifier.semantics {
                            liveRegion =
                                LiveRegionMode.Assertive
                        }
                    )
                }
            }
        },
        confirmButton = {
            // Round 1 A-P2-2: Google-only shows the note instead of the
            // password button — there is nothing to submit, just Close.
            if (isGoogleOnly) {
                TextButton(onClick = onDismiss) {
                    Text("Close", color = palette.onCardSubtext)
                }
            } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss, enabled = !isSaving) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
                BlackPillButton(
                    text = if (isSaving) "Updating..." else "Update",
                    enabled = !isSaving && submitEnabled,
                    onClick = {
                        // Round 30 Area A F2: backstop for
                        // a tap racing the fence going up.
                        if (!submitEnabled) {
                            dialogError = blockedMessage
                                ?: "Please wait."
                            return@BlackPillButton
                        }
                        if (!isGoogleOnly && currentPassword.isEmpty()) {
                            dialogError = "Please enter your current password."
                            return@BlackPillButton
                        }
                        if (newPassword.length < 6) {
                            dialogError = "New password must be at least 6 characters."
                            return@BlackPillButton
                        }
                        if (newPassword != confirmNewPassword) {
                            dialogError = "New passwords do not match."
                            return@BlackPillButton
                        }
                        val user = Firebase.auth.currentUser
                        val email = user?.email
                        if (user == null || email.isNullOrBlank()) {
                            dialogError = "User session not found. Please login again."
                            return@BlackPillButton
                        }
                        isSaving = true
                        dialogError = null
                        // P3-3: app scope — leaving Settings /
                        // dismissing used to cancel the re-auth +
                        // update mid-way with no outcome shown.
                        settingsAppScope.launch {
                            // Round 32 Area A F2: which
                            // phase a timeout hit decides
                            // the wording (see
                            // changePasswordErrorMessage).
                            var updateStarted = false
                            try {
                                // Round 1 A-P2-3: bounded — every password
                                // call here used to hang with no timeout.
                                // Fix 135 (Round 9 B6): the Google-only
                                // linkWithCredential branch was deleted —
                                // this dialog only opens from the Change
                                // Password row, which renders only when a
                                // password is linked, so the link path could
                                // never run; and it would have linked with
                                // an empty new password (the fields are
                                // hidden in Google-only mode).
                                // Round 30 Area A F2 + Round 31
                                // Area A F5: fence judged live
                                // before each auth write; a
                                // landed updatePassword reports
                                // success even if the fence rose
                                // during it (see
                                // runChangePasswordSequence).
                                val outcome =
                                    runChangePasswordSequence(
                                        isSubmitEnabled = {
                                            currentSubmitEnabled
                                        },
                                        reauthenticate = {
                                            val credential =
                                                EmailAuthProvider
                                                    .getCredential(
                                                        email,
                                                        currentPassword
                                                    )
                                            runAuthWithTimeout {
                                                user.reauthenticate(
                                                    credential
                                                ).await()
                                            }.getOrThrow()
                                        },
                                        updatePassword = {
                                            updateStarted = true
                                            runAuthWithTimeout {
                                                user.updatePassword(
                                                    newPassword
                                                ).await()
                                            }.getOrThrow()
                                        }
                                    )
                                isSaving = false
                                when (outcome) {
                                    ChangePasswordSubmitOutcome
                                        .SUCCESS ->
                                        onPasswordChanged()
                                    ChangePasswordSubmitOutcome
                                        .BLOCKED ->
                                        dialogError =
                                            currentBlockedMessage
                                                ?: "Please wait."
                                }
                            } catch (e: Exception) {
                                isSaving = false
                                dialogError =
                                    changePasswordErrorMessage(
                                        e, updateStarted
                                    )
                            }
                        }
                    },
                    modifier = Modifier.testTag("change_password_submit_button")
                )
            }
            }
        }
    )
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    val palette = AppThemeColors.palette
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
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
                content()
            }
        }
    }
}

// Fix 303 (owner order 5 Dec 2026): one half of the split
// SUPPORT & FEEDBACK row — Email Support | WhatsApp Channel, side by
// side like Home's Open Counter / Custom Add pills. A bordered mini
// card: icon + action label on top, bold title, subtitle below.
@Composable
private fun SupportHalfButton(
    title: String,
    subtitle: String,
    actionLabel: String,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit
) {
    val palette = AppThemeColors.palette
    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, palette.hairline),
        modifier = modifier
            .testTag(testTag)
            // Round 27 Area A F3: button role + named action.
            .clickable(
                role = Role.Button,
                onClickLabel = settingsRowClickLabel(title, actionLabel),
                onClick = onClick
            )
            .minimumInteractiveComponentSize()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                icon()
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.accent,
                    fontWeight = FontWeight.Medium
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = palette.onCard,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = palette.onCardSubtext,
                maxLines = 1
            )
        }
    }
}

/**
 * Round 27 Area A F3 + Round 28 Area A F7(a): the spoken
 * action for a Settings row. The doubled-verb guard also
 * covers synonyms — title "Logout" with action "Sign
 * out" announced "Sign out Logout"; the action alone is
 * the name. "Delete Account"/"Delete" keeps the title.
 */
internal fun settingsRowClickLabel(
    title: String,
    actionLabel: String
): String {
    val signOutSynonyms = setOf("logout", "sign out", "log out")
    return when {
        title.lowercase() in signOutSynonyms &&
            actionLabel.lowercase() in signOutSynonyms ->
            actionLabel
        title.startsWith(actionLabel, ignoreCase = true) -> title
        else -> "$actionLabel $title"
    }
}

@Composable
private fun SettingsActionRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    testTag: String? = null,
    actionLabel: String = "Edit",
    // Round 28 Area A F8: blocked rows (logout/delete
    // during delete/export/restore/sign-out) presented
    // as enabled silent no-ops. Disabled clickable =
    // Disabled semantics + no activation; the subtitle
    // already explains why, and the row dims like the
    // disabled pill buttons.
    enabled: Boolean = true
) {
    val palette = AppThemeColors.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClickLabel = settingsRowClickLabel(title, actionLabel),
                onClick = onClick
            )
            .alpha(if (enabled) 1f else 0.5f)
            .minimumInteractiveComponentSize()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = palette.onCard
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = palette.onCardSubtext
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = actionLabel,
            style = MaterialTheme.typography.labelLarge,
            color = palette.accent,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun EditNameDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    // Round 29 Area A F2: false while deleting /
    // signing out — Save presents disabled.
    saveEnabled: Boolean = true
) {
    val palette = AppThemeColors.palette
    var name by remember { mutableStateOf(initialName) }
    // Round 56 Area A F2: judge the CLEANED name —
    // an invisible-only name is blank here (error
    // shown, Save disabled, input kept), embedded
    // invisibles strip and do not count to 60.
    val cleanName = boundedStrippedNameCore(name).orEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        title = { Text("Update Name", color = palette.onCard) },
        text = {
            OutlinedTextField(
                value = name,
                // Round 5 Area A P3: a stored name over 60 chars
                // (cloud/restore allow 80) froze this field — every
                // edit, even deleting a character, stayed over 60
                // and was rejected. Shortening is always allowed.
                onValueChange = {
                    // Round 35 Area A F6: raw-length
                    // cap too (whitespace paste).
                    if (acceptNameInput(it, name, 60)) name = it
                },
                label = { Text("Display Name") },
                singleLine = true,
                // Round 6 Area A: warn instead of silently
                // truncating / saving an over-60 stored name.
                isError = cleanName.isEmpty() ||
                    cleanName.length > 60,
                supportingText = when {
                    cleanName.isEmpty() -> {
                        { Text("Enter your name.") }
                    }
                    cleanName.length > 60 -> {
                        {
                            Text(
                                "Name is ${cleanName.length} characters — " +
                                    "please shorten it to 60 or less."
                            )
                        }
                    }
                    else -> null
                },
                colors = appOutlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
                BlackPillButton(
                    text = "Save",
                    enabled = saveEnabled &&
                        cleanName.isNotEmpty() &&
                        cleanName.length <= 60,
                    onClick = { onSave(cleanName) }
                )
            }
        }
    )
}

/**
 * Round 21 Area A P2-2: Settings twin of Setup's
 * years-invalid logic (Round 20 P3-4), against the
 * REMAINING count. A typed years value that is blank
 * (cleared), "." / not a number, zero, or implying a
 * daily target outside 1..10,000,000 cannot stand as a
 * plan: Save blocks and no clamped/stale daily is
 * written. Target-complete (remaining <= 0) years is
 * inert and never invalid.
 */
internal fun editPlanYearsOutOfRange(
    yearsInput: String,
    remainingCount: Long
): Boolean {
    if (remainingCount <= 0L) return false
    val parsedYears = GroupLogic.normalizeDigitInput(yearsInput)
        .trim().toDoubleOrNull()
    if (parsedYears == null || parsedYears <= 0.0) return false
    val impliedDaily = remainingCount.toDouble() /
        (parsedYears * 365.0)
    return impliedDaily >
        DuroodRepository.ONE_CRORE.toDouble() ||
        impliedDaily < 1.0
}

internal fun editPlanYearsInputInvalid(
    yearsInput: String,
    remainingCount: Long
): Boolean {
    if (remainingCount <= 0L) return false
    val parsed = GroupLogic.normalizeDigitInput(yearsInput)
        .trim().toDoubleOrNull()
    return parsed == null || parsed <= 0.0 ||
        editPlanYearsOutOfRange(yearsInput, remainingCount)
}

/**
 * Round 32 Area A F8: Edit Plan years input filter.
 * Digits (Urdu/Arabic/fullwidth normalized) plus ONE
 * decimal separator — a comma or the Arabic decimal
 * separator (U+066B) folds to a dot instead of being
 * dropped, so "1,5" / "1\u066B5" means 1.5 years,
 * not 15. Pure for tests.
 *
 * Round 35 Area A F2/F6: shared by the Setup years
 * field too (its isDigit/'.' twin dropped the comma
 * and read "1,5" as 15 years), and length-capped —
 * an uncapped 100k-digit paste lagged the field and
 * parsed to Infinity behind a misleading range
 * message. 12 chars is far past any real plan
 * (27,397 years already implies under 1/day).
 */
internal const val MAX_YEARS_INPUT_CHARS = 12

internal fun normalizeYearsInput(raw: String): String =
    normalizeYearsInputOrNull(raw) ?: ""

/**
 * Round 61 Area A F3: the refusing twin the
 * fields actually use. A sign, a letter or a
 * slash in the paste refuses the edit WHOLE
 * (null — the caller keeps the previous value),
 * like the integer-field judge: "-1.5" landed
 * as 1.5 years, "1e5" as 15 and "1/2" as 12 —
 * invented plans the user never typed. The
 * one-dot leader (U+2024), ideographic full
 * stop (U+3002) and Urdu full stop (U+06D4)
 * fold to the decimal dot like the Round 60
 * separators instead of dropping to 15 years.
 * The refuse scan stops at the survivor cap,
 * exactly like the collect scan, so a mega
 * paste is still never walked whole. Pure.
 */
internal fun normalizeYearsInputOrNull(
    raw: String
): String? {
    // Round 37 Area A F2: collect-then-stop instead
    // of map/filter/join over the WHOLE raw paste
    // before take(12) — the output only ever depends
    // on the first MAX_YEARS_INPUT_CHARS surviving
    // chars, so scanning past them was pure waste
    // (and copied the mega-paste several times).
    // Callers additionally raw-cap growth at
    // MAX_NUMERIC_INPUT_RAW_CHARS before calling, so
    // a paste of pure non-survivors is refused whole
    // instead of scanned.
    // Survivor test on the RAW char is exact: digit
    // normalization maps digit->digit and leaves the
    // rest, and ',' / U+066B fold to '.', so the
    // surviving set is digits + '.' + ',' + U+066B
    // either way. Only the <=12 survivors are then
    // normalized/folded, never the whole paste.
    // Round 53 Area A (F2): code-point loop — a
    // supplementary-plane Nd digit is a surrogate
    // pair whose halves are not Char.isDigit, so
    // the per-char scan dropped it whole while
    // normalizeDigitInput now folds it. The cap
    // counts survivors, not UTF-16 units, so 12
    // pasted mathematical digits land like 12
    // ASCII ones.
    val survivors = StringBuilder(MAX_YEARS_INPUT_CHARS)
    var survivorCount = 0
    var index = 0
    while (index < raw.length &&
        survivorCount < MAX_YEARS_INPUT_CHARS
    ) {
        val codePoint = Character.codePointAt(raw, index)
        index += Character.charCount(codePoint)
        // Round 61 Area A F3: sign / letter /
        // slash refuse whole (see above).
        // Fullwidth sign and slash twins and
        // the fraction/division slashes count;
        // a letter is any script's (the "e" of
        // 1e5, a pasted unit word).
        if (codePoint == '+'.code ||
            codePoint == '-'.code ||
            codePoint == 0x2212 ||
            codePoint == 0xFF0B ||
            codePoint == 0xFF0D ||
            codePoint == '/'.code ||
            codePoint == 0xFF0F ||
            codePoint == 0x2044 ||
            codePoint == 0x2215 ||
            // Round 62 Area A F5: operator /
            // punctuation pastes refuse whole
            // like the sign/slash class — each
            // dropped silently and invented a
            // plan ("1:30" -> 130, "50%" -> 50,
            // "1;5" -> 15, "1\\2" -> 12,
            // "1\u00F72" -> 12, "2\u00D73" -> 23,
            // "1'5" -> 15, a vulgar fraction /
            // superscript digit vanished).
            // Colon, percent, semicolon,
            // backslash, divide, multiply,
            // apostrophe (fullwidth twins
            // included), vulgar fractions and
            // superscript digits.
            codePoint == ':'.code ||
            codePoint == 0xFF1A ||
            codePoint == 0x02F8 ||
            codePoint == 0x2236 ||
            codePoint == 0xFE55 ||
            codePoint == '%'.code ||
            codePoint == 0xFF05 ||
            codePoint == 0x066A ||
            codePoint == ';'.code ||
            codePoint == 0xFF1B ||
            codePoint == 0x061B ||
            codePoint == '\\'.code ||
            codePoint == 0xFF3C ||
            codePoint == 0x00F7 ||
            codePoint == 0x00D7 ||
            codePoint == '*'.code ||
            codePoint == 0xFF0A ||
            codePoint == 0x2715 ||
            codePoint == 0x2716 ||
            codePoint == '\''.code ||
            codePoint == 0x2019 ||
            codePoint == 0x02BC ||
            codePoint == 0xFF07 ||
            codePoint in 0x00BC..0x00BE ||
            codePoint in 0x2150..0x215E ||
            codePoint == 0x2189 ||
            codePoint == 0x00B2 ||
            codePoint == 0x00B3 ||
            codePoint == 0x00B9 ||
            codePoint in 0x2070..0x2079 ||
            // Round 63 Area A F6: the
            // remaining operator / numeral
            // pastes refuse whole like the
            // sign/slash class — each dropped
            // silently and invented a plan:
            // ^ | < > & (fullwidth twins),
            // subscript digits, circled
            // digits, Roman numerals,
            // permille / per-ten-thousand,
            // small percent, vertical bars,
            // small semicolon, primes,
            // multiply / solidus twins.
            codePoint == '^'.code ||
            codePoint == 0xFF3E ||
            codePoint == '|'.code ||
            codePoint == 0xFF5C ||
            codePoint == '<'.code ||
            codePoint == 0xFF1C ||
            codePoint == '>'.code ||
            codePoint == 0xFF1E ||
            codePoint == '&'.code ||
            codePoint == 0xFF06 ||
            codePoint in 0x2080..0x209C ||
            codePoint in 0x2460..0x24FF ||
            codePoint in 0x2776..0x2793 ||
            codePoint in 0x1F100..0x1F10A ||
            codePoint in 0x2160..0x2188 ||
            codePoint == 0x2030 ||
            codePoint == 0x2031 ||
            codePoint == 0xFE6A ||
            codePoint == 0x00A6 ||
            codePoint == 0x2016 ||
            codePoint in 0xFE31..0xFE34 ||
            codePoint == 0xFE54 ||
            codePoint in 0x2032..0x2037 ||
            codePoint == 0x2057 ||
            codePoint == 0x22C5 ||
            codePoint == 0x2219 ||
            codePoint == 0x2A2F ||
            codePoint == 0x29F8 ||
            codePoint == 0x29F5 ||
            codePoint == 0x29F6 ||
            codePoint == 0x2571 ||
            // Round 64 Area A F9: brackets,
            // quotes, underscore, tilde,
            // $ @ # ? ! =, degree, bullet,
            // ellipsis, dash twins (small
            // forms included), guillemets
            // and arrows refuse whole like
            // the operator class — each
            // dropped silently and
            // invented a plan ("(1.5)" /
            // "1_5" / "1~2" / "50\u00B0" /
            // "1\u20262" / "1\u20132" /
            // "1\u21922" all landed as a
            // number the user never typed).
            codePoint in 0x28..0x29 ||
            codePoint in 0x5B..0x5D ||
            codePoint in 0x7B..0x7D ||
            codePoint in 0xFF08..0xFF09 ||
            codePoint in 0xFF3B..0xFF3D ||
            codePoint in 0xFF5B..0xFF5D ||
            codePoint in 0xFE59..0xFE5E ||
            codePoint in 0x3014..0x301B ||
            codePoint == '"'.code ||
            codePoint == 0xFF02 ||
            codePoint == 0x2018 ||
            codePoint == 0x201C ||
            codePoint == 0x201D ||
            codePoint == 0x201E ||
            codePoint == 0x201F ||
            codePoint == '_'.code ||
            codePoint == 0xFF3F ||
            codePoint == '~'.code ||
            codePoint == 0xFF5E ||
            codePoint == '$'.code ||
            codePoint == 0xFF04 ||
            codePoint == '@'.code ||
            codePoint == 0xFF20 ||
            codePoint == '#'.code ||
            codePoint == 0xFF03 ||
            codePoint == '?'.code ||
            codePoint == 0xFF1F ||
            codePoint == 0x061F ||
            codePoint == '!'.code ||
            codePoint == 0xFF01 ||
            codePoint == '='.code ||
            codePoint == 0xFF1D ||
            codePoint == 0x00B0 ||
            codePoint == 0x2022 ||
            codePoint == 0x2026 ||
            codePoint in 0x2010..0x2015 ||
            codePoint == 0xFE58 ||
            codePoint == 0xFE63 ||
            codePoint == 0x00AB ||
            codePoint == 0x00BB ||
            codePoint == 0x2039 ||
            codePoint == 0x203A ||
            codePoint in 0x2190..0x2194 ||
            codePoint in 0x21D0..0x21D4 ||
            codePoint == 0x27A1 ||
            codePoint == 0x2B05 ||
            Character.isLetter(codePoint)
        ) {
            return null
        }
        // Round 60 Area A F8: fullwidth dot
        // (U+FF0E), Arabic comma (U+060C)
        // and middle dot (U+00B7) are decimal
        // separators like ',' / U+066B —
        // "1\uFF0E5" dropped the dot and read
        // 15 years. Fullwidth comma (the
        // comma twin) folds too.
        // Round 61 Area A F3: one-dot leader
        // (U+2024), ideographic full stop
        // (U+3002) and Urdu full stop
        // (U+06D4) fold the same way.
        if (Character.getType(codePoint) ==
            Character.DECIMAL_DIGIT_NUMBER.toInt() ||
            codePoint == '.'.code ||
            codePoint == ','.code ||
            codePoint == 0x066B ||
            codePoint == 0xFF0E ||
            codePoint == 0x060C ||
            codePoint == 0x00B7 ||
            codePoint == 0xFF0C ||
            codePoint == 0x2024 ||
            codePoint == 0x3002 ||
            codePoint == 0x06D4 ||
            // Round 64 Area A F9: small
            // full stop / Greek ano
            // teleia / Mongolian full
            // stop / two-dot leader /
            // small comma are decimal
            // separators like the dot
            // twins above.
            codePoint == 0xFE52 ||
            codePoint == 0x0387 ||
            codePoint == 0x1803 ||
            codePoint == 0x2025 ||
            codePoint == 0xFE50
        ) {
            survivors.appendCodePoint(codePoint)
            survivorCount++
        }
    }
    return GroupLogic.normalizeDigitInput(
        survivors.toString()
    ).map { ch ->
        if (ch == ',' || ch == '\u066B' ||
            ch == '\uFF0E' || ch == '\u060C' ||
            ch == '\u00B7' || ch == '\uFF0C' ||
            ch == '\u2024' || ch == '\u3002' ||
            ch == '\u06D4' ||
            ch == '\uFE52' || ch == '\u0387' ||
            ch == '\u1803' || ch == '\u2025' ||
            ch == '\uFE50'
        ) {
            '.'
        } else {
            ch
        }
    }.joinToString("")
}

/**
 * Round 35 Area A F6: name-field input guard, shared
 * by Setup / Settings edit-name / Custom counter
 * name. The fields checked TRIMMED length only, so
 * an unbounded whitespace paste was accepted into
 * state (lag + a giant single-line field). Growth
 * is capped at [MAX_NAME_INPUT_CHARS] raw chars
 * (trimmed limit + generous whitespace allowance);
 * shortening is ALWAYS allowed so an over-limit
 * stored name can still be edited down (Round 5/6
 * anti-freeze). Pure for tests.
 */
internal const val MAX_NAME_INPUT_CHARS = 200

internal fun acceptNameInput(
    candidate: String,
    current: String,
    maxTrimmedLength: Int
): Boolean {
    // Shortening is always allowed (anti-freeze).
    if (candidate.length < current.length) return true
    // Round 37 Area A F2: judge the RAW length
    // BEFORE trim() — growth past the raw cap is
    // refused on length alone, without scanning /
    // copying an unbounded whitespace paste just to
    // learn its trimmed length is tiny. The judge
    // below only ever runs on a candidate at/under
    // the raw cap, or a same-length edit of a value
    // already held in state (bounded strip window).
    if (candidate.length > MAX_NAME_INPUT_CHARS &&
        candidate.length > current.length
    ) {
        return false
    }
    // Round 57 Area A F2: judge the CLEANED length,
    // not the trimmed length — 61 RLOs + "Noor"
    // trimmed to 65 and the paste was refused
    // whole (Noor lost) although the name the
    // dialog would save is 4 chars. Embedded
    // invisibles do not count; an invisible-only
    // candidate cleans to empty and is accepted
    // so the dialog shows its blank error with
    // the input kept, like every other judge.
    val cleanedLength =
        boundedStrippedNameCore(candidate)?.length ?: 0
    return cleanedLength <= maxTrimmedLength
}

/**
 * Round 36 Area A F1/F2: generic growth cap for
 * fields whose value is held verbatim in state
 * (Log-a-Date, Settings password dialogs). An
 * unbounded paste was accepted whole — held in
 * state, re-scanned/re-rendered every
 * recomposition. Growth past [maxChars] is
 * REFUSED whole, never truncated into a
 * different value; shortening (or a same-length
 * edit) is always allowed so an over-cap value
 * can still be edited down (anti-freeze, as
 * [acceptNameInput]). Judge the RAW candidate
 * before any normalization so a mega-paste is
 * refused without first copying it. Pure.
 */
internal fun acceptCappedInput(
    candidate: String,
    current: String,
    maxChars: Int
): Boolean =
    candidate.length <= maxChars ||
        candidate.length <= current.length

/**
 * Round 37 Area A F2: raw-growth cap for the numeric
 * fields (add-amount, custom target/current, edit-day
 * / log-a-day count, daily target, years). They ran
 * normalizeDigitInput(raw).filter{isDigit}.take(9|12)
 * — copying/scanning the WHOLE raw paste before the
 * take — so a mega-paste froze the dialog even though
 * only 9-12 chars could ever land. Growth past 32 raw
 * chars is now refused whole via [acceptCappedInput]
 * BEFORE any normalization (32 is generous: the
 * longest legitimate entry is 12 digits, plus room
 * for separators/spaces in a pasted formatted number);
 * in-cap input keeps the exact existing
 * normalize+take truncation and over-max error
 * wording, and shortening is always allowed.
 */
internal const val MAX_NUMERIC_INPUT_RAW_CHARS = 32

/**
 * Round 36 Area A F2: generous cap for the
 * Settings password fields (change-password
 * current/new/confirm, delete-account). Far
 * past any real passphrase — and past any
 * existing long password a user must re-enter
 * to re-authenticate or delete — so the cap
 * only stops a mega-paste freezing the dialog,
 * never a legitimate credential.
 */
internal const val MAX_PASSWORD_INPUT_CHARS = 4_096

/**
 * Round 22 Area A P3-1: Save gate for EditPlan. It must
 * NOT re-check the raw years text for out-of-range: the
 * years field often holds a COMPUTED, 2-decimal formatted
 * value, and with a small remaining count that rounding
 * reads back as out of range — remaining 10 at 1/day
 * formats to "0.03" years, which implies 0.91/day, so
 * the old `!yearsOutOfRange` gate disabled Save on open
 * with no error shown. A years value the user actually
 * TYPED out of range already sets yearsEditInvalid (via
 * editPlanYearsInputInvalid in onValueChange), so that
 * flag alone blocks Save; the computed value never does.
 */
internal fun editPlanSaveEnabled(
    parsedDaily: Int,
    dailyOverMax: Boolean,
    yearsEditInvalid: Boolean,
    targetComplete: Boolean
): Boolean = parsedDaily > 0 && !dailyOverMax &&
    (!yearsEditInvalid || targetComplete)

@Composable
private fun EditPlanDialog(
    initialDailyTarget: Int,
    saveEnabled: Boolean = true,
    // Round 1 Area A: years/daily conversions use the remaining count,
    // not the full crore (defaults to the full target for a fresh plan).
    remainingCount: Long = DuroodRepository.ONE_CRORE,
    onDismiss: () -> Unit,
    onSave: (Int) -> Unit
) {
    val palette = AppThemeColors.palette
    var dailyInput by remember { mutableStateOf(initialDailyTarget.toString()) }
    var yearsInput by remember {
        val yrs = remainingCount.toDouble() / (initialDailyTarget.coerceAtLeast(1) * 365.0)
        // C-P3-2: 2 decimals so the years -> daily round-trip is exact
        // (2600/day shows 10.54, typing 10.54 back gives 2600 again).
        mutableStateOf(String.format(Locale.US, "%.2f", yrs))
    }
    // C-P3-2: typed 0 must stay 0 (Save disabled) — the old coerceIn
    // turned 0 into 1 and enabled Save with a 1/day plan.
    val parsedDaily = dailyInput.toIntOrNull()?.takeIf { it > 0 }?.coerceIn(1, DuroodRepository.ONE_CRORE.toInt()) ?: 0
    // Round 2 Area A P3-15: typing over 10,000,000 silently clamped
    // on Save (field showed 99,999,999, plan became 10,000,000).
    // Say so and block Save until it is in range.
    val dailyOverMax = (dailyInput.toLongOrNull() ?: 0L) > DuroodRepository.ONE_CRORE
    // Round 4 Area A P3: years input whose implied daily target is
    // out of range was silently clamped (tiny years -> 10,000,000/day,
    // huge years -> 1/day) with no warning. Surface it and block
    // Save until the years value is in range; editing the daily
    // field recomputes years back into range.
    // Round 5 Area A P3: remaining == 0 (target complete) — the
    // years conversion divided zero and overwrote the daily field
    // with 1/day when the user touched Years. Years is inert then.
    val targetComplete = remainingCount <= 0L
    val yearsOutOfRange = editPlanYearsOutOfRange(
        yearsInput, remainingCount
    )
    // P2-2: true while the YEARS field holds a typed
    // value that is not a valid plan (cleared / 0 / "."
    // / out of range). Editing daily clears it (daily
    // drives, years reformats); target-complete never
    // sets it. The old dialog left Save enabled on the
    // stale daily when years was cleared, and wrote a
    // clamped daily for out-of-range years.
    var yearsEditInvalid by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        title = { Text("Change 1 Crore Plan", color = palette.onCard) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = yearsInput,
                    enabled = !targetComplete,
                    onValueChange = { raw ->
                        if (targetComplete) return@OutlinedTextField
                        // Round 37 Area A F2: raw cap
                        // before normalization; a refused
                        // mega-paste changes nothing (the
                        // standing yearsEditInvalid and
                        // daily stay exactly as shown).
                        if (!acceptCappedInput(
                                raw, yearsInput,
                                MAX_NUMERIC_INPUT_RAW_CHARS
                            )
                        ) {
                            return@OutlinedTextField
                        }
                        // Round 61 Area A F3: sign /
                        // letter / slash paste refuses
                        // whole — previous value and
                        // error state stay as shown.
                        val filtered =
                            normalizeYearsInputOrNull(raw)
                                ?: return@OutlinedTextField
                        if (filtered.count { it == '.' } <= 1) {
                            yearsInput = filtered
                            if (!editPlanYearsInputInvalid(
                                    filtered, remainingCount
                                )
                            ) {
                                // In-range: implied daily is
                                // within 1..ONE_CRORE, no
                                // clamp needed or shown.
                                val yrs = filtered.toDouble()
                                val computedDaily = ceil(
                                    remainingCount.toDouble() / (yrs * 365.0)
                                ).toLong()
                                dailyInput = computedDaily.toString()
                                yearsEditInvalid = false
                            } else {
                                // Cleared / 0 / "." / out of
                                // range: do NOT write a
                                // clamped or stale daily —
                                // Save blocks until years or
                                // daily holds a valid plan.
                                yearsEditInvalid = true
                            }
                        }
                    },
                    label = { Text("Years to finish") },
                    supportingText = when {
                        targetComplete -> {
                            {
                                Text(
                                    "Target complete — years no longer applies.",
                                    color = palette.onCardSubtext
                                )
                            }
                        }
                        yearsEditInvalid -> {
                            {
                                Text(
                                    when {
                                        yearsInput.isBlank() ->
                                            "Enter the years, or edit the daily target below."
                                        yearsOutOfRange ->
                                            "That needs a daily target outside 1 to 10,000,000."
                                        else ->
                                            "Enter a valid number of years."
                                    },
                                    color = palette.onCardSubtext
                                )
                            }
                        }
                        else -> null
                    },
                    isError = yearsEditInvalid && !targetComplete,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = dailyInput,
                    onValueChange = { raw ->
                        // Round 37 Area A F2: raw cap
                        // before normalization; a refused
                        // mega-paste must not clear a
                        // standing invalid-years block.
                        if (!acceptCappedInput(
                                raw, dailyInput,
                                MAX_NUMERIC_INPUT_RAW_CHARS
                            )
                        ) {
                            return@OutlinedTextField
                        }
                        // Round 4 Area A P3: no silent truncation —
                        // take(8) turned a typed 100000000 into
                        // 10000000 (the max) with no warning. Keep
                        // enough digits for the over-max warning
                        // above to show and block Save instead.
                        // Round 60 Area A F4:
                        // sign/decimal paste refuses
                        // whole.
                        val filtered = GroupLogic
                            .integerInputOrNull(raw, 12)
                            ?: return@OutlinedTextField
                        dailyInput = filtered
                        // P2-2: daily drives again — a
                        // standing invalid years edit no
                        // longer blocks Save (Setup twin).
                        yearsEditInvalid = false
                        val daily = filtered.toLongOrNull()
                        if (daily != null && daily > 0L && !targetComplete) {
                            val computedYears = remainingCount.toDouble() / (daily * 365.0)
                            yearsInput = String.format(Locale.US, "%.2f", computedYears)
                        }
                    },
                    label = { Text("Daily Target") },
                    supportingText = when {
                        dailyOverMax -> {
                            { Text("Maximum is 10,000,000 per day.", color = palette.onCardSubtext) }
                        }
                        // P3-7: blank/zero daily explains
                        // the disabled Save.
                        dailyInput.isBlank() -> {
                            { Text("Enter a daily target, or edit the years above.", color = palette.onCardSubtext) }
                        }
                        dailyInput.toLongOrNull() == 0L -> {
                            { Text("Daily target must be at least 1.", color = palette.onCardSubtext) }
                        }
                        else -> null
                    },
                    isError = dailyOverMax ||
                        dailyInput.isBlank() ||
                        dailyInput.toLongOrNull() == 0L,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
                BlackPillButton(
                    text = "Save",
                    // P3-1: no raw !yearsOutOfRange gate —
                    // computed formatted years (remaining
                    // 10, 1/day -> "0.03") read back out
                    // of range and blocked Save silently;
                    // typed-invalid years already block
                    // via yearsEditInvalid.
                    enabled = saveEnabled && editPlanSaveEnabled(
                        parsedDaily, dailyOverMax,
                        yearsEditInvalid, targetComplete
                    ),
                    onClick = { onSave(parsedDaily) }
                )
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderTimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int) -> Unit,
    saveEnabled: Boolean = true
) {
    val palette = AppThemeColors.palette
    val state = rememberTimePickerState(
        initialHour = initialHour,
        initialMinute = initialMinute,
        is24Hour = false
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        title = { Text("Select Reminder Time", color = palette.onCard) },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                contentAlignment = Alignment.Center
            ) {
                TimePicker(
                    state = state,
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
                        timeSelectorUnselectedContentColor = palette.onCard,
                        clockDialSelectedContentColor = palette.onAccent,
                        clockDialUnselectedContentColor = palette.onCard
                    )
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
                BlackPillButton(
                    text = "Save",
                    enabled = saveEnabled,
                    onClick = { onConfirm(state.hour, state.minute) }
                )
            }
        }
    )
}

@Composable
fun DeleteAccountConfirmDialog(
    onDismiss: () -> Unit,
    onConfirmDelete: () -> Unit,
    onVerifyPassword: suspend (String) -> Result<Unit> = { Result.success(Unit) },
    isGoogleOnly: Boolean = false,
    // Round 12 Area A P3-3: fence claim at verify start.
    // Returns the claim token, null when a delete is already
    // claimed, or -1 when the caller needs no fence (tests).
    // On verify success the claim stays held and ownership
    // passes to onConfirmDelete; on failure/cancel/dismiss
    // onVerifyAbandoned releases exactly that token.
    onVerifyStart: () -> Long? = { -1L },
    onVerifyAbandoned: (Long) -> Unit = {}
) {
    val palette = AppThemeColors.palette
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var isVerifying by remember { mutableStateOf(false) }
    var passwordError by remember { mutableStateOf<String?>(null) }
    // Round 1 A-P2-5: the verify job is retained so dismissing the dialog
    // (back press, tap outside, Cancel) cancels the in-flight verification
    // instead of trapping the user until it finishes. The re-auth itself is
    // also bounded by runAuthWithTimeout now, so the wait is at most ~25s.
    var verifyJob by remember { mutableStateOf<Job?>(null) }
    var verifyClaim by remember { mutableStateOf<Long?>(null) }

    fun abandonVerify() {
        verifyJob?.cancel()
        verifyJob = null
        isVerifying = false
        verifyClaim?.takeIf { it != -1L }?.let(onVerifyAbandoned)
        verifyClaim = null
    }

    AlertDialog(
        onDismissRequest = {
            abandonVerify()
            onDismiss()
        },
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        title = {
            Text(
                text = "Delete Account Permanently?",
                color = palette.onCard,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "This permanently deletes all your Durood Pak counts and profile from this phone and Firestore. Export a backup first if you want to keep your records. " + if (isGoogleOnly) "Tap Delete and confirm with your Google account." else "Enter your password below to confirm.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCardSubtext
                )
                if (!isGoogleOnly) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            // Round 36 Area A F2: growth-capped
                            // (see MAX_PASSWORD_INPUT_CHARS);
                            // refused whole, never truncated.
                            if (acceptCappedInput(
                                    it, password,
                                    MAX_PASSWORD_INPUT_CHARS
                                )
                            ) {
                                password = it
                                passwordError = null
                            }
                        },
                        label = { Text("Enter Password") },
                        singleLine = true,
                        isError = passwordError != null,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("delete_account_password_input")
                    )
                }
                if (passwordError != null) {
                    Text(
                        text = passwordError.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.error,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .testTag("delete_account_password_error")
                            // Round 29 Area A F7: see
                            // Change Password error.
                            .semantics {
                                liveRegion =
                                    LiveRegionMode.Assertive
                            }
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = {
                        abandonVerify()
                        onDismiss()
                    },
                    modifier = Modifier.testTag("delete_account_cancel_button")
                ) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
                BlackPillButton(
                    text = if (isVerifying) "Verifying..." else "Delete",
                    enabled = !isVerifying,
                    onClick = {
                        // Round 54 Area A (F3): isEmpty,
                        // not isBlank — signup accepts
                        // any >=6-char password, spaces
                        // included, and Change Password
                        // already judges its current
                        // password with isEmpty. A
                        // spaces-only password could
                        // never confirm deletion here.
                        if (!isGoogleOnly && password.isEmpty()) {
                            passwordError = "Enter your password to confirm account deletion"
                            return@BlackPillButton
                        }
                        if (!isGoogleOnly && password.length < 6) {
                            passwordError = "Password must be at least 6 characters"
                            return@BlackPillButton
                        }
                        // P3-3: claim the fence BEFORE the
                        // verify starts — logout/export/restore
                        // block for the whole verify window.
                        val claim = onVerifyStart()
                        if (claim == null) {
                            passwordError =
                                "Account deletion is already " +
                                    "in progress — please wait."
                            return@BlackPillButton
                        }
                        verifyClaim = claim
                        isVerifying = true
                        passwordError = null
                        verifyJob = scope.launch {
                            val result = try {
                                onVerifyPassword(password)
                            } catch (e: CancellationException) {
                                if (claim != -1L) {
                                    onVerifyAbandoned(claim)
                                }
                                throw e
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                            isVerifying = false
                            verifyJob = null
                            result.fold(
                                onSuccess = {
                                    // Fence stays claimed;
                                    // ownership passes to the
                                    // confirm handler.
                                    verifyClaim = null
                                    onConfirmDelete()
                                },
                                onFailure = { err ->
                                    if (claim != -1L) {
                                        onVerifyAbandoned(claim)
                                    }
                                    verifyClaim = null
                                    // Round 38 Area A F1: cap
                                    // at this choke point —
                                    // the Google re-auth path
                                    // surfaces its raw
                                    // exception message and
                                    // the password path a
                                    // mapped-but-unbounded
                                    // one; both rendered
                                    // whole (assertive live
                                    // region), and a blank
                                    // message rendered an
                                    // empty error box.
                                    passwordError =
                                        capErrorDetailTextOrNull(
                                            err.message
                                        ) ?: "Incorrect password. " +
                                            "Please try again."
                                }
                            )
                        }
                    },
                    modifier = Modifier.testTag("delete_account_confirm_button")
                )
            }
        }
    )
}

internal fun formatTime12h(hour: Int, minute: Int): String {
    // F7: coerce at format too (defense in depth) —
    // a corrupt 25:90 can never render as "13:90 PM".
    val safeHour = hour.coerceIn(0, 23)
    val safeMinute = minute.coerceIn(0, 59)
    val amPm = if (safeHour >= 12) "PM" else "AM"
    val h12 = when {
        safeHour == 0 -> 12
        safeHour > 12 -> safeHour - 12
        else -> safeHour
    }
    return String.format(
        Locale.US, "%d:%02d %s", h12, safeMinute, amPm
    )
}
