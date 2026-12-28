package com.example.ui

import com.example.safeGetString
import com.example.boundedCleanedNameOrNull
import com.example.boundedDisplayCount
import com.example.boundedDisplayDailyTarget
import com.example.boundedDisplayTotal
import com.example.boundedNameForDisplay
import com.example.boundedNonBlankOrNull
import com.example.boundedTrimmedName
import com.example.capErrorDetailText
import com.example.capErrorDetailTextOrNull
import com.example.composeCappedWithSuffix
import com.example.MAX_ERROR_DETAIL_CHARS
import com.example.joinWarningsCapped
import com.example.saturatingAddLong
import com.example.data.BackupCodec

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryEntry
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementLaunchRequest
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.cappedPastDayActivityMillis
import com.example.announcements.isValidAudienceDateKey
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.httpsUrlForOpening
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.announcements.MilestoneAnnouncementManager
import com.example.announcements.SeenAnnouncementAction
import com.example.badges.MilestoneBadge
import com.example.badges.MilestoneBadgeManager
import com.example.badges.MilestoneBadgeProgress
import com.example.data.DuroodRepository
import com.example.data.GlobalCounterStats
import com.example.data.GlobalStatsCache
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.counterRowNeedsHeal
import com.example.data.local.dayRowNeedsHeal
import com.example.data.local.UserProfileEntity
import com.example.groups.GroupCelebrationNotice
import com.example.groups.GroupCelebrationStore
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.MemberHistoryDoc
import com.example.groups.GroupJoinException
import com.example.groups.GroupJoinFailureKind
import com.example.groups.PendingInviteStore
import com.example.groups.cachedSanitizeGroupMemberDays
import com.example.groups.dropFutureGroupDays
import com.example.groups.filterDaysFromGroupAndJoin
import com.example.groups.freshOtherMemberHistoryDays
import com.example.groups.freshPeriodHistories
import com.example.groups.groupDateKeyOfMillis
import com.example.groups.periodTotals
import com.example.groups.targetPeriodRange
import com.example.groups.mergeSelfGroupDays
import com.example.groups.PeriodTargetProof
import com.example.groups.periodHistoryFetchPlan
import com.example.groups.periodTargetFailureMessage
import com.example.groups.periodTargetProof
import com.example.groups.periodTargetStatusMessage
import com.example.groups.sanitizedSelfGroupDaysMerge
import com.example.groups.sanitizeGroupMemberDays
import com.example.notifications.ReminderScheduler
import com.example.qa.runCatchingCancellable
import com.example.sync.NetworkMonitor
import com.example.sync.SyncWorker
import com.example.ui.auth.AuthFlowStore
import com.example.ui.auth.isSignOutInFlight
import com.example.ui.auth.signOutInFlightState
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.ThemePreferenceStore
import com.example.update.ApkDownloadState
import com.example.update.AppUpdateInfo
import com.example.update.AppUpdateManager
import com.example.update.UpdateDownloadCompleteReceiver
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.TimeoutException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

enum class PostLoginDestination {
    LOGO_LOADING,
    OFFLINE_LOAD_ERROR,
    LINK_BACKUP_PASSWORD,
    SETUP,
    HOME
}

/**
 * Round 15 Area C (P2-3): may the popup-render path record this
 * show (history row + show-once stamp + milestone completion)?
 * An optimistic direct popup — the local copy shown while the
 * live fetch is still in flight — must NOT record, and must NOT
 * consume the once-per-show guard either: the old code set the
 * guard while skipping the history write, so when the fetch
 * confirmed, recordDisplayedDirectAnnouncement saw the guard
 * already set for the same id and returned — a confirmed direct
 * show landed in neither Messages History nor the show-once
 * stamp, and a second tray tap showed it again. Recording waits
 * for confirmation; the confirm path records it then.
 */
internal fun shouldRecordAnnouncementShown(
    isDirect: Boolean,
    isLiveConfirmed: Boolean,
    alreadyRecorded: Boolean
): Boolean = !alreadyRecorded && (!isDirect || isLiveConfirmed)

/**
 * Round 16 Area C (P3-8): bootstrap-retry ownership. A retry
 * job armed for an OLD refresh token breaks out on its
 * token check — but startAnnouncementBootstrapRetry used to
 * return early while ANY job was active, so the NEW token
 * never got its retry and a transient first fetch stayed
 * unretried until the next Home entry. Same token keeps
 * the running job; a different token replaces it.
 */
internal enum class BootstrapRetryAction { KEEP, REPLACE, START }

internal fun bootstrapRetryAction(
    jobActive: Boolean,
    activeToken: Long,
    expectedToken: Long
): BootstrapRetryAction = when {
    !jobActive -> BootstrapRetryAction.START
    activeToken == expectedToken -> BootstrapRetryAction.KEEP
    else -> BootstrapRetryAction.REPLACE
}

/**
 * Round 16 Area C (P3-10): direct-tap transient failure.
 * The retry branch used to run only when there was no local
 * copy, no fallback content AND nothing on screen — a tap
 * whose local copy was refused (paused/expired) or which
 * carried fallback extras got NO retry and, without a
 * queued action, NO feedback either: the tap just died.
 * Retry whenever the optimistic local copy is not already
 * on screen; feedback is owed whenever nothing showable
 * remains (or a queued action was dropped).
 */
internal fun directTapShouldRetry(optimisticShown: Boolean): Boolean =
    !optimisticShown

internal fun directTapFailureMessage(
    optimisticShown: Boolean,
    hasQueuedAction: Boolean
): String? =
    if (!optimisticShown || hasQueuedAction) {
        "Internet is not available. Please tap again when online."
    } else {
        null
    }

/**
 * Round 28 Area A F10: honest feedback when the 100M
 * cap eats part (or all) of an add. Null when the full
 * amount landed. Proper English, existing banner
 * mechanism (statusMessage).
 */
internal fun capFeedbackMessage(
    requested: Long,
    added: Long
): String? = when {
    added >= requested -> null
    added <= 0L ->
        "Maximum count reached (100,000,000). Nothing was added."
    else ->
        "Added ${"%,d".format(java.util.Locale.US, added)} of " +
            "${"%,d".format(java.util.Locale.US, requested)} — " +
            "maximum count reached (100,000,000)."
}


/**
 * Round 33 Area A F5: today's persisted count for the
 * synchronous cap pre-check, judged ONLY from sources
 * keyed to [tapDate]. The old check used
 * latestPersistedToday when its date matched and 0
 * otherwise — after a date refresh the collector had
 * not caught up with, today could already sit at the
 * 100M cap (its row in allDays / uiState) while the
 * check saw 0, accepted, closed the custom-amount
 * dialog and lost the typed amount to a zero-move.
 * Sources: the collector pair, uiState's today pair,
 * and today's allDays row; the max wins (each is a
 * persisted snapshot of the same day). No source
 * keyed to today = 0 (no row for today yet). Pure.
 */
internal fun persistedTodayForCap(
    tapDate: LocalDate,
    latestDate: LocalDate?,
    latestToday: Long,
    uiDate: LocalDate,
    uiToday: Long,
    allDaysCountForTapDate: Long?
): Long = maxOf(
    if (latestDate == tapDate) latestToday else 0L,
    if (uiDate == tapDate) uiToday else 0L,
    allDaysCountForTapDate ?: 0L
)

/**
 * Round 44 Area A F4 + Round 45 F2: synchronous
 * exact-cap refusal only when the RAW today row
 * is in the recent-366 window AND needs no heal,
 * proving the cap is legit. The clamped sources
 * (collector/uiState) read exactly MAX for both a
 * legit cap and a corrupt row; when future-dated
 * rows push today out of the window the raw row
 * is absent and refusing here blocked the DAO
 * heal forever — and a raw row AT exactly MAX
 * with a corrupt baseline/target/stamp was
 * refused the same way, so its heal never ran.
 * Absent or heal-needing raw row: let the DAO
 * judge — a legit cap zero-moves with the same
 * cap message, a corrupt row heals. Pure.
 */
internal fun exactCapRefusal(
    persistedToday: Long,
    rawTodayRowInWindow: Boolean,
    rawRowNeedsHeal: Boolean,
    maxCount: Long
): Boolean =
    persistedToday == maxCount &&
        rawTodayRowInWindow && !rawRowNeedsHeal

/**
 * Round 44 Area A F3: enqueue sync after an
 * increment when anything landed OR a zero-added
 * heal wrote a pending row. A legit zero-move
 * (added 0, nothing written) enqueues nothing.
 * Pure.
 */
internal fun shouldEnqueueAfterIncrement(
    added: Long,
    wrotePending: Boolean
): Boolean = added > 0L || wrotePending

/**
 * Round 33 Area A F5: honest create-counter cap
 * refusal, judged synchronously from the counter
 * count the UI already holds. Null under the cap.
 * Proper English. Pure for tests.
 */
internal fun customCounterCapMessage(
    activeCounterCount: Int,
    maxCounters: Int
): String? = if (activeCounterCount >= maxCounters) {
    "You have reached the limit of $maxCounters " +
        "custom counters. Delete a counter before " +
        "creating a new one."
} else {
    null
}

/**
 * Round 33 Area A F2: the ONE download-observation
 * claim. tryClaim is synchronous and atomic from the
 * caller's thread (Main): the first resume/start
 * wins, every overlapping one is refused until the
 * owner releases. Pure for tests.
 *
 * Round 34 Area A F4: owner token. Release used to
 * be unconditional — a resume probe that missed
 * released the claim a live observation (started
 * during the probe) owned, and cancel released
 * whoever's claim was current. Every claim now
 * returns a token and release only frees the claim
 * for its own token; a stale owner's release is a
 * no-op.
 */
internal class DownloadObservationClaim {
    // Same atomic owner-token shape as
    // AccountOperationClaim below.
    private val owner =
        java.util.concurrent.atomic
            .AtomicReference<Long?>(null)
    private val nextToken =
        java.util.concurrent.atomic.AtomicLong(0L)

    /** Claim if free; the owner token, or null. */
    fun tryClaim(): Long? {
        val token = nextToken.incrementAndGet()
        return if (owner.compareAndSet(null, token)) {
            token
        } else {
            null
        }
    }

    /** Force-claim (a start supersedes the previous
     *  observation); returns the new owner token. */
    fun claim(): Long {
        val token = nextToken.incrementAndGet()
        owner.set(token)
        return token
    }

    /** Free the claim only for its owner. */
    fun release(token: Long): Boolean =
        owner.compareAndSet(token, null)

    fun isClaimed(): Boolean = owner.get() != null
}

/**
 * Round 32 Area A F4: what a stale update-tray tap
 * may do. The announcement watchdog settles
 * isCheckSettled after 2s even offline, so settled
 * alone never proved "latest" — the tap was consumed,
 * the tray cancelled and the latest-version claim
 * made though an update might exist. Only a check
 * that actually completed online with no update may
 * claim latest; an available update opens its
 * dialog; anything else keeps the tray and re-checks.
 * Pure for tests.
 */
internal enum class StaleUpdateTapAction {
    OPEN_DIALOG, CLAIM_LATEST, KEEP_TRAY_AND_RECHECK
}

internal fun staleUpdateTapAction(
    hasAvailableUpdate: Boolean,
    checkCompletedNoUpdate: Boolean
): StaleUpdateTapAction = when {
    hasAvailableUpdate -> StaleUpdateTapAction.OPEN_DIALOG
    checkCompletedNoUpdate ->
        StaleUpdateTapAction.CLAIM_LATEST
    else -> StaleUpdateTapAction.KEEP_TRAY_AND_RECHECK
}

/** Round 20 Area A P3-7: restore success wording —
 *  singular/plural record + entry, and a profile-only
 *  restore (0 records) says so instead of "Restored 0
 *  records safely".
 *  Round 21 Area A P3-4: [restoredItems] counts PERSONAL
 *  records only. Groups were folded into the record
 *  total and then re-announced by the "Includes N
 *  groups" line (double-counted in the telling), and
 *  a ledger-only restore (0 records, group history
 *  days > 0) claimed a profile-only restore while
 *  announcing group history days. Groups/ledger are
 *  announced once, as their own lines; the base says
 *  "backup" when only they restored. */
internal fun restoreSuccessMessage(
    restoredItems: Int,
    restoredGroups: Int,
    restoredLedgerDays: Int,
    skippedEntries: Int,
    warnings: List<String> = emptyList(),
    groupRestoreFailed: Boolean,
    // Round 29 Area B F1: the group half (or its
    // ledger part) was refused because the account
    // changed mid-restore — the personal half that
    // already landed is reported as the partial
    // success it is, never as a full restore.
    groupRestoreAccountChanged: Boolean = false
): String {
    val base = when {
        restoredItems == 1 ->
            "Restored 1 record safely " +
                "(higher local counts preserved)."
        restoredItems > 1 ->
            "Restored $restoredItems records safely " +
                "(higher local counts preserved)."
        restoredGroups > 0 || restoredLedgerDays > 0 ->
            "Restored your backup safely " +
                "(higher local counts preserved)."
        else ->
            "Restored your profile safely " +
                "(higher local counts preserved)."
    }
    val head = base +
        (if (restoredGroups > 0) {
            " Includes $restoredGroups " +
                "group${if (restoredGroups == 1) "" else "s"}."
        } else {
            ""
        }) +
        (if (restoredLedgerDays > 0) {
            " Includes $restoredLedgerDays group history " +
                "day${if (restoredLedgerDays == 1) "" else "s"}."
        } else {
            ""
        }) +
        (if (skippedEntries == 1) {
            " 1 entry skipped."
        } else if (skippedEntries > 1) {
            " $skippedEntries entries skipped."
        } else {
            ""
        })
    val tail = when {
        groupRestoreAccountChanged ->
            " Part of the group backup was not " +
                "restored because the account " +
                "changed — sign in to the original " +
                "account and try restoring again."
        groupRestoreFailed ->
            " Groups could not be restored — " +
                "try restoring again."
        else -> ""
    }
    // Round 38 Area A F2: suffix-aware composition —
    // base + includes + skipped + warnings + the
    // group-failure suffix can pass the banner's
    // 500-char whole-string cap, which cut exactly
    // that suffix (the partial-restore warning).
    // Round 39 Area A F5: the warnings arrive as a
    // list and join WHOLE-or-summarized
    // (joinWarningsCapped) inside the budget the
    // head and tail leave — the old joined string
    // was capped as one segment, cutting the
    // second (stale-backup) sentence mid-word.
    // The tail always survives whole; with no
    // warnings head+tail is far under the cap and
    // returned verbatim.
    val budget = MAX_ERROR_DETAIL_CHARS -
        head.length - 1 - tail.length
    val joined = if (budget > 0) {
        joinWarningsCapped(warnings, budget)
    } else {
        null
    }
    return if (joined == null) {
        // No warnings, or (unreachable with the
        // composed head/tail) no budget for any:
        // summarize rather than truncate.
        if (warnings.any { it.isNotBlank() }) {
            composeCappedWithSuffix(
                prefix = "$head ",
                detail = "+${warnings.count { it.isNotBlank() }} " +
                    "more warning(s) — please contact support.",
                suffix = tail
            )
        } else {
            head + tail
        }
    } else {
        "$head $joined$tail"
    }
}

fun resolvePostLoginDestination(
    isLoading: Boolean,
    hasOfflineLoadError: Boolean,
    hasExistingSetupOrData: Boolean,
    isEmailSignIn: Boolean,
    isGoogleSignedIn: Boolean,
    hasPasswordLinked: Boolean,
    hasSkippedBackupPasswordPrompt: Boolean
): PostLoginDestination {
    if (isLoading) {
        return PostLoginDestination.LOGO_LOADING
    }
    if (hasOfflineLoadError && !hasExistingSetupOrData) {
        return PostLoginDestination.OFFLINE_LOAD_ERROR
    }
    if (hasExistingSetupOrData || isEmailSignIn) {
        return PostLoginDestination.HOME
    }
    if (isGoogleSignedIn && !hasPasswordLinked && !hasSkippedBackupPasswordPrompt) {
        return PostLoginDestination.LINK_BACKUP_PASSWORD
    }
    return PostLoginDestination.SETUP
}

// Fix R5-U-P2-1 (Round 5): the streak / start-date maths behind
// MainUiState's derived fields, shared by the constructor defaults and
// by withAllDays() so both compute from the SAME day list.
private fun computeCurrentStreak(
    days: List<DailyCountEntity>,
    profile: UserProfileEntity?,
    currentDate: LocalDate
): Int {
    // Round 41 Area A F4: corrupt Int.MAX target
    // judged at ONE_CRORE, like every display.
    val profileTarget = boundedDisplayDailyTarget(
        profile?.dailyTarget
            ?: DuroodRepository.DEFAULT_DAILY_TARGET
    ).toLong()
    // Round 64 Area A F12: duplicate
    // dateKey rows judge as ONE day
    // (highest clamped count, latest
    // stamp on a tie — the History
    // dedup), never last-copy-wins by
    // list order.
    val byDate = com.example.ui.screens
        .dedupHistoryDays(days)
        .associateBy { it.dateKey }
    // Round 2 Area A P3-11: judge each day by the target recorded
    // FOR THAT DAY (R4-C9), like History — raising today's target
    // used to retroactively break a streak earned at the old
    // target, and lowering it invented one. Days with no recorded
    // target fall back to the profile target.
    fun targetFor(entry: DailyCountEntity?): Long =
        entry?.dailyTarget?.takeIf { it > 0 }
            ?.let { boundedDisplayDailyTarget(it).toLong() }
            ?: profileTarget
    var cursor = currentDate
    val todayEntry = byDate[cursor.toString()]
    // Round 42 Area A F4: streak judges the clamped
    // count every display shows, never the raw row.
    val todayDone = boundedDisplayCount(
        todayEntry?.count ?: 0L
    ) >= targetFor(todayEntry)
    if (!todayDone) {
        cursor = cursor.minusDays(1)
    }
    var streak = 0
    while (true) {
        val entry = byDate[cursor.toString()]
        if (entry != null &&
            boundedDisplayCount(entry.count) >=
            targetFor(entry)
        ) {
            streak++
            cursor = cursor.minusDays(1)
        } else {
            break
        }
    }
    return streak
}

/**
 * Round 40 Area A F7: plausible display bound for a
 * stored epoch-millis, boundedCloudMillis-style
 * (2000-01-01 .. now + 7 days clock-skew allowance).
 * A corrupt startedAtMillis past Instant's range
 * crashed Home in ofEpochMilli; a far-future one
 * showed a nonsense "Started" date. Out-of-bound
 * reads as unknown (null) so the caller falls
 * through / hides the line — the raw row is
 * untouched. Pure for tests.
 */
internal fun plausibleDisplayMillis(
    millis: Long,
    nowMillis: Long = System.currentTimeMillis()
): Long? = millis.takeIf {
    // Round 60 Area A F1: cap at the 2100
    // ceiling — a wall near Long.MAX made a
    // Long.MAX startedAt "plausible" and
    // Instant.ofEpochMilli(millis) crashed
    // Home, the exact crash this bound
    // exists to prevent.
    it >= 946_684_800_000L &&
        it <= minOf(
            saturatingAddLong(
                nowMillis, 7L * 24L * 60L * 60L * 1000L
            ),
            BackupCodec.MAX_PLAUSIBLE_MILLIS
        )
}

internal fun computeStartDateFormatted(
    days: List<DailyCountEntity>,
    profile: UserProfileEntity?,
    accountCreatedAtMillis: Long,
    nowMillis: Long = System.currentTimeMillis()
): String? {
    // Round 55 Area A F1: earliest VALID/plausible
    // day, judged per row before the min. The old
    // min-then-validate let one corrupt key that
    // sorts first ("0001-01-01", "!junk", a mega
    // key) shadow every real day — parse/plausible
    // rejected it and the Started line hid despite
    // a real history. Length judged before parse
    // (F7: real keys are exactly 10 chars).
    // Round 56 Area A F5: ONE valid range with DAO /
    // backup (2000-01-01 .. today+2 in this zone),
    // judged as a DATE — the old plausible-millis
    // judge allowed today+7 here while DAO/backup
    // refused past today+2, and rejected
    // 2000-01-01 east of UTC (its start-of-day
    // millis sit before the 2000-01-01T00:00Z floor).
    val zoneId = ZoneId.systemDefault()
    val today = try {
        Instant.ofEpochMilli(nowMillis)
            .atZone(zoneId).toLocalDate()
    } catch (_: Exception) {
        LocalDate.now(zoneId)
    }
    val earliestDay = days.mapNotNull { day ->
        val key = day.dateKey
        if (BackupCodec.isValidDateKey(key, today)) {
            try {
                LocalDate.parse(key)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
    }.minOrNull()
    // C-P3-8: the fallback used to end at profile.updatedAtMillis, which
    // changes on EVERY profile edit (name, target...) — Home then showed
    // the last edit date as the start date. No date is better than a
    // wrong one: with no real start known, the "Started ..." line hides.
    // Started precedence untouched (owner decision):
    // profile startedAt, then account creation, then
    // the earliest valid day.
    val millis = profile?.startedAtMillis
        ?.let { plausibleDisplayMillis(it, nowMillis) }
        ?: plausibleDisplayMillis(
            accountCreatedAtMillis, nowMillis
        )
    if (millis != null) {
        return Instant.ofEpochMilli(millis)
            .atZone(zoneId)
            .toLocalDate()
            .format(START_DATE_FORMATTER)
    }
    return earliestDay?.format(START_DATE_FORMATTER)
}

// Fix 122 (Round 7 U-P3-6): the "dd MMM yyyy" formatter was created on
// every start-date computation — once per uiState emission. One shared
// instance; DateTimeFormatter is thread-safe.
private val START_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.US)

data class MainUiState(
    val isLoading: Boolean = true,
    val initialLoadOfflineError: Boolean = false,
    val profile: UserProfileEntity? = null,
    val allDays: List<DailyCountEntity> = emptyList(),
    val customCounters: List<CustomCounterEntity> = emptyList(),
    val totalCount: Long = 0L,
    val todayCount: Long = 0L,
    val hasPendingSync: Boolean = false,
    val pendingSyncDaysCount: Int = 0,
    val pendingSyncDuroodCount: Long = 0L,
    val isOnline: Boolean = true,
    val isSyncing: Boolean = false,
    // Round 5 Area A P2: account deletion in flight — Settings
    // blocks Logout (and the VM blocks mutations) until it ends.
    val isDeletingAccount: Boolean = false,
    // Round 9 Area A P2: restore/export in flight — Settings
    // blocks Logout during them too (signing out mid-restore
    // stranded it half-applied; mid-export lost the backup).
    // They exposed no state before, so only delete blocked it.
    val isRestoringBackup: Boolean = false,
    val isExportingBackup: Boolean = false,
    // Round 10 Area A P2-1: sign-out in flight — Settings blocks
    // logout/delete/export/restore rows and the VM blocks every
    // mutable operation until the teardown lands.
    val isSigningOut: Boolean = false,
    val statusMessage: String? = null,
    // Round 24 Area A F2: generation of statusMessage
    // (same-text replacements get a new one).
    val statusMessageGeneration: Long = 0L,
    val lastSyncErrorMessage: String? = null,
    val accountCreatedAtMillis: Long = 0L,
    val currentDate: LocalDate = LocalDate.now(),
    val availableUpdate: AppUpdateInfo? = null,
    val showUpdateDialog: Boolean = false,
    val isUpdateCheckSettled: Boolean = true,
    val isPreparingUpdate: Boolean = false,
    val isDownloadingUpdate: Boolean = false,
    val updateDownloadProgress: Float? = null,
    val updateDownloadStatusText: String? = null,
    val needsInstallUnknownAppsPermission: Boolean = false,
    val pendingApkInstallReady: Boolean = false,
    val updateErrorMessage: String? = null,
    val forcedUpdateEscapeAvailable: Boolean = false,
    val globalStats: GlobalCounterStats? = null,
    val activeAnnouncement: AnnouncementItem? = null,
    val isDirectAnnouncement: Boolean = false,
    val announcementHistory: List<AnnouncementHistoryEntry> = emptyList(),
    val announcementHistoryLoaded: Boolean = false,
    val badgeProgress: MilestoneBadgeProgress = MilestoneBadgeManager.evaluatePureProgress(0L),
    val pendingMilestoneBadge: MilestoneBadge? = null,
    val userGroups: List<GroupItem> = emptyList(),
    val userGroupsLoaded: Boolean = false,
    // Round 6 Area B P3 (hub counting): slots actually
    // occupied (pending delete/leave excluded), not raw
    // list size.
    val userGroupSlotCount: Int = 0,
    val pendingGroupCelebration: GroupCelebrationNotice? = null,
    val isGroupRefreshing: Boolean = false,
    val isJoiningGroup: Boolean = false,
    // Fix 142 (Round 9 L2-P1-2): the member whose Make/Remove owner tap
    // is in flight — the detail screen disables that row's tap target
    // while the cloud write runs, instead of looking dead.
    val groupOwnerActionUserId: String? = null,
    val themeMode: AppThemeMode = AppThemeMode.BLACK_AND_WHITE
) {
    // S2(c) → Fix 122 (Round 7 U-P2-1): these five used to be constructor
    // values computed on EVERY combine emission — every counter tap re-ran
    // 4+ passes over the 366-day list plus a map build plus a formatter,
    // even when the reading screen was not Stats. They are now lazy:
    // computed once per state instance, only when actually read. Home
    // reads only startDateFormatted; Stats reads the other four. They are
    // intentionally NOT constructor params, so two states that differ
    // only in these values are equal and the StateFlow does not re-emit
    // for them. A copy(allDays = ...) gets fresh values from the new
    // list automatically — withAllDays() below is now just that copy
    // (R5-U-P2-1's full-history fix still holds: the values follow
    // allDays, whatever window it carries).
    // Round 42 Area A F4: active/best judge the
    // clamped count — a raw Long.MAX (future/mega
    // key) day outranked every real day, then
    // displayed clamped beside its nonsense date.
    // Round 58 Area A F4: ONE valid-days list for
    // active/best/average — the clamped count
    // alone let a corrupt future day win the tie
    // (DAO dateKey DESC put 2999-01-01 first, both
    // clamped to the cap, maxBy kept it) and an
    // invalid/ancient key counted active and fed
    // the average. Valid = BackupCodec's window,
    // 2000-01-01..today+2 (owner-decision
    // today+1/+2 count: the +2 allowance is kept
    // consistent with backup/cloud/heal judges).
    private val validStatsDays:
        List<DailyCountEntity> by lazy {
            // Round 64 Area A F12:
            // duplicate dateKey rows count
            // ONCE in active/best/average
            // (the History dedup: highest
            // clamped count wins).
            com.example.ui.screens
                .dedupHistoryDays(allDays)
                .filter {
                    BackupCodec.isValidDateKey(
                        it.dateKey, currentDate
                    )
                }
        }
    val activeDaysCount: Int by lazy {
        validStatsDays.count {
            boundedDisplayCount(it.count) > 0L
        }
    }
    val bestDay: DailyCountEntity? by lazy {
        validStatsDays
            .filter { boundedDisplayCount(it.count) > 0L }
            .maxByOrNull { boundedDisplayCount(it.count) }
    }
    // Fix 322 Step 12: round instead of truncating — 101 over 3 days is
    // 34 a day, not 33. (Exact averages are unchanged.)
    val averagePerActiveDay: Long by lazy {
        // Round 41 Area A F4: each day clamped
        // before summing — a corrupt negative /
        // Long.MAX day poisoned the average raw.
        if (activeDaysCount == 0) 0L
        else boundedDisplayCount(
            // Round 64 Area A F12: the
            // clamped-day sum saturates —
            // a duplicate/corrupt-heavy
            // list wrapped sumOf past
            // Long.MAX and the average
            // went negative before the
            // display clamp.
            (validStatsDays.fold(0L) { acc, day ->
                saturatingAddLong(
                    acc, boundedDisplayCount(day.count)
                )
            } + activeDaysCount / 2) /
                activeDaysCount
        )
    }
    val currentStreak: Int by lazy { computeCurrentStreak(allDays, profile, currentDate) }
    val startDateFormatted: String? by lazy {
        computeStartDateFormatted(allDays, profile, accountCreatedAtMillis)
    }
    // Fix 122 (Round 7 U-P2-1 + U-P3-7): the five derived values are lazy
    // now, so swapping the list is all this has to do — the values follow
    // from the new list on first read. Stats passes the FULL history here;
    // the values it reads are computed from that full list, not from the
    // 366-day window the ViewModel combines (R5-U-P2-1 still holds).
    fun withAllDays(days: List<DailyCountEntity>): MainUiState = copy(allDays = days)

    // Round 40 Area A F6: bounded display name —
    // Home Welcome, the Settings subtitle and the
    // edit-name seed all read this; a corrupt mega
    // stored name rendered/spoke/edited whole (and
    // ifBlank scanned it) every recomposition. The
    // raw profile row is untouched.
    val displayName: String
        get() = boundedNameForDisplay(
            profile?.displayName, "Friend"
        )

    val dailyTarget: Int
        // Round 41 Area A F4: 1..ONE_CRORE — a
        // corrupt Int.MAX/day rendered raw on
        // Home/Counter/Stats/Settings.
        get() = boundedDisplayDailyTarget(
            profile?.dailyTarget
                ?: DuroodRepository.DEFAULT_DAILY_TARGET
        )

    val setupCompleted: Boolean
        get() = profile?.setupCompleted ?: false

    val hasExistingDataOrSetup: Boolean
        get() = setupCompleted || totalCount > 0L || allDays.isNotEmpty() || customCounters.isNotEmpty()

    val remaining: Long
        get() = (DuroodRepository.ONE_CRORE - totalCount).coerceAtLeast(0L)

    val progressFraction: Float
        get() = (totalCount.toDouble() / DuroodRepository.ONE_CRORE.toDouble()).toFloat().coerceIn(0f, 1f)

    val progressPercentFormatted: String
        get() {
            // Round 1 Area A: %.2f rounding showed 100.00% while counts
            // were still left (9,999,999 / 1 Crore). Cap the display
            // below 100 until the target is actually complete.
            val percent = progressFraction * 100f
            val capped = if (remaining > 0L) minOf(percent, 99.99f) else percent
            return String.format(java.util.Locale.US, "%.2f%%", capped)
        }

    val todayRemaining: Long
        get() = (dailyTarget.toLong() - todayCount).coerceAtLeast(0L)

    // Round 1 Area A: credit today's remaining target. The old
    // ceil(remaining / target) added a full extra day whenever today
    // was still incomplete — remaining == one day's target with
    // nothing counted today finished "tomorrow" instead of today.
    // daysLeft is the number of days AFTER today still needed at the
    // daily target, which is also the finish-date offset.
    val daysLeft: Long
        get() = when {
            remaining <= 0L -> 0L
            remaining <= todayRemaining -> 0L
            else -> ceil((remaining - todayRemaining).toDouble() / dailyTarget.toDouble()).toLong()
        }

    val estimatedFinishDate: LocalDate
        get() = currentDate.plusDays(daysLeft)
}

// Fix 320 (9 Dec 2026): one member's GROUP-ONLY Durood history inside
// a group. days = the member's daily counts (dateKey -> count) as
// DailyCountEntity rows, rendered with the same Year → Month → Week →
// Day blocks as the own History screen. The days come from the group's
// own daily ledger / member_history doc — never the personal Room
// history. Null = no member-history screen open.
data class MemberHistoryUiState(
    val groupId: String,
    val memberId: String,
    val displayName: String,
    val days: List<DailyCountEntity>,
    val dailyTarget: Int,
    val isLoading: Boolean,
    val errorMessage: String?
)

// Fix 320 (9 Dec 2026): every member's GROUP-ONLY Durood daily record
// for the open group, so the detail screen can sum Week / Month /
// Custom periods without another fetch per period. Self comes from
// this group's own daily ledger (local, always fresh, no network);
// other members come from groups/{groupId}/member_history/{userId}
// (group-members only). Empty map + no error = no history loaded yet.
data class GroupPeriodHistoriesUiState(
    val groupId: String = "",
    val histories: Map<String, MemberHistoryDoc> = emptyMap(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    // Round 39 Area B N3: members deferred past the
    // bounded fetch cap — honest partial state, not
    // an error and not a guessed zero.
    val deferredMemberCount: Int = 0,
    // 27 Dec 2026 (owner bug: history spinner ghoomta raha):
    // when this state last finished loading, so re-entering
    // detail/history reuses a fresh load instead of
    // cancelling it and re-fetching every member.
    val loadedAtMillis: Long = 0L
)

/**
 * Round 24 Area A F2: one status message + its generation,
 * swapped atomically. Status used to be a bare
 * MutableStateFlow<String?> with no generation (unlike the
 * Settings local notice, Round 12): a same-text replacement
 * emitted nothing, so the Settings banner timer kept the
 * FIRST message's deadline and wiped the second early, the
 * snackbar consumed-check compared text only, and every
 * clear was an unguarded wipe of whatever was current.
 * Every set — same text included — now bumps the
 * generation in the same atomic state, timers/consumed
 * tracking key on it, and clears are generation-guarded.
 */
internal data class StatusMessageState(
    val text: String?,
    val generation: Long
)

internal class StatusMessageHolder {
    val state = MutableStateFlow(StatusMessageState(null, 0L))
    private val lock = Any()

    var value: String?
        get() = state.value.text
        set(newValue) {
            synchronized(lock) {
                // Round 37 Area A F1: cap at the setter
                // choke point — callers feed raw
                // e.message / localizedMessage, and the
                // banner + snackbar rendered (and
                // TalkBack spoke) the whole string.
                // Blank reads as no message (the
                // Settings banner showed an empty box).
                state.value = StatusMessageState(
                    capErrorDetailTextOrNull(newValue),
                    state.value.generation + 1L
                )
            }
        }

    /** Clear only the exact generation that was shown —
     *  never a newer message (even with the same text)
     *  that replaced it while a timer/snackbar ran. */
    fun clearIfCurrent(generation: Long) {
        synchronized(lock) {
            val current = state.value
            if (current.generation == generation &&
                current.text != null
            ) {
                state.value = StatusMessageState(
                    null,
                    current.generation + 1L
                )
            }
        }
    }
}

/**
 * Round 10 Area A P3-2: backup export/restore transfer state held
 * by the ViewModel, not by Settings composition. The export bytes
 * and the picked restore JSON used to live in plain `remember`:
 * rotating with the file picker open lost them, and the picker
 * callback then left the (already truncated) chosen file empty
 * with no error. VM-held state survives rotation and navigation;
 * only process death can still lose the bytes, and Settings
 * reports that instead of silently writing nothing.
 */
class BackupTransferState {
    val pendingRestoreJson = MutableStateFlow<String?>(null)
    val exportInFlight = MutableStateFlow(false)
    val restoreReadInFlight = MutableStateFlow(false)
    // Export bytes are generated before the picker launches; if
    // generation finishes while Settings is not composed, the
    // picker launch waits here until Settings returns.
    val exportPickerPending = MutableStateFlow(false)

    // Round 11 Area A P3-1: Settings notices from app-scope
    // work (export write, restore read, credential clear)
    // live here, VM-held — a plain remember notice was lost
    // when the user navigated away before the result landed.
    // Round 12 Area A P3-11: every notice carries a generation.
    // The clear used to be a check-then-set on the TEXT: a
    // newer notice with the SAME text (e.g. a second
    // "Backup saved successfully.") was cleared by the first
    // notice's timer, and a notice landing between the check
    // and the set was wiped unseen. Generation + lock make
    // the clear atomic and same-text-safe; Settings keys its
    // auto-clear timer on the generation so a same-text
    // replacement restarts the full display time.
    val notice = MutableStateFlow<String?>(null)
    val noticeGeneration = MutableStateFlow(0L)
    private val noticeLock = Any()

    fun setNotice(message: String?) {
        synchronized(noticeLock) {
            noticeGeneration.value += 1L
            // Round 37 Area A F1: same banner, same
            // cap as StatusMessageHolder — a local
            // notice is never rendered whole past
            // the bound, whatever composed it.
            notice.value =
                capErrorDetailTextOrNull(message)
        }
    }

    /** Claim-safe clear: only the exact notice generation that
     *  was shown is cleared, never a newer one (even with the
     *  same text) that replaced it. A null generation keeps
     *  the legacy text-only check for old callers. */
    fun clearNoticeIfCurrent(shown: String?, generation: Long? = null) {
        synchronized(noticeLock) {
            if (generation != null &&
                generation != noticeGeneration.value
            ) {
                return
            }
            if (notice.value == shown) {
                noticeGeneration.value += 1L
                notice.value = null
            }
        }
    }

    // Round 11 Area A P2-3: claimed synchronously the instant
    // the user confirms delete, covering the credential-clear
    // window before the VM delete fence starts. Logout /
    // export / restore block on it; the VM clears it when the
    // delete starts or is dropped (with a clear message).
    // Round 12 Area A P3-3: the claim is now taken at
    // password-verify START (see DeleteAccountConfirmDialog)
    // and carries a token, so a failed/cancelled verify
    // releases exactly its own claim and a logout can no
    // longer slip into the verify window and strand the
    // confirmed delete (its drop notice died with the VM).
    val deleteConfirmInFlight = MutableStateFlow(false)
    // Round 13 Area A P3-4: one gate lock serializes the
    // export / restore-read / delete-confirm CLAIMS against
    // each other. The export picker+write and the restore
    // read live in this state (not the VM account-operation
    // flag, which releases after export generation), so a
    // delete could start while a picker write was still in
    // flight and hand back a resurrectable backup of the
    // deleted account — or stash a restore JSON mid-delete.
    // Delete now blocks while export/restore-read runs, like
    // logout already did; the claims check each other under
    // this lock so the check-and-claim cannot race.
    private val transferGateLock = Any()
    private val deleteClaimLock = Any()
    private var deleteClaimGeneration = 0L
    private var activeDeleteClaim: Long? = null

    /** Claim the delete-confirm fence; null = already
     *  claimed, or an export / restore-read is in flight
     *  (P3-4: delete blocks until they finish). */
    fun claimDeleteConfirmToken(): Long? =
        synchronized(transferGateLock) {
            synchronized(deleteClaimLock) {
                if (deleteConfirmInFlight.value ||
                    exportInFlight.value ||
                    restoreReadInFlight.value
                ) {
                    return@synchronized null
                }
                deleteConfirmInFlight.value = true
                val token = ++deleteClaimGeneration
                activeDeleteClaim = token
                token
            }
        }

    fun claimDeleteConfirm(): Boolean =
        claimDeleteConfirmToken() != null

    fun isDeleteConfirmClaimCurrent(token: Long?): Boolean =
        synchronized(deleteClaimLock) {
            token != null && token == activeDeleteClaim &&
                deleteConfirmInFlight.value
        }

    /** Token-safe clear: a stale verify releases nothing. */
    fun clearDeleteConfirm(token: Long?): Boolean =
        synchronized(deleteClaimLock) {
            if (token == null || token != activeDeleteClaim) {
                return@synchronized false
            }
            activeDeleteClaim = null
            deleteConfirmInFlight.value = false
            true
        }

    fun clearDeleteConfirm() {
        synchronized(deleteClaimLock) {
            activeDeleteClaim = null
            deleteConfirmInFlight.value = false
        }
    }

    // Round 12 Area A P2-3: restore-read claim/generation,
    // like the export claim. The read was unclaimed: pick a
    // slow file, pick a second file, and the slower FIRST
    // read landed last and overwrote the second pick's
    // pending JSON (the confirm dialog then restored the
    // wrong file), and its finally cleared restoreReadInFlight
    // while the second read still ran (logout unblocked
    // mid-read). Each pick claims a generation; only the
    // latest claim may stash the JSON, show a notice, or
    // clear the in-flight flag. A newer pick supersedes —
    // it is never blocked by the older read.
    private val restoreClaimLock = Any()
    private var restoreClaimGeneration = 0L
    private var activeRestoreClaim: Long? = null

    /** Claim the restore-read slot, superseding any older
     *  read still in flight. Returns the claim token, or -1
     *  when a delete-confirm is in flight (P3-4: a pick
     *  landing mid-delete must not stash a restore).
     *  Round 17 Area A P3-4: also -1 while an export runs —
     *  export and restore are mutually fenced at the
     *  transfer layer too (the VM account-operation claim
     *  releases after export GENERATION, so a restore
     *  could land during the export picker/write and the
     *  file silently held pre-restore bytes; the reverse
     *  exported a half-restored snapshot). */
    fun claimRestoreRead(): Long = synchronized(transferGateLock) {
        synchronized(restoreClaimLock) {
            if (deleteConfirmInFlight.value ||
                exportInFlight.value
            ) {
                return@synchronized -1L
            }
            val token = ++restoreClaimGeneration
            activeRestoreClaim = token
            restoreReadInFlight.value = true
            token
        }
    }

    fun isRestoreClaimCurrent(token: Long): Boolean =
        synchronized(restoreClaimLock) {
            token == activeRestoreClaim
        }

    /** Stash the picked JSON only if this read is still the
     *  latest pick. False = superseded, discard silently. */
    fun stashPendingRestore(json: String, token: Long): Boolean =
        synchronized(restoreClaimLock) {
            if (token != activeRestoreClaim) {
                return@synchronized false
            }
            pendingRestoreJson.value = json
            true
        }

    /** Finish a restore read: only the latest claim clears
     *  the in-flight flag. False = superseded. */
    fun finishRestoreRead(token: Long): Boolean =
        synchronized(restoreClaimLock) {
            if (token != activeRestoreClaim) {
                return@synchronized false
            }
            activeRestoreClaim = null
            restoreReadInFlight.value = false
            true
        }

    @Volatile
    var pendingExportBytes: ByteArray? = null
        private set

    // Round 47 Area A F1: quarantine warnings from
    // the export generation (invalid-identity rows
    // left out of the backup) ride WITH the bytes
    // under the same claim, so Settings can join
    // them into the notice shown when the picker
    // returns. They used to be set as the status
    // message BEFORE the picker launched: the
    // Settings banner auto-cleared it in 4s while
    // the picker was open, "Backup saved
    // successfully." overwrote it on save, and a
    // cancel lost it entirely — the warning was
    // effectively invisible.
    @Volatile
    var pendingExportWarnings: List<String> = emptyList()
        private set

    /** Bytes + warnings taken together at picker
     *  return — one claim, one outcome. */
    data class ExportPayload(
        val bytes: ByteArray,
        val warnings: List<String>
    )

    // Round 11 Area A P3-1: export claim token. A double-tap
    // used to launch two generations (the in-flight flow had
    // not recomposed yet) and the second one's clearExport()
    // wiped the first one's bytes/in-flight state. Only the
    // claim holder may stash/clear.
    private val exportClaimLock = Any()
    private var exportClaimGeneration = 0L
    private var activeExportClaim: Long? = null

    /** Claim the export slot; null = an export already
     *  runs, a delete-confirm is in flight (P3-4), or a
     *  restore read is in flight (Round 17 Area A P3-4
     *  mutual fence — see claimRestoreRead). */
    fun claimExport(): Long? = synchronized(transferGateLock) {
        synchronized(exportClaimLock) {
            if (exportInFlight.value ||
                deleteConfirmInFlight.value ||
                restoreReadInFlight.value
            ) {
                return@synchronized null
            }
            exportInFlight.value = true
            // Round 47 Area A F1: a new claim starts
            // with no warnings — a previous export's
            // warning can never ride into this one.
            pendingExportWarnings = emptyList()
            val token = ++exportClaimGeneration
            activeExportClaim = token
            token
        }
    }

    fun stashExportBytes(
        bytes: ByteArray,
        claim: Long? = null,
        warnings: List<String> = emptyList()
    ): Boolean =
        synchronized(exportClaimLock) {
            if (claim != null && claim != activeExportClaim) {
                return@synchronized false
            }
            pendingExportBytes = bytes
            pendingExportWarnings = warnings
            exportPickerPending.value = true
            true
        }

    fun takeExportBytes(): ByteArray? = synchronized(exportClaimLock) {
        val bytes = pendingExportBytes
        pendingExportBytes = null
        pendingExportWarnings = emptyList()
        exportPickerPending.value = false
        bytes
    }

    /** Round 47 Area A F1: picker-return take —
     *  bytes and their quarantine warnings leave
     *  together, exactly once. Empty bytes = the
     *  stash is gone (process death while the
     *  picker was open takes the warnings with
     *  it; generation requires non-empty bytes, so
     *  empty unambiguously means lost). */
    fun takeExportPayload(): ExportPayload =
        synchronized(exportClaimLock) {
            val payload = ExportPayload(
                bytes = pendingExportBytes ?: ByteArray(0),
                warnings = pendingExportWarnings
            )
            pendingExportBytes = null
            pendingExportWarnings = emptyList()
            exportPickerPending.value = false
            payload
        }

    /** Claim-safe clear: a stale claim clears nothing. */
    fun clearExport(claim: Long? = null): Boolean =
        synchronized(exportClaimLock) {
            if (claim != null && claim != activeExportClaim) {
                return@synchronized false
            }
            pendingExportBytes = null
            pendingExportWarnings = emptyList()
            exportPickerPending.value = false
            exportInFlight.value = false
            activeExportClaim = null
            true
        }

    /** Finish the picker write for the current claim. */
    fun finishExport() {
        clearExport()
    }
}

class MainViewModel(
    private val repository: DuroodRepository,
    private val currentUserId: String,
    private val fallbackDisplayName: String,
    private val accountCreatedAtMillis: Long,
    private val appContext: Context,
    private val isEmailSignInProvider: Boolean = false,
    private val isGoogleSignedInProvider: Boolean = false
) : ViewModel() {

    private val currentDateFlow = MutableStateFlow(LocalDate.now())
    private val isSyncingFlow = MutableStateFlow(false)
    private val syncInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private var syncJob: Job? = null
    private var syncStartedAtMillis: Long = 0L
    // Fix 135 (Round 9 B4): generation counter for triggerSync — the old
    // job's finally{} runs asynchronously after cancel(), so it used to
    // clear the NEW sync's flags mid-run. Only the latest generation's
    // finally clears the flags.
    private var syncGeneration = 0
    // Round 13 Area A P2-2: bumped on every reminder edit
    // (at entry, before the async write). A schedule path
    // holding a pre-edit profile snapshot (ensure on open,
    // post-sync re-arm, a superseded edit) must never land
    // its stale times over the newer edit — see
    // scheduleRemindersFromLatestProfile.
    private val reminderEditGeneration = AtomicLong(0L)
    // Round 4 Area A P1/P2: delete / restore / export are mutually
    // exclusive account operations. A double-tap on Delete launched
    // two deletes (double group-leave, double tombstone); an export
    // or restore racing a delete read/wrote half-deleted state or
    // handed back a resurrectable backup of the deleted account.
    // The flag is claimed synchronously on the calling thread,
    // before any coroutine launches, so the second tap sees it.
    // Round 16 Area A P3-1: tokenized claim — a late
    // abort/finally from a superseded restore/export/
    // delete releases only its OWN claim, never the
    // operation that claimed after it (the bare boolean
    // let a stale restore abort clear a live delete's
    // claim, admitting a second account operation).
    private val accountOperationClaim = AccountOperationClaim()
    // True only while a delete owns the flag — triggerSync is
    // blocked (and the in-flight sync cancelled) for its duration.
    // Round 5 Area A P2: a StateFlow so the UI can block Logout
    // while a delete runs; mutations check it in the VM.
    private val deleteInFlightFlow = MutableStateFlow(false)
    private val deleteInFlight: Boolean get() = deleteInFlightFlow.value
    // Round 9 Area A P2: restore/export in-flight state for
    // the UI (logout block). Set synchronously with the
    // account-operation claim, cleared on every exit.
    private val restoreInFlightFlow = MutableStateFlow(false)
    private val exportInFlightFlow = MutableStateFlow(false)
    // Round 10 Area A P3-2: see BackupTransferState.
    val backupTransferState = BackupTransferState()
    // Round 9 Area A P2: the init stores load, kept so a
    // failed delete can tell it was cancelled and re-run it.
    private var initialStoresJob: Job? = null
    // Round 6 Area A P1: every launchSafe mutation is tracked so
    // account deletion can cancel AND WAIT for in-flight
    // mutations instead of racing them — the entry/execution
    // check alone let a mutation that started a moment before
    // Delete keep writing through the wipe.
    private val mutationJobs: MutableSet<Job> =
        java.util.Collections.newSetFromMap(
            java.util.concurrent.ConcurrentHashMap<Job, Boolean>()
        )
    private val statusMessageFlow = StatusMessageHolder()
    // R1 sync-error surfacing: the last sync failure, if any — shown
    // persistently in Settings DATA & BACKUP until the next successful sync.
    // Silent (auto) syncs used to swallow failures entirely, so a broken
    // sync only showed up as a stuck total days later.
    private val lastSyncErrorFlow = MutableStateFlow<String?>(null)
    private val initializedFlow = MutableStateFlow(false)
    private val initialLoadOfflineErrorFlow = MutableStateFlow(false)
    // Fix 304 (code 125, launch crash 5 Dec 2026): a local-database
    // failure (e.g. a failed Room migration) must never crash the app
    // or masquerade as "no account" — the Room observe flows below
    // degrade to their empty fallbacks and this flag routes the user
    // to the retry screen (OFFLINE_LOAD_ERROR) instead of Setup. The
    // local session is kept; nothing is created or wiped. A failed
    // cloud read is the same story: retry/offline, never "new account".
    private val databaseErrorFlow = MutableStateFlow(false)

    // Round 14 Area A P3-2: how many database flows are
    // currently in their retry loop. The error flag is
    // count > 0, so one flow recovering does not clear
    // the error screen while another is still failing.
    private val databaseErrorFlowCount = AtomicLong(0L)
    // Round 15 Area A P3-6: serialises count + flag updates.
    private val databaseErrorLock = Any()

    /**
     * Round 16 Area A P2-3: the error flag is DERIVED
     * from the failing-flow count under the lock, never
     * reset bare. Initial-load retry used to set it
     * false while flows were still failing (count > 0),
     * dropping the error screen over a broken database
     * and leaving flag/count disagreeing.
     */
    private fun refreshDatabaseErrorFlagFromCount() {
        synchronized(databaseErrorLock) {
            databaseErrorFlow.value =
                databaseErrorFlagForCount(
                    databaseErrorFlowCount.get()
                )
        }
    }

    /**
     * Round 14 Area A P3-2: retry, never die. The old
     * catch{ emit(fallback) } COMPLETED the flow after one
     * database error — every collector (UI state, widget
     * counts, history) froze on the fallback for the rest
     * of the process, even after the database recovered,
     * and the widget collector cached the fallback 0/0
     * over the real counts. Now: emit the fallback (UI
     * flows only), back off, and resubscribe; a real
     * emission clears this flow's error contribution.
     * [emitFallbackOnError] = false for the widget counts:
     * on error they emit NOTHING, so the last real counts
     * stay cached/rendered instead of 0/0.
     */
    private fun <T> Flow<T>.catchDatabaseError(
        fallback: T,
        emitFallbackOnError: Boolean = true
    ): Flow<T> {
        val upstream = this
        // Round 15 Area A P3-6: the failing flag is
        // PER-COLLECTOR. It used to live on the flow
        // instance, shared by every collector: one
        // collector recovering/completing cleared the
        // shared contribution while another collector of
        // the same flow was still in its retry loop (error
        // screen dropped over a broken database), and a
        // second collector's error never counted at all.
        // The flow{} builder runs per collection, so each
        // collector owns its contribution. Count + flag
        // update under one lock so a concurrent
        // increment/decrement cannot leave the flag
        // disagreeing with the count.
        return kotlinx.coroutines.flow.flow {
            val failing =
                java.util.concurrent.atomic.AtomicBoolean(false)
            fun clearFailing() {
                if (failing.compareAndSet(true, false)) {
                    synchronized(databaseErrorLock) {
                        databaseErrorFlowCount.decrementAndGet()
                        databaseErrorFlow.value =
                            databaseErrorFlagForCount(
                                databaseErrorFlowCount.get()
                            )
                    }
                }
            }
            try {
                upstream.onEach {
                    // A real emission means the database
                    // answered.
                    clearFailing()
                }.retryWhen { e, attempt ->
                    // Round 3 Area A P3: cancellation is not
                    // a database error.
                    if (e is CancellationException) {
                        false
                    } else {
                        Log.e(
                            "MainViewModel",
                            "Local database read failed", e
                        )
                        synchronized(databaseErrorLock) {
                            if (failing.compareAndSet(
                                    false, true
                                )
                            ) {
                                databaseErrorFlowCount
                                    .incrementAndGet()
                            }
                            databaseErrorFlow.value =
                                databaseErrorFlagForCount(
                                    databaseErrorFlowCount.get()
                                )
                        }
                        if (emitFallbackOnError) emit(fallback)
                        delay(databaseRetryDelayMillis(attempt))
                        true
                    }
                }.collect { emit(it) }
            } finally {
                // Collector gone (cancelled / completed):
                // this collector's error contribution must
                // not stick.
                clearFailing()
            }
        }
    }

    private val updateStateFlow = MutableStateFlow(UpdateUiState())
    private val globalStatsFlow = MutableStateFlow(GlobalStatsCache.getCached(appContext))
    private val activeAnnouncementFlow = MutableStateFlow<AnnouncementItem?>(null)
    private val isDirectAnnouncementFlow = MutableStateFlow(false)
    // Fix R5-A-P2-1 (Round 5): announcements scheduled for the future,
    // fed by performAnnouncementRefresh from the same cloud fetch as the
    // active list. Powers the owner "Scheduled" screen, where a future
    // announcement can be edited or cancelled before it fires.
    val scheduledAnnouncementsFlow = MutableStateFlow<List<AnnouncementItem>>(emptyList())
    // Fix 122 (Round 7 U-P3-10): these two used to parse their JSON /
    // registry synchronously in the field initializers — on the main
    // thread at cold start, before the first frame. They start empty and
    // fill from IO in init below; the UI collects them, so the first
    // values arrive a moment later with nothing lost.
    private val announcementHistoryFlow =
        MutableStateFlow<List<AnnouncementHistoryEntry>>(emptyList())
    // Fix 129 (Round 8 P3-4): the history + groups flows start empty and
    // fill from IO in init — the screens gate their empty states on these
    // flags so a cold start never flashes "No groups joined yet" /
    // "No messages yet" before the first load lands.
    private val announcementHistoryLoadedFlow = MutableStateFlow(false)
    // Round 1 P2-4: announcements saved on this phone but not yet published
    // to the cloud. Shown persistently in Settings until the retry sends
    // them or they expire.
    val pendingAnnouncementCountFlow = MutableStateFlow(0)
    private val badgeRefreshTickFlow = MutableStateFlow(0)
    private val pendingMilestoneBadgeFlow = MutableStateFlow<MilestoneBadge?>(null)
    private val userGroupsFlow =
        MutableStateFlow<List<GroupItem>>(emptyList())
    private val userGroupsLoadedFlow = MutableStateFlow(false)
    private val userGroupSlotCountFlow = MutableStateFlow(0)
    private val pendingGroupCelebrationFlow = MutableStateFlow<GroupCelebrationNotice?>(null)
    private val openGroupIdFlow = MutableStateFlow<String?>(null)
    private val isGroupRefreshingFlow = MutableStateFlow(false)
    private val isJoiningGroupFlow = MutableStateFlow(false)
    private val createGroupInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    // Fix 313: the open member-history screen's state (null when closed).
    private val memberHistoryStateFlow = MutableStateFlow<MemberHistoryUiState?>(null)
    // P3 stale-async guard: bumped on every open/close so a slow
    // history fetch for a previous member/group can never overwrite
    // the screen the user has since moved to.
    private var memberHistoryLoadGeneration = 0
    val memberHistoryState: StateFlow<MemberHistoryUiState?> = memberHistoryStateFlow.asStateFlow()

    // Fix 314: period histories for the open group detail screen.
    private val groupPeriodHistoriesFlow = MutableStateFlow(GroupPeriodHistoriesUiState())
    val groupPeriodHistoriesState: StateFlow<GroupPeriodHistoriesUiState> = groupPeriodHistoriesFlow.asStateFlow()
    private var openGroupPeriodHistoriesJob: Job? = null
    // Round 7 Area B P3 (history generation): bumped on
    // every period-history load so a superseded load can
    // never write state, even before its cancellation lands.
    private var groupPeriodHistoriesGeneration = 0
    // Fix 142 (Round 9 L2-P1-2): the member whose Make/Remove owner tap
    // is in flight (null when idle).
    private val groupOwnerActionUserIdFlow = MutableStateFlow<String?>(null)
    private var isCurrentAnnouncementShownRecorded: Boolean = false
    // Fix 135 (Round 9 A2): a direct (tray-tap) announcement is recorded
    // SHOWN only once the live fetch confirms the doc — an offline tap
    // shows the optimistic local/fallback copy, and recording it would
    // leave a SHOWN row for a deleted/paused/expired announcement.
    private var isDirectAnnouncementLiveConfirmed: Boolean = false
    // Round 3 Area C (P2): direct-tap job + token. The tap fetch
    // was an untracked launch: a second tap, a dismiss, or an
    // action tap could not stop the first fetch landing later
    // and resurrecting its popup. Every tap bumps the token and
    // cancels the previous job; dismiss/action do the same.
    private var directAnnouncementJob: Job? = null
    private val directAnnouncementToken = AtomicLong(0L)
    // Round 3 Area C (P2): a Join/action tap on an unconfirmed
    // direct popup is queued here and executed only when the
    // live fetch confirms the announcement — never from the
    // optimistic local copy alone.
    // Round 4 Area C (P3): the queue holds the SEEN action
    // snapshot, not just the id (see SeenAnnouncementAction).
    private var pendingDirectAction: SeenAnnouncementAction? = null
    // Fix 163 (Round 10 L3-P3-3): the 100-tap batch counter is persisted,
    // not in-memory — a process kill used to reset the countdown (delay
    // only, not loss; pending rows still sync via the 5-min loop /
    // SyncWorker). It lives in the same SharedPreferences the
    // widget/floating bridge uses, so app taps and widget/floating taps
    // share ONE countdown that survives a kill. Every read/write
    // goes through the bridge's locked helpers.
    private fun getPersistedUnsyncedTapCount(): Int =
        WidgetAndFloatingBridge.getUnsyncedTapCount(appContext).toInt().coerceAtLeast(0)

    // Round 13 Area A P3-2: main taps go through the
    // bridge's atomic record (Round 12 P3-9) — the VM's
    // own unlocked prefs read-modify-write lost
    // increments racing widget/floating taps and could
    // resurrect the count after a threshold reset.
    // Round 18 Area A P3-2: the record is uid/epoch-bound
    // like the widget twin (recordUnsyncedTapForUser,
    // Round 17 P3-2). The unbound record credited the
    // NEXT account when a switch landed between the
    // increment and the record — its batch threshold
    // fired early and a threshold reset could clear taps
    // that were never its own. Callers capture the epoch
    // BEFORE the increment and record only after it
    // succeeds. True = batch threshold reached (counter
    // already reset) for THIS account.
    private fun recordPersistedUnsyncedTap(
        userId: String,
        expectedEpoch: Long
    ): Boolean =
        WidgetAndFloatingBridge.recordUnsyncedTapForUser(
            appContext, userId, expectedEpoch
        )

    /** Threshold sync only while [userId] is still the
     *  active account (widget twin's re-check). */
    private fun triggerBatchSyncIfStillActive(userId: String) {
        if (NetworkMonitor.isCurrentlyOnline(appContext) &&
            !WidgetAndFloatingBridge.isSignedOut(appContext) &&
            WidgetAndFloatingBridge
                .getStoredActiveUserId(appContext) == userId
        ) {
            triggerSync(silent = true)
        }
    }

    private var initialLoadJob: Job? = null
    private var globalStatsRefreshJob: Job? = null
    private var globalStatsRetryJob: Job? = null
    private var globalStatsListenerRemover: (() -> Unit)? = null
    // Round 13 Area A P3-5: identity of the current global
    // stats listener. An error callback captures its attach
    // generation; a stale listener's late error must not
    // remove the NEWER listener that replaced it.
    private var globalStatsListenerGeneration = 0L
    // Round 10 Area A P3-6: true only once a SERVER snapshot/fetch
    // has landed this session. A cache-source snapshot used to
    // stop bootstrap recovery (removing the listener) before the
    // server snapshot ever arrived, pinning the stale cached
    // total. Recovery now ends only on server confirmation.
    @Volatile
    private var globalStatsServerConfirmed = false
    // Round 16 Area A P3-2: server outcomes (refresh /
    // bootstrap recovery / listener) serialize
    // monotonically by fetch-start sequence under one
    // lock. A stale ConfirmedMissing completing after a
    // newer Loaded used to null the total, mark the
    // server confirmed and stop recovery.
    private val globalStatsOutcomeLock = Any()
    private var globalStatsNextSeq = 0L
    private var globalStatsAppliedServerSeq = 0L

    private fun claimGlobalStatsFetchSeq(): Long =
        synchronized(globalStatsOutcomeLock) {
            ++globalStatsNextSeq
        }
    private var openGroupListenerRemover: (() -> Unit)? = null
    private var openGroupListenerGroupId: String? = null
    // Live counter (owner order 28 Dec 2026): hub/home par bhi har
    // group ka live listener, sirf detail par nahi. Max 5 groups,
    // screen band = listener band (quota hifazat).
    private val liveGroupListenerRemovers = mutableMapOf<String, () -> Unit>()
    // Per-group debounce jobs (28 Dec live counter): ek hi job tha,
    // doosray group ka tap pehle group ka flush cancel kar deta tha.
    private val groupFlushJobs = mutableMapOf<String, Job>()
    // Fix 322 Step 6: groups with a flush already in flight — open /
    // close / manual-refresh / debounced flushes for the same group used
    // to run the same whole-doc rewrite up to 3 times. Thread-safe set
    // (flushes are Main-confined today, but a background caller must
    // never corrupt it).
    private val inFlightGroupFlushes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var openGroupRefreshJob: Job? = null
    private val dirtyGroupSyncIds = mutableSetOf<String>()
    private var announcementRetryJob: Job? = null
    // Round 16 Area C (P3-8): the refresh token the running
    // bootstrap retry belongs to (see bootstrapRetryAction).
    private var announcementRetryToken: Long = -1L
    private var announcementRefreshJob: Job? = null
    private var latestCloudAnnouncementsForHistory: List<AnnouncementItem>? = null
    private var lastHistoryCloudFetchMillis: Long = 0L
    // S-P2-5 (SM-C3): recency throttles for the two entry refreshes — Home
    // entry fires them from several triggers at once (ON_RESUME, Home
    // LaunchedEffect, isOnline flip, canPresentPopups), and the in-flight
    // guard alone only collapses overlapping calls, not the sequential
    // duplicates a beat later.
    private var lastGlobalStatsRefreshMillis: Long = 0L
    private var lastAnnouncementRefreshMillis: Long = 0L
    private val announcementRefreshToken = AtomicLong(0L)
    // Round 10 Area C (P2-2): bumped when an owner delete/edit
    // lands. A Scheduled-list refresh whose fetch started before
    // the mutation holds a pre-mutation snapshot; landing it
    // after the mutation re-listed (and re-armed) the deleted /
    // pre-edit announcement. refreshScheduledAnnouncements
    // re-fetches instead of applying a stale-generation snapshot.
    private val scheduledMutationGeneration = AtomicLong(0L)
    private var activeDownloadJob: Job? = null
    private var activeDownloadId: Long? = null
    // Round 32 Area A F1: generation of the current
    // download observation, captured synchronously at
    // start so a cancel before the first Downloading
    // emission (activeDownloadId still null) can mark
    // exactly that download cancelled.
    private var activeDownloadGeneration: Long = 0L
    // Round 33 Area A F2: synchronous claim for the
    // ONE download observation. resumeInProgress-
    // DownloadIfAny checked state, then launched async
    // to probe DownloadManager — two calls (cached +
    // fresh branch of one check, or two checks) both
    // passed and both started collectors: installer
    // launched twice, and cancelling orphaned the
    // overwritten job's Failed handling. The claim is
    // taken synchronously before any launch and
    // released when the observation job completes (or
    // the resume probe finds nothing to resume).
    private val downloadObservationClaim =
        DownloadObservationClaim()
    // Round 34 Area A F4: token of the claim the
    // current observation job owns, so cancel
    // releases exactly that claim — never a resume
    // probe's (the probe releases its own token).
    private var activeDownloadClaimToken: Long? = null
    private var downloadedApkFile: File? = null
    // U-P3-2: consecutive failed download attempts for the CURRENT forced
    // update. At 2, the forced dialog gets an escape hatch (see the Failed
    // branch) — a forced update with a broken apkUrl must never brick the
    // app. In-memory only: a cold start re-arms the forced dialog.
    private var forcedDownloadFailures = 0
    private var forcedFailureVersionCode: Int? = null

    internal var groupFlushDebounceMillis: Long = GROUP_FLUSH_DEBOUNCE_MILLIS
    internal var groupListenerAttachHook: ((String, (GroupItem) -> Unit) -> (() -> Unit)?)? = null
    internal var groupSingleRefreshHook: (suspend (String) -> GroupItem?)? = null
    internal var groupBatchFlushHook: (suspend (String?, String) -> Unit)? = null
    internal val groupBatchFlushCountForTest = java.util.concurrent.atomic.AtomicInteger(0)

    fun isGroupDetailOpen(): Boolean = openGroupIdFlow.value != null
    fun getOpenGroupListenerCountForTest(): Int = if (openGroupListenerRemover != null) 1 else 0
    fun getLiveGroupListenerCountForTest(): Int = liveGroupListenerRemovers.size

    private val dateChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshCurrentDate()
            ensureRemindersScheduled()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val todayStateFlow: Flow<Pair<LocalDate, Long>> = currentDateFlow.flatMapLatest { date ->
        repository.observeDayCount(currentUserId, date.toString())
            .catchDatabaseError(0L)
            .map { count -> date to count }
    }

    // Round 14 Area A P3-2: widget counts use no-emit-on-
    // error variants — a database failure must not push
    // (and cache) 0/0 over the real widget counts, and
    // the collector must survive to push the recovered
    // counts. See catchDatabaseError.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val widgetTodayStateFlow: Flow<Pair<LocalDate, Long>> =
        currentDateFlow.flatMapLatest { date ->
            repository.observeDayCount(currentUserId, date.toString())
                .catchDatabaseError(0L, emitFallbackOnError = false)
                .map { count -> date to count }
        }

    private val widgetTotalFlow: Flow<Long> =
        repository.observeTotalCount(currentUserId)
            .catchDatabaseError(0L, emitFallbackOnError = false)

    private val pendingSummaryFlow = combine(
        repository.observeHasPendingSync(currentUserId).catchDatabaseError(false),
        repository.observePendingDaysCount(currentUserId).catchDatabaseError(0),
        repository.observePendingDuroodTotal(currentUserId).catchDatabaseError(0L)
    ) { hasPending, pendingDaysCount, pendingDuroodTotal ->
        Triple(hasPending, pendingDaysCount, pendingDuroodTotal)
    }

    private val optimisticTapDeltaFlow = MutableStateFlow(0L)
    // C-P3-1: the +1 delta used to be added to whatever Room last emitted.
    // When the Room write landed BEFORE the finally-block decremented the
    // delta, the UI showed persisted(+1) + delta(+1) = +2 for a frame. The
    // base flows snapshot the persisted total/today when the first
    // still-pending tap starts, so the shown value is
    // max(persisted, base + delta): once Room has the tap, persisted ==
    // base + delta and the delta adds nothing.
    private val optimisticBaseTotalFlow = MutableStateFlow<Long?>(null)
    private val optimisticBaseTodayFlow = MutableStateFlow<Long?>(null)
    // Cluster A round 4: the floor a counted tap's
    // optimistic value may not drop below until Room's
    // persisted total/today catches up to it. The tap
    // job used to roll the delta back in its finally
    // as soon as the DAO increment returned — before
    // Room's invalidation emission carrying the new
    // total reached this combine — so the shown value
    // flickered base+1 -> base -> base+1 (CI
    // 51114272707: the run4 test's wait exited on the
    // optimistic 2,501, waitForIdle pumped the
    // rollback, and the assert read the transient
    // 2,500; pass/fail durations 12.609s/12.865s prove
    // the re-tap loop never burned its 10s). The floor
    // is set to base+delta on every tap, held while
    // the persisted value is still below it, dropped
    // by one for a tap that definitely did not count
    // (fence refusal / cap zero-move / DAO throw),
    // and cleared by the combine once the persisted
    // value reaches it — or falls below the tap base
    // (a real reduction: history edit / restore /
    // sync pull / database-error fallback), which
    // invalidates the floor instead of pinning a
    // stale optimistic value over the real total.
    private val optimisticFloorTotalFlow = MutableStateFlow<Long?>(null)
    private val optimisticFloorTodayFlow =
        MutableStateFlow<Pair<LocalDate, Long>?>(null)
    // Latest persisted values the combine has seen; read on the Main thread
    // when a tap snapshots its base (combine + tap both run on Main).
    private var latestPersistedTotal = 0L
    private var latestPersistedToday = 0L
    // Round 29 Area A F8: WHICH day latestPersistedToday
    // belongs to. After midnight it still holds
    // yesterday's count until the collector emits the
    // new day — judging today's cap (or snapshotting
    // today's optimistic base) from it refused the
    // first tap of a fresh day when yesterday sat at
    // the 100M cap.
    private var latestPersistedTodayDate: LocalDate? = null
    // S-P2-3 (SM-C1): Eagerly, not WhileSubscribed(5000L). With WhileSubscribed
    // the first History/Stats open rendered the initial emptyList() — Stats
    // showed 0 streak/best/average and History showed "No counts saved yet"
    // until Room emitted, and the flash repeated on every revisit after 5s
    // away. Eagerly starts the Room observation when the ViewModel is created
    // (at Home), so the real list is already cached by the time the user
    // opens either tab; the empty state now only shows when there really are
    // no counts yet.
    val historyAllDaysFlow: StateFlow<List<DailyCountEntity>> = repository.observeAllDays(currentUserId)
        .catchDatabaseError(emptyList())
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )
    private val countMetricsFlow = combine(
        repository.observeProfile(currentUserId).catchDatabaseError(null),
        repository.observeRecentDays(currentUserId, 366).catchDatabaseError(emptyList()),
        repository.observeTotalCount(currentUserId).catchDatabaseError(0L),
        todayStateFlow,
        pendingSummaryFlow,
        optimisticTapDeltaFlow,
        optimisticBaseTotalFlow,
        optimisticBaseTodayFlow,
        optimisticFloorTotalFlow,
        optimisticFloorTodayFlow
    ) { args ->
        val profile = args[0] as UserProfileEntity?
        val days = args[1] as List<DailyCountEntity>
        val total = args[2] as Long
        val todayPair = args[3] as Pair<LocalDate, Long>
        val pendingTriple = args[4] as Triple<Boolean, Int, Long>
        val optimisticDelta = args[5] as Long
        val optimisticBaseTotal = args[6] as Long?
        val optimisticBaseToday = args[7] as Long?
        val optimisticFloorTotal = args[8] as Long?
        @Suppress("UNCHECKED_CAST")
        val optimisticFloorToday =
            args[9] as Pair<LocalDate, Long>?
        latestPersistedTotal = total
        latestPersistedToday = todayPair.second
        latestPersistedTodayDate = todayPair.first
        // C-P3-1: never add the delta on top of a persisted value that
        // already contains the tap (see the base flows above).
        // Round 41 Area A F4: display clamp at the
        // metrics choke — DAO total/today can be
        // corrupt-negative (or today over the 100M
        // writer cap) and rendered raw on Home/
        // Counter/Stats. Raw rows / latestPersisted
        // above stay untouched for sync logic.
        // Cluster A round 4: hold the optimistic floor
        // until the persisted value reaches it (see
        // optimisticFloorTotalFlow). A persisted value
        // below the tap base is a real reduction and
        // invalidates the floor; settling clears the
        // flow so the next emission is the plain
        // persisted value (idempotent across the
        // combine's collectors, converges in one step).
        val validFloorTotal = optimisticFloorTotal?.takeIf {
            optimisticBaseTotal == null || total >= optimisticBaseTotal
        }
        if (optimisticFloorTotal != null &&
            (total >= optimisticFloorTotal || validFloorTotal == null)
        ) {
            optimisticFloorTotalFlow.value = null
        }
        val validFloorToday = optimisticFloorToday?.takeIf {
            it.first == todayPair.first &&
                (optimisticBaseToday == null ||
                    todayPair.second >= optimisticBaseToday)
        }
        if (optimisticFloorToday != null &&
            (validFloorToday == null ||
                todayPair.second >= optimisticFloorToday.second)
        ) {
            optimisticFloorTodayFlow.value = null
        }
        val shownTotal = boundedDisplayTotal(
            maxOf(
                total,
                validFloorTotal ?: total,
                if (optimisticDelta > 0 && optimisticBaseTotal != null) {
                    saturatingAddLong(optimisticBaseTotal, optimisticDelta)
                } else {
                    total
                }
            )
        )
        val shownToday = boundedDisplayCount(
            // Round 28 Area A F10: the optimistic flash
            // must not show past the 100M cap (a tap at
            // 99,999,999 + a queued second tap showed
            // 100,000,001 for a frame). Total is not
            // clamped — it sums many days.
            maxOf(
                todayPair.second,
                validFloorToday?.second ?: todayPair.second,
                if (optimisticDelta > 0 && optimisticBaseToday != null) {
                    saturatingAddLong(optimisticBaseToday, optimisticDelta)
                } else {
                    todayPair.second
                }
            ).coerceAtMost(DuroodRepository.MAX_COUNT)
        )
        CountMetrics(
            profile = profile,
            days = days,
            total = shownTotal,
            today = shownToday,
            pending = pendingTriple.first,
            // F4: pending badge/summary never negative.
            pendingDaysCount = pendingTriple.second
                .coerceAtLeast(0),
            pendingDuroodTotal = boundedDisplayTotal(
                pendingTriple.third
            ),
            currentDate = todayPair.first
        )
    }

    // Fix 142 (Round 9 L2-P1-2): six flows — the typed combine overloads
    // only go up to five (see Fix 129b), so this uses the vararg/array
    // form like extraUiFlow.
    private val groupUiStateFlow = combine(
        userGroupsFlow,
        userGroupsLoadedFlow,
        userGroupSlotCountFlow,
        pendingGroupCelebrationFlow,
        isGroupRefreshingFlow,
        isJoiningGroupFlow,
        groupOwnerActionUserIdFlow
    ) { args ->
        @Suppress("UNCHECKED_CAST")
        GroupUiTuple(
            userGroups = args[0] as List<GroupItem>,
            userGroupsLoaded = args[1] as Boolean,
            userGroupSlotCount = args[2] as Int,
            pendingGroupCelebration = args[3] as GroupCelebrationNotice?,
            isGroupRefreshing = args[4] as Boolean,
            isJoiningGroup = args[5] as Boolean,
            groupOwnerActionUserId = args[6] as String?
        )
    }

    private val badgeAndGroupUiFlow = combine(
        repository.observeTotalCount(currentUserId).catchDatabaseError(0L),
        badgeRefreshTickFlow,
        pendingMilestoneBadgeFlow,
        groupUiStateFlow
    ) { total, _, pendingBadge, groupState ->
        BadgeAndGroupUiState(
            badgeProgress = MilestoneBadgeManager.syncAndGetProgress(
                context = appContext,
                userId = currentUserId,
                // Round 56 Area A F6: clamp the raw DAO
                // total like every other display choke
                // (corrupt Long.MAX/negative rode raw
                // into badge progress).
                mainDuroodTotalCount = boundedDisplayTotal(total)
            ),
            pendingMilestoneBadge = pendingBadge,
            userGroups = groupState.userGroups,
            userGroupsLoaded = groupState.userGroupsLoaded,
            userGroupSlotCount = groupState.userGroupSlotCount,
            pendingGroupCelebration = groupState.pendingGroupCelebration,
            isGroupRefreshing = groupState.isGroupRefreshing,
            isJoiningGroup = groupState.isJoiningGroup,
            groupOwnerActionUserId = groupState.groupOwnerActionUserId
        )
    }

    // Fix 129b: this combine has SIX flows — the typed combine overloads
    // in this coroutines version only go up to five, so the six-param
    // lambda did not resolve. Use the vararg/array form instead.
    private val extraUiFlow = combine(
        updateStateFlow,
        globalStatsFlow,
        activeAnnouncementFlow,
        isDirectAnnouncementFlow,
        announcementHistoryFlow,
        announcementHistoryLoadedFlow
    ) { args ->
        @Suppress("UNCHECKED_CAST")
        ExtraUiState(
            updateState = args[0] as UpdateUiState,
            globalStats = args[1] as GlobalCounterStats?,
            activeAnnouncement = args[2] as AnnouncementItem?,
            isDirectAnnouncement = args[3] as Boolean,
            announcementHistory = args[4] as List<AnnouncementHistoryEntry>,
            announcementHistoryLoaded = args[5] as Boolean
        )
    }

    private val baseDataFlow = combine(
        countMetricsFlow,
        repository.observeCustomCounters(currentUserId).catchDatabaseError(emptyList()),
        extraUiFlow,
        badgeAndGroupUiFlow,
        initialLoadOfflineErrorFlow
    ) { metrics, customCounters, extra, badgeAndGroup, offlineLoadError ->
        BaseData(
            profile = metrics.profile,
            days = metrics.days,
            customCounters = customCounters,
            total = metrics.total,
            today = metrics.today,
            pending = metrics.pending,
            pendingDaysCount = metrics.pendingDaysCount,
            pendingDuroodTotal = metrics.pendingDuroodTotal,
            currentDate = metrics.currentDate,
            updateState = extra.updateState,
            initialLoadOfflineError = offlineLoadError,
            globalStats = extra.globalStats,
            activeAnnouncement = extra.activeAnnouncement,
            isDirectAnnouncement = extra.isDirectAnnouncement,
            announcementHistory = extra.announcementHistory,
            announcementHistoryLoaded = extra.announcementHistoryLoaded,
            badgeProgress = badgeAndGroup.badgeProgress,
            pendingMilestoneBadge = badgeAndGroup.pendingMilestoneBadge,
            userGroups = badgeAndGroup.userGroups,
            userGroupsLoaded = badgeAndGroup.userGroupsLoaded,
            userGroupSlotCount = badgeAndGroup.userGroupSlotCount,
            pendingGroupCelebration = badgeAndGroup.pendingGroupCelebration,
            isGroupRefreshing = badgeAndGroup.isGroupRefreshing,
            isJoiningGroup = badgeAndGroup.isJoiningGroup,
            groupOwnerActionUserId = badgeAndGroup.groupOwnerActionUserId
        )
    }

    private val statusAndThemeFlow = combine(
        combine(
            isSyncingFlow, deleteInFlightFlow,
            restoreInFlightFlow, exportInFlightFlow,
            signOutInFlightState
        ) { syncing, deleting, restoring, exporting, signingOut ->
            listOf(syncing, deleting, restoring, exporting, signingOut)
        },
        statusMessageFlow.state,
        lastSyncErrorFlow,
        initializedFlow,
        ThemePreferenceStore.themeModeFlow(appContext)
    ) { flags, status, lastSyncError, initialized, themeMode ->
        StatusAndThemeUi(
            isSyncing = flags[0],
            isDeletingAccount = flags[1],
            isRestoringBackup = flags[2],
            isExportingBackup = flags[3],
            isSigningOut = flags[4],
            statusMessage = status.text,
            statusMessageGeneration = status.generation,
            lastSyncErrorMessage = lastSyncError,
            initialized = initialized,
            themeMode = themeMode
        )
    }

    val uiState: StateFlow<MainUiState> = combine(
        baseDataFlow,
        NetworkMonitor.observeOnline(appContext),
        statusAndThemeFlow,
        databaseErrorFlow
    ) { base, isOnline, statusAndTheme, databaseError ->
        val hasExisting = (base.profile?.setupCompleted == true) ||
            base.total > 0L ||
            base.days.isNotEmpty() ||
            base.customCounters.isNotEmpty()
        MainUiState(
            isLoading = !statusAndTheme.initialized,
            initialLoadOfflineError = (base.initialLoadOfflineError || databaseError) && !hasExisting,
            profile = base.profile,
            allDays = base.days,
            customCounters = base.customCounters,
            totalCount = base.total,
            todayCount = base.today,
            hasPendingSync = base.pending,
            pendingSyncDaysCount = base.pendingDaysCount,
            pendingSyncDuroodCount = base.pendingDuroodTotal,
            isOnline = isOnline,
            isSyncing = statusAndTheme.isSyncing,
            isDeletingAccount = statusAndTheme.isDeletingAccount,
            isRestoringBackup = statusAndTheme.isRestoringBackup,
            isExportingBackup = statusAndTheme.isExportingBackup,
            isSigningOut = statusAndTheme.isSigningOut,
            statusMessage = statusAndTheme.statusMessage,
            statusMessageGeneration = statusAndTheme.statusMessageGeneration,
            lastSyncErrorMessage = statusAndTheme.lastSyncErrorMessage,
            accountCreatedAtMillis = accountCreatedAtMillis,
            currentDate = base.currentDate,
            availableUpdate = base.updateState.availableUpdate,
            showUpdateDialog = base.updateState.showDialog,
            isUpdateCheckSettled = base.updateState.isCheckSettled,
            isPreparingUpdate = base.updateState.isPreparingUpdate,
            isDownloadingUpdate = base.updateState.isDownloading,
            updateDownloadProgress = base.updateState.downloadProgress,
            updateDownloadStatusText = base.updateState.downloadStatusText,
            needsInstallUnknownAppsPermission = base.updateState.needsInstallPermission,
            pendingApkInstallReady = base.updateState.pendingInstallReady,
            updateErrorMessage = base.updateState.errorMessage,
            forcedUpdateEscapeAvailable = base.updateState.forcedEscapeAvailable,
            globalStats = base.globalStats,
            activeAnnouncement = base.activeAnnouncement,
            isDirectAnnouncement = base.isDirectAnnouncement,
            announcementHistory = base.announcementHistory,
            announcementHistoryLoaded = base.announcementHistoryLoaded,
            badgeProgress = base.badgeProgress,
            pendingMilestoneBadge = base.pendingMilestoneBadge,
            userGroups = base.userGroups,
            userGroupsLoaded = base.userGroupsLoaded,
            userGroupSlotCount = base.userGroupSlotCount,
            pendingGroupCelebration = base.pendingGroupCelebration,
            isGroupRefreshing = base.isGroupRefreshing,
            isJoiningGroup = base.isJoiningGroup,
            groupOwnerActionUserId = base.groupOwnerActionUserId,
            themeMode = statusAndTheme.themeMode
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000L),
        initialValue = MainUiState(
            isLoading = true,
            themeMode = ThemePreferenceStore.getCurrentThemeMode(appContext)
        )
    )

    /**
     * Fix 122 (Round 7 U-P3-10): fill the two stores that used
     * to be parsed on the main thread at construction.
     * Round 9 Area A P2: extracted so a failed delete can
     * re-run it — the delete cancels this tracked job, and a
     * cancellation before the loaded flags were set left
     * Messages History / the groups hub blank forever. Each
     * store settles its own loaded flag, and an abort settles
     * both (the delete-failure restart then refills them).
     */
    private fun loadInitialStores() {
        initialStoresJob = launchTracked(
            Dispatchers.IO,
            onAborted = {
                announcementHistoryLoadedFlow.value = true
                userGroupsLoadedFlow.value = true
            }
        ) {
            try {
                announcementHistoryFlow.value =
                    AnnouncementHistoryStore.getHistoryNewestFirst(
                        appContext, currentUserId
                    )
            } finally {
                announcementHistoryLoadedFlow.value = true
            }
            try {
                userGroupsFlow.value =
                    GroupRepository.getGroupsForUser(appContext, currentUserId)
                userGroupSlotCountFlow.value =
                    GroupRepository.groupSlotCountForUser(appContext, currentUserId)
            } finally {
                userGroupsLoadedFlow.value = true
            }
            // Fix 134 (30 Nov 2026): restore groups from the cloud on
            // login/app start, like the main Durood counts — clear data must
            // not strand the user with an empty hub. Silent no-op when
            // offline or denied; the hub-open refresh remains the fallback.
            // Fix 190 (Lane C audit, 1 Dec 2026): this launch feeds the
            // app-start path — a surprise throw here used to kill the
            // launch before the reload line below ran. The refresh owns
            // its own errors, so this is belt-and-braces only.
            runCatching { GroupRepository.refreshGroupsFromServer(appContext, currentUserId) }
                .onFailure { Log.w("MainViewModel", "Groups restore on start failed", it) }
            userGroupsFlow.value = GroupRepository.getGroupsForUser(appContext, currentUserId)
            userGroupSlotCountFlow.value =
                GroupRepository.groupSlotCountForUser(appContext, currentUserId)
        }
    }

    init {
        // Fix 118 (Round 6 S6-P3-4): restore the last sync error from
        // storage — the old comment said it was recorded "persistently"
        // but the flow died with the process, so Settings showed no error
        // after a restart. Cleared on the next successful sync.
        // Round 17 Area A P3-3: the persisted error is keyed
        // by account — the unkeyed value showed account A's
        // error to account B, and B's success cleared A's.
        // A legacy unkeyed value has no known owner: drop it
        // instead of attributing it to whoever signs in.
        appContext
            .getSharedPreferences(SYNC_ERROR_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_LAST_SYNC_ERROR).apply()
        // Round 37 Area A F1: the persisted sync
        // error is capped on read (peekSyncWarning
        // caps its own value) — a legacy/corrupt
        // prefs string was rendered whole in the
        // Cloud Sync card, banner and snackbar.
        lastSyncErrorFlow.value = repository.peekSyncWarning(currentUserId)
            ?: capErrorDetailTextOrNull(
                appContext
                    .getSharedPreferences(
                        SYNC_ERROR_PREFS_NAME,
                        Context.MODE_PRIVATE
                    )
                    .safeGetString(
                        lastSyncErrorKey(currentUserId), null
                    )
            )
        loadInitialStores()
        val dateFilter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(
            appContext,
            dateChangeReceiver,
            dateFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // Roll over automatically at midnight even while the app remains open
        viewModelScope.launch {
            while (true) {
                val zone = ZoneId.systemDefault()
                val now = ZonedDateTime.now(zone)
                val today = now.toLocalDate()
                if (currentDateFlow.value != today) {
                    currentDateFlow.value = today
                }
                val nextMidnight = today.plusDays(1).atStartOfDay(zone)
                val millisUntilMidnight = Duration.between(now, nextMidnight).toMillis()
                val waitMillis = if (millisUntilMidnight <= 0L) {
                    500L
                } else {
                    minOf(millisUntilMidnight + 50L, 60_000L)
                }
                delay(waitMillis)
            }
        }

        ThemePreferenceStore.reloadFromDevicePrefs(appContext)
        AuthFlowStore.consumeFreshLoginFlag(currentUserId)
        WidgetAndFloatingBridge.setActiveUserId(appContext, currentUserId)
        AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(appContext)
        viewModelScope.launch {
            AnnouncementScheduledDispatcher.dueAnnouncementEvents.collect {
                refreshAnnouncements()
            }
        }
        viewModelScope.launch {
            AnnouncementHistoryStore.historyUpdates.collect { updatedUserId ->
                if (updatedUserId == currentUserId) {
                    refreshAnnouncementHistory()
                }
            }
        }
        // Fix R3-A-P3-2 (Round 3): a delete push (or a purge) for the
        // announcement currently on screen dismisses it at once instead
        // of leaving the popup up until the next Home refresh.
        viewModelScope.launch {
            AnnouncementHistoryStore.deletedAnnouncementIds.collect { deletedId ->
                if (activeAnnouncementFlow.value?.id == deletedId) {
                    isCurrentAnnouncementShownRecorded = false
                    isDirectAnnouncementFlow.value = false
                    activeAnnouncementFlow.value = null
                }
            }
        }
        // Fix 118 (Round 6 S6-P3-2): a pause retract dismisses the popup
        // on screen at once, the same way a delete push does.
        viewModelScope.launch {
            AnnouncementHistoryStore.pausedAnnouncementIds.collect { pausedId ->
                if (activeAnnouncementFlow.value?.id == pausedId) {
                    isCurrentAnnouncementShownRecorded = false
                    isDirectAnnouncementFlow.value = false
                    activeAnnouncementFlow.value = null
                }
            }
        }
        viewModelScope.launch {
            MilestoneBadgeManager.badgeUpdates.collect { updatedUserId ->
                if (updatedUserId == currentUserId) {
                    badgeRefreshTickFlow.value = badgeRefreshTickFlow.value + 1
                }
            }
        }
        viewModelScope.launch {
            GroupRepository.groupUpdates.collect {
                reloadUserGroupsAndCelebrations()
            }
        }
        // Observe Main Durood counts strictly for 50k milestone badges (never flows into groups)
        viewModelScope.launch {
            countMetricsFlow.collect { metrics ->
                val unseenBadge = MilestoneBadgeManager.getPendingCelebrationBadge(
                    context = appContext,
                    userId = currentUserId,
                    mainDuroodTotalCount = metrics.total
                )
                // Cluster A fix: assign even when null. The
                // old set-only-on-non-null left a pending
                // celebration stuck after a History edit
                // dropped the total below the badge (earned
                // 0, pending tier still showing). The pending
                // badge is a pure function of total +
                // celebrated tier, so every metrics emission
                // recomputes it whole.
                pendingMilestoneBadgeFlow.value = unseenBadge
                 
            }
        }
        // Round 31 Area A F4: retract a posted reminder
        // the moment today reaches the target. This
        // flow is the central count-change hook — tap
        // (optimistic + persisted), sync pull, history
        // edit, plan change and backup restore all
        // land here — so no path can leave "target not
        // complete yet" in the tray after completion.
        // Transition-only (plus first emission, for a
        // stale item from before this process), so a
        // completed day does not cancel on every emit.
        viewModelScope.launch {
            var wasComplete: Boolean? = null
            countMetricsFlow.collect { metrics ->
                val profile = metrics.profile
                if (profile == null || !profile.setupCompleted) {
                    return@collect
                }
                val complete = !ReminderScheduler
                    .isTargetIncomplete(
                        metrics.today,
                        profile.dailyTarget.toLong()
                    )
                if (complete && wasComplete != true) {
                    ReminderScheduler
                        .cancelPostedReminders(appContext)
                }
                wasComplete = complete
            }
        }
        ensureRemindersScheduled()
        refreshGlobalStats()
        loadInitialUserSession()
        reloadUserGroupsAndCelebrations()
        viewModelScope.launch {
            // Fix 316 (BUG-8): this init launch must never crash the app —
            // restoreDownloadedUpdateIfAvailable reads DataStore/DownloadManager.
            runCatching { restoreDownloadedUpdateIfAvailable() }
        }

        // Background ticker while app remains open: re-checks every minute
        // and refreshes global stats once the cached fetch is 30+ min old
        // (Fix 245: the live listener carries fresh values in between; the
        // ticker is the safety net when the listener drops).
        viewModelScope.launch {
            while (true) {
                delay(60_000L)
                val cached = GlobalStatsCache.getCached(appContext)
                val online = NetworkMonitor.isCurrentlyOnline(appContext) ||
                    NetworkMonitor.hasNetworkConnection(appContext)
                if (GlobalStatsCache.shouldFetchFromServer(cached, System.currentTimeMillis(), online)) {
                    refreshGlobalStats()
                }
            }
        }

        // Keep the home-screen widget live with Today and Total counts from the shared Room database
        // Fix 304: the total flow is hardened like the others — a
        // database failure must not crash this background launch.
        viewModelScope.launch {
            combine(
                widgetTodayStateFlow,
                widgetTotalFlow
            ) { todayPair, total ->
                todayPair.second to total
            }.collect { (today, total) ->
                OneCroreWidgetProvider.updateAllWidgetsWithCounts(
                    context = appContext,
                    todayCount = today,
                    totalCount = total,
                    // Round 2 Area A P2-6: keyed to this VM's user —
                    // a stale collector after an account switch must
                    // not push the previous user's counts.
                    userId = currentUserId
                )
            }
        }

        viewModelScope.launch {
            val expired = runCatchingCancellable { repository.retryPendingAnnouncementCloudWrites(appContext) }.getOrDefault(emptyList())
            if (expired.isNotEmpty()) {
                statusMessageFlow.value = "Could not send — announcement expired"
            }
            refreshPendingAnnouncementCount()
        }

        // Auto-sync whenever internet connectivity returns
        viewModelScope.launch {
            var wasOnline = NetworkMonitor.isCurrentlyOnline(appContext)
            NetworkMonitor.observeOnline(appContext).collect { online ->
                if (online && !wasOnline) {
                    val expired = runCatchingCancellable { repository.retryPendingAnnouncementCloudWrites(appContext) }.getOrDefault(emptyList())
                    if (expired.isNotEmpty()) {
                        statusMessageFlow.value = "Could not send — announcement expired"
                    }
                    refreshPendingAnnouncementCount()
                    if (initialLoadOfflineErrorFlow.value) {
                        retryInitialLoad()
                    } else {
                        triggerSync(silent = true)
                        refreshGlobalStats()
                    }
                    // Fix 149 (Round 10 L1-P2-1): a reconnect must upload
                    // dirty group counts too — triggerSync above can no-op
                    // when a sync is already in flight, and
                    // retryInitialLoad's fresh-install branch never calls
                    // it, so a reconnect alone never flushed dirty groups.
                    // Fire-and-forget (same pattern as the close-screen
                    // flush): the durable flush is a no-op when nothing is
                    // dirty, and flags clear only on success.
                    launchTracked {
                        // P2-7: a reconnect retries ALL pending group
                        // ops (leave/remove/rename/target/owner/join/
                        // create/delete), not only dirty stats — they
                        // live in refreshGroupsFromServer, which also
                        // flushes dirty groups first. Only when
                        // something is actually pending (quota).
                        if (GroupRepository.hasPendingGroupOps(appContext, currentUserId)) {
                            runCatching {
                                GroupRepository.refreshGroupsFromServer(appContext, currentUserId)
                            }
                            reloadUserGroupsAndCelebrations()
                        } else {
                            GroupRepository.flushDirtyGroupsToCloud(appContext, currentUserId)
                        }
                    }
                    val activeGroupId = openGroupIdFlow.value
                    if (activeGroupId != null) {
                        refreshOpenGroupDetailNow(activeGroupId)
                    }
                }
                wasOnline = online
            }
        }

        // Periodic 5-minute batch auto-sync ONLY when local user counts are pending (NO group polling)
        viewModelScope.launch {
            while (true) {
                delay(AUTO_SYNC_INTERVAL_MILLIS)
                // R3-P2-32: uiState is stateIn(WhileSubscribed(5000)) — once
                // the UI stops collecting (app backgrounded) its value
                // freezes, so the loop tested a stale flag and background
                // auto-sync silently stopped. Read the repo directly.
                val hasPendingSync = runCatching {
                    repository.observeHasPendingSync(currentUserId).first()
                }.getOrDefault(false)
                // Round 1 P2-4: a failed announcement write used to wait for
                // the next app start / reconnect while the app stayed open.
                // Retry it on every 5-minute tick while online, whether or
                // not any counts are pending, and keep the Settings
                // indicator true.
                if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                    val expired = runCatchingCancellable { repository.retryPendingAnnouncementCloudWrites(appContext) }.getOrDefault(emptyList())
                    if (expired.isNotEmpty()) {
                        statusMessageFlow.value = "Could not send — announcement expired"
                    }
                    refreshPendingAnnouncementCount()
                    if (hasPendingSync) {
                        triggerSync(silent = true)
                    }
                }
            }
        }
    }

    fun isEmailSignInSession(): Boolean {
        if (AuthFlowStore.isNewEmailSignup(appContext, currentUserId)) {
            return false
        }
        if (AuthFlowStore.isExplicitEmailSignIn(appContext, currentUserId)) {
            return true
        }
        return isEmailSignInProvider && !isGoogleSignedInProvider
    }

    fun retryInitialLoad() {
        loadInitialUserSession()
    }

    private fun loadInitialUserSession(keepInitialized: Boolean = false) {
        if (deleteInFlight) return
        initialLoadJob?.cancel()
        initialLoadJob = viewModelScope.launch {
            // Round 9 Area A P2: a delete-failure restart of an
            // already-initialized session must not flash the
            // loading screen by clearing the flag first.
            if (!keepInitialized) initializedFlow.value = false
            initialLoadOfflineErrorFlow.value = false
            // Fix 304: a retry re-arms the database-error flag too —
            // without this, a recovered database would keep showing
            // the error screen forever. Round 16 Area A P2-3:
            // derive it from the failing-flow count under the
            // lock — a bare false dropped the error screen
            // while flows were still in their retry loop.
            refreshDatabaseErrorFlagFromCount()

            // Fix 241 (2 Dec 2026 re-test): the body below had NO catch — any
            // throw (e.g. a Room read failing) left initializedFlow false
            // forever, so the app sat on LOGO_LOADING with no retry and no
            // error. Catch it: show the offline-error screen (with Retry)
            // instead of stranding the user. Cancellation is rethrown so a
            // superseded load never flips the flag for the new job.
            try {
            val signupName = AuthFlowStore.getSignupDisplayName(appContext, currentUserId)
            val effectiveFallbackName = signupName?.takeIf { it.isNotBlank() } ?: fallbackDisplayName

            val hasLocalBeforeSync = repository.hasLocalExistingData(currentUserId)
            val online = NetworkMonitor.isCurrentlyOnline(appContext)

            if (hasLocalBeforeSync) {
                repository.ensureExistingAccountSetupCompleted(
                    userId = currentUserId,
                    fallbackName = effectiveFallbackName,
                    accountCreatedAtMillis = accountCreatedAtMillis
                )
                AuthFlowStore.clearNewEmailSignup(appContext, currentUserId)
                initializedFlow.value = true
                refreshGlobalStats()
                refreshAnnouncements()
                ensureRemindersScheduled()
                if (online) {
                    triggerSync(silent = true)
                }
                return@launch
            }

            if (online) {
                isSyncingFlow.value = true
                val hadPendingSyncBefore = repository.getProfileOnce(currentUserId)?.pendingSync == true
                // Fix 322 Step 1 (9 Dec 2026, full A–Z audit): the 2 s
                // wrapper cancelled the repo sync (own timeout 10 s)
                // on slow data, then the null branch fired a SECOND
                // full sync — double reads exactly when the
                // connection is worst. Let syncWithCloud own its
                // 10 s bound; a failure below still retries in the
                // background via the failure branches.
                val syncResult = try {
                    repository.syncWithCloud()
                } finally {
                    isSyncingFlow.value = false
                }

                val hasLocalAfterSync = repository.hasLocalExistingData(currentUserId)
                if (hasLocalAfterSync) {
                    repository.ensureExistingAccountSetupCompleted(
                        userId = currentUserId,
                        fallbackName = effectiveFallbackName,
                        accountCreatedAtMillis = accountCreatedAtMillis
                    )
                    if (!hadPendingSyncBefore && syncResult.isSuccess) {
                        val syncedProfile = repository.getProfileOnce(currentUserId)
                        if (syncedProfile != null && !syncedProfile.pendingSync) {
                            ThemePreferenceStore.setThemeMode(
                                appContext,
                                AppThemeMode.fromStorageKey(syncedProfile.themeMode)
                            )
                        }
                    }
                    AuthFlowStore.clearNewEmailSignup(appContext, currentUserId)
                    if (syncResult.isFailure) {
                        // Initial sync failed but local data exists: keep
                        // syncing in the background so cloud data still
                        // arrives (same intent as the old null branch,
                        // without the cancelled-then-re-run double sync).
                        triggerSync(silent = true)
                        SyncWorker.enqueueWhenOnline(appContext)
                    }
                } else if (syncResult.isFailure) {
                    if (syncResult.exceptionOrNull() is TimeoutException) {
                        // S-P2-2: the cloud sync timed out, or another sync was
                        // already in flight — the data is still arriving, so
                        // retry in the background instead of showing the
                        // offline error.
                        triggerSync(silent = true)
                        SyncWorker.enqueueWhenOnline(appContext)
                    } else {
                        // Cloud fetch failed and there is no local data: do NOT show Setup!
                        initialLoadOfflineErrorFlow.value = true
                    }
                } else if (isEmailSignInSession()) {
                    // Email + password SIGN-IN: account already exists by definition; never show Setup
                    repository.ensureExistingAccountSetupCompleted(
                        userId = currentUserId,
                        fallbackName = effectiveFallbackName,
                        accountCreatedAtMillis = accountCreatedAtMillis
                    )
                    AuthFlowStore.clearNewEmailSignup(appContext, currentUserId)
                    repository.syncWithCloud()
                }
            } else {
                // Offline + no local data (fresh install, no internet): never show Setup
                initialLoadOfflineErrorFlow.value = true
            }

            initializedFlow.value = true
            refreshGlobalStats()
            refreshAnnouncements()
            ensureRemindersScheduled()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("MainViewModel", "Initial load failed, showing retry screen", e)
                initialLoadOfflineErrorFlow.value = true
                initializedFlow.value = true
            }
        }
    }

    private fun sameReminderConfig(
        a: UserProfileEntity,
        b: UserProfileEntity
    ): Boolean =
        a.remindersEnabled == b.remindersEnabled &&
            a.reminder1Hour == b.reminder1Hour &&
            a.reminder1Minute == b.reminder1Minute &&
            a.reminder2Hour == b.reminder2Hour &&
            a.reminder2Minute == b.reminder2Minute &&
            a.remindersUpdatedAtMillis == b.remindersUpdatedAtMillis

    /**
     * Round 13 Area A P2-2: schedule reminders from the
     * LATEST profile, never a stale snapshot. The ensure /
     * post-sync / edit paths each held a profile read (or
     * edit args) across an async gap; a newer reminder edit
     * landing in that gap scheduled its times, then the
     * stale path landed last and overwrote them. Generation
     * check before scheduling (re-read if an edit landed
     * during the read) plus a latest-profile re-check after
     * scheduling (an edit landing while this schedule waited
     * on the scheduler lock re-arms the latest times).
     * Returns the profile whose times are armed, or null
     * when there is no setup-complete profile.
     */
    private suspend fun scheduleRemindersFromLatestProfile(
    ): UserProfileEntity? {
        while (true) {
            val generationAtRead = reminderEditGeneration.get()
            val profile = repository.getProfileOnce(currentUserId)
                ?: return null
            if (!profile.setupCompleted) return null
            if (generationAtRead != reminderEditGeneration.get()) {
                continue
            }
            ReminderScheduler.scheduleReminders(
                context = appContext,
                enabled = profile.remindersEnabled,
                r1Hour = profile.reminder1Hour,
                r1Minute = profile.reminder1Minute,
                r2Hour = profile.reminder2Hour,
                r2Minute = profile.reminder2Minute,
                userId = currentUserId
            )
            val latest = repository.getProfileOnce(currentUserId)
            if (latest != null && latest.setupCompleted &&
                (generationAtRead != reminderEditGeneration.get() ||
                    !sameReminderConfig(latest, profile))
            ) {
                continue
            }
            return profile
        }
    }

    fun ensureRemindersScheduled() {
        // Bug-hunt 6 Dec 2026: this launch runs at ViewModel init with
        // no catch — a Room read throw (or a schedule throw) crashed
        // the app on open. A failed reminder schedule is a log line,
        // never a crash.
        launchTracked {
            try {
                scheduleRemindersFromLatestProfile()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainViewModel", "ensureRemindersScheduled failed", e)
            }
        }
    }

    override fun onCleared() {
        globalStatsRefreshJob?.cancel()
        globalStatsRetryJob?.cancel()
        announcementRetryJob?.cancel()
        announcementRefreshJob?.cancel()
        groupFlushJobs.values.forEach { it.cancel() }
        groupFlushJobs.clear()
        stopLiveGroupCounters()
        openGroupRefreshJob?.cancel()
        globalStatsListenerRemover?.invoke()
        globalStatsListenerRemover = null
        openGroupListenerRemover?.invoke()
        openGroupListenerRemover = null
        openGroupListenerGroupId = null
        openGroupIdFlow.value = null
        try {
            appContext.unregisterReceiver(dateChangeReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onCleared()
    }

    fun refreshCurrentDate(): LocalDate {
        val nowDate = LocalDate.now()
        if (currentDateFlow.value != nowDate) {
            currentDateFlow.value = nowDate
        }
        return nowDate
    }

    fun clearStatusMessage() {
        statusMessageFlow.value = null
    }

    // Round 24 Area A F2: generation-guarded clear for
    // banner timers / X taps / snackbar completion — a
    // newer message (even same text) is never wiped by
    // the previous one's dismissal.
    fun clearStatusMessageIfCurrent(generation: Long) {
        statusMessageFlow.clearIfCurrent(generation)
    }

    fun getUnsyncedTapCountForTest(): Int = getPersistedUnsyncedTapCount()

    // Round 29 Area A F8 test seam: park the VM's
    // current date (e.g. yesterday at the cap) so a
    // test can roll over to the real today through
    // onTapPlusOne's own refresh.
    internal fun setCurrentDateForTest(date: LocalDate) {
        currentDateFlow.value = date
    }

    // Round 33 Area A F5: date-keyed today count for
    // the synchronous cap pre-checks (see
    // persistedTodayForCap).
    private fun persistedTodayForCapCheck(
        tapDate: LocalDate
    ): Long {
        val state = uiState.value
        return persistedTodayForCap(
            tapDate = tapDate,
            latestDate = latestPersistedTodayDate,
            latestToday = latestPersistedToday,
            uiDate = state.currentDate,
            uiToday = state.todayCount,
            allDaysCountForTapDate = state.allDays
                .firstOrNull {
                    it.dateKey == tapDate.toString()
                }?.count
        )
    }

    // Round 44 Area A F4 + Round 45 F2: today's
    // RAW row in the recent-366 window, judged
    // for heal need too (see exactCapRefusal).
    private fun rawTodayRowNeedsHeal(
        tapDate: LocalDate
    ): Pair<Boolean, Boolean> {
        val raw = uiState.value.allDays.firstOrNull {
            it.dateKey == tapDate.toString()
        }
        return (raw != null) to
            (raw?.let { dayRowNeedsHeal(it) } == true)
    }

    /**
     * Round 28 Area A F9/F10: [onAccepted] (the tap
     * vibration) fires ONLY when the tap actually
     * counted — a tap refused by the delete/sign-out
     * fence, or eaten whole by the 100M cap, must not
     * buzz like a counted one (floating-overlay pattern,
     * Round 2). At the cap there is also no optimistic
     * +1 flash, no unsynced-tap record and no sync.
     */
    fun onTapPlusOne(onAccepted: () -> Unit = {}) {
        if (blockedByDelete()) return
        // Round 29 Area A F8: refresh the date FIRST and
        // judge the cap only from a count that belongs
        // to that date. Yesterday at 100M + midnight
        // rollover refused the first tap of the empty
        // new day (the stale pre-check ran before the
        // refresh inside launchSafe). When the persisted
        // count is another day's, the DAO's zero-move
        // guard is the judge and its result path below
        // gives the same single cap message.
        val tapDate = refreshCurrentDate()
        // Round 33 Area A F5: date-keyed sources, not
        // 0 on a collector date mismatch.
        val persistedTodayForTapDate =
            persistedTodayForCapCheck(tapDate)
        // Round 43 Area A F2: exact-cap only — a
        // corrupt over-cap row must reach the DAO so
        // the tap heals it to the displayed 100M
        // (added=0, cap message below); refusing
        // here left it corrupt/unexportable forever.
        // Round 44 Area A F4: and only with the raw
        // row in window — clamped sources alone
        // cannot tell legit cap from corrupt.
        val (rawInWindow, rawNeedsHeal) =
            rawTodayRowNeedsHeal(tapDate)
        if (exactCapRefusal(
                persistedTodayForTapDate,
                rawInWindow, rawNeedsHeal,
                DuroodRepository.MAX_COUNT
            )
        ) {
            statusMessageFlow.value =
                capFeedbackMessage(requested = 1L, added = 0L)
            return
        }
        // C-P3-1: snapshot the persisted base only when no tap is pending;
        // later taps in the same burst share the same base.
        if (optimisticTapDeltaFlow.value == 0L) {
            optimisticBaseTotalFlow.value = latestPersistedTotal
            optimisticBaseTodayFlow.value = persistedTodayForTapDate
        }
        optimisticTapDeltaFlow.value += 1L
        // Cluster A round 4: pin the optimistic floor at
        // base+delta so the shown value cannot drop back
        // to the persisted base in the window between
        // this tap's DAO commit and Room's emission of
        // the new total (see optimisticFloorTotalFlow).
        optimisticFloorTotalFlow.value = saturatingAddLong(
            optimisticBaseTotalFlow.value ?: latestPersistedTotal,
            optimisticTapDeltaFlow.value
        )
        optimisticFloorTodayFlow.value = tapDate to saturatingAddLong(
            optimisticBaseTodayFlow.value ?: persistedTodayForTapDate,
            optimisticTapDeltaFlow.value
        )
        // Round 6 Area A P2: if the queued tap is refused
        // (delete started) or cancelled before running, the
        // optimistic delta is rolled back — it used to leak a
        // phantom +1 on screen forever.
        // Cluster A round 4: [counted] distinguishes a
        // tap that landed in the DAO (delta settles, the
        // floor holds until Room's emission catches up)
        // from one that definitely did not count (fence
        // refusal, cap zero-move, DAO throw — the floor
        // drops by this tap's +1 with the delta).
        fun settleOptimisticTap(counted: Boolean) {
            optimisticTapDeltaFlow.value =
                (optimisticTapDeltaFlow.value - 1L).coerceAtLeast(0L)
            if (!counted) {
                optimisticFloorTotalFlow.value =
                    optimisticFloorTotalFlow.value
                        ?.minus(1L)
                        ?.takeIf { it > latestPersistedTotal }
                optimisticFloorTodayFlow.value =
                    optimisticFloorTodayFlow.value
                        ?.let { (date, value) ->
                            (date to value - 1L).takeIf {
                                value - 1L > latestPersistedToday
                            }
                        }
            }
            if (optimisticTapDeltaFlow.value == 0L &&
                optimisticFloorTotalFlow.value == null
            ) {
                optimisticBaseTotalFlow.value = null
                optimisticBaseTodayFlow.value = null
            }
        }
        launchSafe(
            onRejected = { settleOptimisticTap(counted = false) }
        ) {
            val activeDateKey = refreshCurrentDate().toString()
            val tapUserId = currentUserId
            // Round 18 Area A P3-2: epoch captured before
            // the increment; the batch record below is
            // bound to this uid+epoch and runs only on a
            // successful increment.
            val tapEpoch = WidgetAndFloatingBridge
                .unsyncedTapSnapshot(appContext).epoch
            var added = 0L
            var wrotePending = false
            try {
                val result = repository.incrementCountResult(
                    tapUserId, activeDateKey, 1L
                )
                added = result.added
                wrotePending = result.wrotePending
            } catch (e: CancellationException) {
                // Landing unknown (the increment may have
                // committed): keep the floor, the combine
                // settles it when Room's total arrives.
                settleOptimisticTap(counted = true)
                throw e
            } catch (e: Exception) {
                settleOptimisticTap(counted = false)
                throw e
            }
            settleOptimisticTap(counted = added > 0L)
            // F10: zero-move at the cap (persisted base
            // was stale) — honest message, and none of
            // the counted-tap side effects below.
            // Round 44 Area A F3: a zero-added heal
            // still wrote pendingSync — enqueue sync
            // for it (no vibration/record: nothing
            // counted). Legit zero-move enqueues none.
            if (added <= 0L) {
                statusMessageFlow.value =
                    capFeedbackMessage(requested = 1L, added = 0L)
                if (shouldEnqueueAfterIncrement(
                        added, wrotePending
                    )
                ) {
                    SyncWorker.enqueueWhenOnline(appContext)
                }
                return@launchSafe
            }
            onAccepted()
            SyncWorker.enqueueWhenOnline(appContext)
            if (recordPersistedUnsyncedTap(tapUserId, tapEpoch)) {
                triggerBatchSyncIfStillActive(tapUserId)
            }
        }
    }

    fun onAppPaused() {
        val hasDirtyGroups = GroupRepository.getDirtyGroupSyncIds(appContext, currentUserId).isNotEmpty()
        SyncWorker.enqueueWhenOnline(appContext)
        if ((uiState.value.hasPendingSync || hasDirtyGroups) && NetworkMonitor.isCurrentlyOnline(appContext)) {
            // R3-P2-33: triggerSync resets the batch counter on success; do
            // not zero it here on attempt.
            triggerSync(silent = true)
        }
    }

    fun onAddCustomAmount(
        amount: Long,
        onAccepted: () -> Unit = {}
    ): Boolean {
        if (amount <= 0L) return false
        // Round 32 Area A F10: a full cap refuses
        // synchronously (judged on today's persisted
        // count, like the tap path) so the dialog stays
        // open with the typed amount instead of closing
        // as if it counted. A partial add still accepts
        // and reports through capFeedbackMessage.
        val tapDate = refreshCurrentDate()
        // Round 33 Area A F5: date-keyed sources — a
        // collector date mismatch used to read 0, so
        // at-cap today accepted and the dialog closed
        // losing the typed amount.
        val persistedToday =
            persistedTodayForCapCheck(tapDate)
        // Round 44 Area A F4: raw-row-in-window
        // proof required (see onTapPlusOne); absent
        // raw row lets the DAO judge/heal.
        val (rawInWindow, rawNeedsHeal) =
            rawTodayRowNeedsHeal(tapDate)
        if (exactCapRefusal(
                persistedToday,
                rawInWindow, rawNeedsHeal,
                DuroodRepository.MAX_COUNT
            )
        ) {
            statusMessageFlow.value =
                capFeedbackMessage(requested = amount, added = 0L)
            return false
        }
        return launchSafe {
            val activeDateKey = refreshCurrentDate().toString()
            val result = repository.incrementCountResult(
                currentUserId, activeDateKey, amount
            )
            val added = result.added
            // Round 28 Area A F9/F10: vibration + sync
            // only for what actually landed; a partial
            // add near the cap says so instead of the
            // dialog closing as full success.
            capFeedbackMessage(amount, added)?.let {
                statusMessageFlow.value = it
            }
            // Round 44 Area A F3: zero-added heal
            // enqueues sync; legit zero-move none.
            if (added <= 0L) {
                if (shouldEnqueueAfterIncrement(
                        added, result.wrotePending
                    )
                ) {
                    SyncWorker.enqueueWhenOnline(appContext)
                }
                return@launchSafe
            }
            onAccepted()
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    // Round 33 Area A F6: Boolean accepted, like the
    // custom-counter dialogs — a delete/sign-out fence
    // refusal keeps the History dialog (and its typed
    // input) open instead of closing as if saved.
    fun onEditDayCount(
        dateKey: String,
        newCount: Long,
        oldCount: Long
    ): Boolean {
        return launchSafe {
            // Round 6 Area A P3: the History dialog edits an
            // ABSOLUTE count ("Durood Count" typed value, and the
            // reduction confirmation quotes the resulting total).
            // Applying it as a delta from the dialog-open snapshot
            // landed on a different number whenever the day moved
            // while the dialog was open (tap/sync). Set it
            // absolutely, as typed. oldCount stays for the
            // caller's reduction detection.
            repository.setDayCount(currentUserId, dateKey, newCount)
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    fun onCreateCustomCounter(
        name: String,
        targetCount: Long,
        onCreated: (String) -> Unit = {}
    ): Boolean {
        // Round 56 Area A F2: invisible-only name
        // refuses synchronously (dialog stays open
        // with its input); embedded invisibles strip.
        val cleanName = boundedCleanedNameOrNull(name)
            .orEmpty()
        if (cleanName.isEmpty() || targetCount <= 0L) {
            if (cleanName.isEmpty()) {
                statusMessageFlow.value =
                    "Enter a counter name."
            }
            return false
        }
        // Round 33 Area A F5: the 1,000-counter cap
        // refuses SYNCHRONOUSLY — entry used to accept,
        // the dialog closed, and the repository's async
        // cap throw lost the typed name/target.
        customCounterCapMessage(
            uiState.value.customCounters.size,
            DuroodRepository.MAX_CUSTOM_COUNTERS
        )?.let { message ->
            statusMessageFlow.value = message
            return false
        }
        return launchSafe {
            val id = repository.createCustomCounter(currentUserId, cleanName, targetCount)
            onCreated(id)
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    fun onTapCustomCounterPlusOne(
        counterId: String,
        onAccepted: () -> Unit = {}
    ) {
        launchSafe {
            val tapUserId = currentUserId
            // Round 18 Area A P3-2: uid/epoch-bound batch
            // record, only on a successful increment
            // (see onTapPlusOne).
            val tapEpoch = WidgetAndFloatingBridge
                .unsyncedTapSnapshot(appContext).epoch
            val result = repository
                .incrementCustomCounterResult(
                    tapUserId, counterId, 1L
                )
            val added = result.added
            // Round 28 Area A F9/F10: at-cap / refused
            // taps do not vibrate, record or sync.
            // added < 0 = counter gone, stay silent.
            // Round 44 Area A F3: a zero-added heal
            // wrote pending — enqueue sync for it.
            if (added <= 0L) {
                if (added == 0L) {
                    statusMessageFlow.value =
                        capFeedbackMessage(requested = 1L, added = 0L)
                }
                if (shouldEnqueueAfterIncrement(
                        added, result.wrotePending
                    )
                ) {
                    SyncWorker.enqueueWhenOnline(appContext)
                }
                return@launchSafe
            }
            onAccepted()
            SyncWorker.enqueueWhenOnline(appContext)
            if (recordPersistedUnsyncedTap(tapUserId, tapEpoch)) {
                triggerBatchSyncIfStillActive(tapUserId)
            }
        }
    }

    fun onAddCustomCounterAmount(
        counterId: String,
        amount: Long,
        onAccepted: () -> Unit = {}
    ): Boolean {
        if (amount <= 0L) return false
        // Round 33 Area A F5: at-cap counter refuses
        // synchronously in the VM too (the screen check
        // alone left the generic "please wait" notice
        // for a permanent cap).
        val counter = uiState.value.customCounters
            .firstOrNull { it.id == counterId }
        // Round 43 Area A F2 + Round 45 F2:
        // exact-cap only, and only when the row
        // needs no heal (see onTapPlusOne) — a
        // corrupt over-cap row, or an at-cap row
        // with a corrupt baseline/name/stamp,
        // reaches the DAO heal instead of refusing
        // forever.
        if (counter != null &&
            counter.currentCount ==
            DuroodRepository.MAX_COUNT &&
            !counterRowNeedsHeal(counter)
        ) {
            statusMessageFlow.value =
                capFeedbackMessage(
                    requested = amount, added = 0L
                )
            return false
        }
        return launchSafe {
            val result = repository
                .incrementCustomCounterResult(
                    currentUserId, counterId, amount
                )
            val added = result.added
            // Round 28 Area A F9/F10: partial add near
            // the cap is reported, not silent success;
            // vibration/sync only for what landed.
            // added < 0 = counter gone, stay silent.
            if (added >= 0L) {
                capFeedbackMessage(amount, added)?.let {
                    statusMessageFlow.value = it
                }
            }
            // Round 44 Area A F3: zero-added heal
            // enqueues sync; legit zero-move none.
            if (added <= 0L) {
                if (shouldEnqueueAfterIncrement(
                        added, result.wrotePending
                    )
                ) {
                    SyncWorker.enqueueWhenOnline(appContext)
                }
                return@launchSafe
            }
            onAccepted()
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    fun onUpdateCustomCounter(
        counterId: String,
        name: String,
        targetCount: Long,
        currentCount: Long,
        countAtDialogOpen: Long = currentCount
    ): Boolean {
        val cleanName = boundedCleanedNameOrNull(name)
            ?: run {
                statusMessageFlow.value =
                    "Enter a counter name."
                return false
            }
        return launchSafe {
            // R3-P2-35: the edit dialog snapshots its count at open; a tap
            // made while it was open must not be overwritten by that stale
            // value. Apply only the user's intended change (typed - open)
            // on top of the LIVE count, and set name/target without
            // touching the count.
            val delta = currentCount - countAtDialogOpen
            // Round 43 Area A F2: always adjust — the
            // DAO heals a corrupt row to its clamped
            // base before applying the delta, so the
            // typed count lands exactly (raw -100,
            // typed 5 -> 5; raw Long.MAX, typed
            // 99,999,999 -> 99,999,999), and an
            // unchanged Save (delta 0) still heals a
            // corrupt row to the displayed value. A
            // zero delta on a legit row writes nothing
            // in the DAO.
            repository.adjustCustomCounter(currentUserId, counterId, delta)
            repository.updateCustomCounterMeta(
                userId = currentUserId,
                counterId = counterId,
                name = cleanName,
                targetCount = targetCount
            )
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    // Round 33 Area A F6: Boolean accepted — fence
    // refusal keeps the delete dialog open.
    fun onDeleteCustomCounter(counterId: String): Boolean {
        return launchSafe {
            repository.deleteCustomCounter(currentUserId, counterId)
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    fun onCompleteSetup(displayName: String, dailyTarget: Int) {
        // Round 14 Area A P2-2: capture the reminder-edit
        // generation at entry — the defaults fallback below
        // may only arm when no reminder edit landed during
        // setup (an edit's own latest-profile schedule is
        // the authority then).
        val reminderGenerationAtSetup = reminderEditGeneration.get()
        launchSafe {
            val completed = repository.completeSetup(
                userId = currentUserId,
                displayName = displayName,
                dailyTarget = dailyTarget,
                fallbackStartedAtMillis = accountCreatedAtMillis
            )
            if (!completed) {
                // Round 56 Area A F2: invisible-only
                // name — setup did not complete; no
                // signup clear / reminder arm / sync
                // behind a false success.
                statusMessageFlow.value = "Enter your name."
                return@launchSafe
            }
            AuthFlowStore.clearNewEmailSignup(appContext, currentUserId)
            initialLoadOfflineErrorFlow.value = false
            // Round 14 Area A P2-2: arm via the generation-
            // guarded latest-profile path — the direct
            // schedule from a snapshot taken here overwrote
            // a reminder edit landing during setup.
            val scheduled = scheduleRemindersFromLatestProfile()
            if (scheduled == null &&
                reminderGenerationAtSetup ==
                    reminderEditGeneration.get()
            ) {
                // Round 6 Area C (P3): setup just completed,
                // so reminders arm NOW — a null profile read
                // (race / Room blip) used to skip scheduling
                // entirely and the new user got no reminders
                // until a later app open. Fall back to the
                // entity defaults (18:00 / 21:00, on), but
                // only when no reminder edit superseded
                // setup; the next profile-driven schedule
                // overwrites them.
                ReminderScheduler.scheduleReminders(
                    context = appContext,
                    enabled = true,
                    r1Hour = 18,
                    r1Minute = 0,
                    r2Hour = 21,
                    r2Minute = 0,
                    userId = currentUserId
                )
            }
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    fun onUpdatePlan(dailyTarget: Int) {
        launchSafe {
            repository.updatePlan(currentUserId, dailyTarget)
            statusMessageFlow.value = "Plan updated: $dailyTarget / day"
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    /** Round 56 Area A F2: false = refused at entry
     *  (invisible-only name / delete-sign-out fence)
     *  so the dialog stays open with its input;
     *  "Name updated" only when the save landed. */
    fun onUpdateDisplayName(displayName: String): Boolean {
        if (boundedCleanedNameOrNull(displayName) == null) {
            statusMessageFlow.value = "Enter your name."
            return false
        }
        return launchSafe {
            val saved = repository.updateDisplayName(
                currentUserId, displayName
            )
            if (!saved) {
                statusMessageFlow.value = "Enter your name."
                return@launchSafe
            }
            statusMessageFlow.value = "Name updated"
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    fun onUpdateReminders(
        enabled: Boolean,
        r1Hour: Int,
        r1Minute: Int,
        r2Hour: Int,
        r2Minute: Int
    ) {
        // P2-2: bump at entry so any schedule path holding a
        // pre-edit snapshot knows it is stale, even before
        // this edit's async write lands.
        reminderEditGeneration.incrementAndGet()
        launchSafe {
            repository.updateReminders(currentUserId, enabled, r1Hour, r1Minute, r2Hour, r2Minute)
            // P2-2: arm the LATEST profile — a second edit
            // landing during this write supersedes these args.
            val scheduled = scheduleRemindersFromLatestProfile()
            statusMessageFlow.value =
                if (scheduled?.remindersEnabled ?: enabled) {
                    "Reminders updated"
                } else {
                    "Reminders paused"
                }
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
    }

    // Round 5 Area A P2: while account deletion runs, every
    // mutation is refused. A tap/edit landing mid-delete wrote
    // rows after the wipe (resurrecting counts under the deleted
    // uid) or raced the group-leave loop; only sync was blocked.
    private fun blockedByDelete(): Boolean {
        if (deleteInFlight) {
            statusMessageFlow.value = "Account deletion in progress — please wait."
            return true
        }
        // Round 10 Area A P2-1: same fence while sign-out runs —
        // a counter tap / edit landing mid-teardown wrote under
        // the account being signed out (and its sync then raced
        // the credential clear). launchSafe/launchTracked check
        // this at entry and at execution, so every mutable VM
        // operation is covered.
        if (isSignOutInFlight()) {
            statusMessageFlow.value = "Signing out — please wait."
            return true
        }
        return false
    }

    // Round 32 Area A F10: returns whether the mutation
    // was accepted at entry (false = delete/sign-out
    // fence refused it synchronously) so dialogs can
    // stay open with the typed input on refusal, like
    // the Settings restore-confirm pattern.
    private fun launchSafe(
        onRejected: () -> Unit = {},
        block: suspend () -> Unit
    ): Boolean {
        // Round 7 Area A P1/P3 (untracked jobs / launchSafe
        // leak): refuse at ENTRY during delete (a nested
        // launchSafe from a mutation the delete is cancelling
        // used to spawn an untracked job after the delete's
        // snapshot), track the job BEFORE it can run (LAZY +
        // start), and fire onRejected exactly once — the old
        // plain-var executed flag could double-fire the
        // rejection cleanup (optimistic delta rolled back
        // twice) or leak it across threads.
        val rejected = java.util.concurrent.atomic.AtomicBoolean(false)
        fun rejectOnce() {
            if (rejected.compareAndSet(false, true)) {
                runCatching { onRejected() }
            }
        }
        if (blockedByDelete()) {
            rejectOnce()
            return false
        }
        val executed = java.util.concurrent.atomic.AtomicBoolean(false)
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            // Checked at EXECUTION too: a mutation queued just
            // before Delete was tapped must not run during it.
            if (blockedByDelete()) {
                rejectOnce()
                return@launch
            }
            executed.set(true)
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                statusMessageFlow.value = e.message ?: "Something went wrong."
            }
        }
        trackMutationJob(job) { cause ->
            // Round 6 Area A P2: cancelled before it ever ran
            // (delete cancelling queued mutations) — the caller
            // still gets its rejection cleanup, e.g. the
            // optimistic tap delta must not leak.
            if (!executed.get() && cause is CancellationException) {
                rejectOnce()
            }
        }
        job.start()
        return true
    }

    /**
     * Round 7 Area A P1: register a one-shot user-data job so
     * account deletion cancels AND waits for it. Several
     * viewModelScope.launch paths (restore, announcement
     * publish/delete/action, group refresh/flush/history,
     * reminder arming, reconnect group flush) were untracked
     * and could write through the delete wipe.
     */
    private fun launchTracked(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher? = null,
        onRejected: () -> Unit = {},
        // Round 9 Area A P2: fired when the block started but
        // did not finish (cancelled after start, or threw).
        // Defaults to onRejected; callers whose rejection
        // cleanup differs from their abort cleanup pass both.
        onAborted: (() -> Unit)? = null,
        block: suspend () -> Unit
    ): Job {
        // Round 8 Area A P1 (launchTracked LAZY + delete
        // check): this used to launch eagerly and track the
        // returned job afterwards, with no delete check at
        // all — the block could run (and write) before it was
        // tracked, a launch during delete was never in the
        // delete's cancel snapshot, and a launch racing the
        // snapshot from another thread slipped between the
        // snapshot and the tracking. Mirror launchSafe:
        // refuse at entry during delete, track BEFORE start
        // (LAZY), re-check at execution, and fire onRejected
        // exactly once when the block never runs (callers
        // holding a flag/callback must not wedge).
        val rejected = java.util.concurrent.atomic.AtomicBoolean(false)
        fun rejectOnce() {
            if (rejected.compareAndSet(false, true)) {
                runCatching { onRejected() }
            }
        }
        val aborted = java.util.concurrent.atomic.AtomicBoolean(false)
        fun abortOnce() {
            if (aborted.compareAndSet(false, true)) {
                runCatching { (onAborted ?: onRejected)() }
            }
        }
        if (blockedByDelete()) {
            rejectOnce()
            return Job().apply { complete() }
        }
        val executed = java.util.concurrent.atomic.AtomicBoolean(false)
        // Round 9 Area A P2: the block ran with NO catch — a
        // throw crashed the app, and a cancellation after start
        // lost the caller's callback/state completion entirely
        // (announcement onComplete never fired, init loaded
        // flags never set). Catch, settle via onAborted exactly
        // once, and rethrow only cancellation.
        suspend fun runBlock() {
            if (blockedByDelete()) {
                rejectOnce()
                return
            }
            executed.set(true)
            try {
                block()
            } catch (e: CancellationException) {
                abortOnce()
                throw e
            } catch (e: Exception) {
                Log.w("MainViewModel", "Tracked job failed", e)
                abortOnce()
            }
        }
        val job = if (dispatcher == null) {
            viewModelScope.launch(start = CoroutineStart.LAZY) { runBlock() }
        } else {
            viewModelScope.launch(dispatcher, start = CoroutineStart.LAZY) {
                runBlock()
            }
        }
        trackMutationJob(job) { cause ->
            if (!executed.get() && cause is CancellationException) {
                rejectOnce()
            }
        }
        job.start()
        return job
    }

    private fun trackMutationJob(
        job: Job,
        onComplete: (Throwable?) -> Unit = {}
    ): Job {
        mutationJobs.add(job)
        job.invokeOnCompletion { cause ->
            mutationJobs.remove(job)
            onComplete(cause)
        }
        return job
    }

    // R1 sync-error surfacing: turn a sync exception into one short,
    // human-readable line for Settings DATA & BACKUP. Raw Firestore text
    // ("PERMISSION_DENIED: Missing or insufficient permissions.") means
    // nothing on the phone.
    internal fun mapSyncErrorMessage(error: Throwable?): String {
        // Round 38 Area A F4: bound the raw message
        // FIRST (surrogate-safe) — the contains scans
        // below ran over a possibly mega-string five
        // times, and the fallback take(80) could split
        // a surrogate pair. Every real sync message
        // (incl. the deleted-account line) is far
        // under the cap, so mapping is unchanged.
        // (OrNull form: a whitespace mega-message
        // still reads as blank, not as an ellipsis.)
        val raw = capErrorDetailTextOrNull(error?.message)
            .orEmpty()
        return when {
            // Round 2 Area A P3-12: the deleted-account message must
            // survive mapping verbatim — the generic branch prefixed
            // "Sync failed: ", so the equality check in triggerSync
            // never matched and the user was promised a retry for an
            // account that can never sync again.
            raw.contains(DuroodRepository.ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE) ->
                DuroodRepository.ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
            raw.contains("PERMISSION_DENIED", ignoreCase = true) ||
                raw.contains("permission", ignoreCase = true) ->
                "Sync failed: server refused the write (permissions)"
            // Fix 156: quota exhaustion fell through to the raw
            // truncated branch, hiding the one fact that matters
            // (it self-heals at the daily reset).
            raw.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                raw.contains("quota", ignoreCase = true) ->
                "Sync failed: server daily limit reached — will sync after it resets"
            error is TimeoutException || raw.contains("timed out", ignoreCase = true) ->
                "Sync failed: timed out"
            raw.contains("UNAUTHENTICATED", ignoreCase = true) ->
                "Sync failed: sign-in expired — sign in again to sync"
            raw.contains("UNAVAILABLE", ignoreCase = true) ->
                "Sync failed: server unavailable"
            raw.isNotBlank() ->
                "Sync failed: ${capErrorDetailText(raw, 80)}"
            else -> "Sync failed — will retry automatically"
        }
    }

    fun triggerSync(silent: Boolean = false) {
        // Round 4 Area A P1: no sync may start during account
        // deletion — it could re-push counts after the tombstone.
        // Round 10 Area A P2-1: nor during sign-out.
        // Round 29 Area A F2: a MANUAL sync refused here
        // says so (the Settings button is also disabled
        // in this window now); silent internal syncs
        // stay silent.
        if (deleteInFlight || isSignOutInFlight()) {
            if (!silent) {
                statusMessageFlow.value = if (deleteInFlight) {
                    "Account deletion in progress — please wait."
                } else {
                    "Signing out — please wait."
                }
            }
            return
        }
        val now = System.currentTimeMillis()
        val currentJob = syncJob
        val isReallyActive = currentJob?.isActive == true

        if (!silent) {
            // Manual sync from Settings → DATA & BACKUP: must never be blocked by a stale flag
            if (isReallyActive && (now - syncStartedAtMillis > DuroodRepository.CLOUD_SYNC_TIMEOUT_MS + 2_000L)) {
                // Fix 135 (Round 9 B4): cancel only — do NOT clear the
                // flags here. The cancelled job's finally{} runs async
                // afterwards; clearing here (and in that finally) wiped
                // the replacement sync's flags mid-run. The generation
                // counter below makes the old finally a no-op.
                currentJob?.cancel()
            } else if (isReallyActive) {
                // Round 1 sync P3-4: a tap while a silent sync is in flight
                // used to return with no feedback at all — the button still
                // said "Sync Now" and looked dead. Say so; the button itself
                // flips to "Syncing..." via isSyncingFlow below.
                statusMessageFlow.value = "Syncing…"
                return
            } else {
                syncInFlight.set(false)
                isSyncingFlow.value = false
            }
        } else {
            // Automated / silent sync: return if already active or syncing
            if (isReallyActive || isSyncingFlow.value) return
            if (syncInFlight.get() && (now - syncStartedAtMillis > DuroodRepository.CLOUD_SYNC_TIMEOUT_MS + 2_000L)) {
                syncInFlight.set(false)
            }
            if (!syncInFlight.compareAndSet(false, true)) return
        }

        syncInFlight.set(true)
        syncStartedAtMillis = now
        val mySyncGeneration = ++syncGeneration
        // Round 1 sync P3-4: show "Syncing..." at once. The job used to set
        // this only after the online check + profile read, so between the tap
        // and that point the button still said "Sync Now" and a second tap
        // looked dead. The job's finally{} clears it again.
        isSyncingFlow.value = true
        syncJob = viewModelScope.launch {
            try {
                if (!NetworkMonitor.isCurrentlyOnline(appContext)) {
                    SyncWorker.enqueueWhenOnline(appContext)
                    if (!silent) {
                        statusMessageFlow.value = "Offline — saved on phone, will sync when internet returns."
                    }
                    return@launch
                }
                val hadPendingSyncBefore = repository.getProfileOnce(currentUserId)?.pendingSync == true
                // Round 13 Area A P3-2: snapshot the batch
                // counter this sync covers — on success only
                // these taps are cleared (subtract), never
                // taps that land during the sync.
                // Round 14 Area A P3-1: snapshot count AND
                // epoch — if the 100-tap threshold reset
                // fires during this sync, the success
                // subtract must not clear the new epoch's
                // taps a second time.
                val unsyncedTapsAtSyncStart =
                    WidgetAndFloatingBridge.unsyncedTapSnapshot(
                        appContext
                    )
                isSyncingFlow.value = true
                // Fix R5-S-P3-4 (Round 5): syncWithCloud already applies
                // the same 10s timeout internally — the outer wrapper
                // always fired first, so the inner timeout path (and its
                // error) never ran from here. Let the repo own the timeout.
                // Quota fix (28 Dec 2026): a manual Sync Now
                // (silent = false) forces the whole-history
                // reconcile; automatic syncs read only the
                // recent window.
                val result = repository.syncWithCloud(
                    forceFullHistory = !silent
                )

                if (result.isSuccess) {
                    // R3-P2-33: reset the batch counters only on a successful
                    // sync — resetting on attempt meant a failed/offline sync
                    // wiped the counter and the next batch sync needed 100
                    // fresh taps. Fix 163 (Round 10 L3-P3-3): one call now
                    // resets the single shared persisted counter (the two
                    // lines used to reset an in-memory var + the bridge's
                    // persisted one separately).
                    // Round 13 Area A P3-2: subtract only the
                    // snapshot — zeroing also wiped taps that
                    // landed during this sync.
                    WidgetAndFloatingBridge.subtractUnsyncedTaps(
                        appContext, unsyncedTapsAtSyncStart
                    )
                    val profile = repository.getProfileOnce(currentUserId)
                    if (profile != null && !hadPendingSyncBefore && !profile.pendingSync) {
                        ThemePreferenceStore.setThemeMode(
                            appContext,
                            AppThemeMode.fromStorageKey(profile.themeMode)
                        )
                    }
                    if (profile != null && profile.setupCompleted) {
                        // P2-2: re-read latest before arming —
                        // a reminder edit landing during the
                        // sync must not be overwritten by this
                        // post-sync snapshot.
                        scheduleRemindersFromLatestProfile()
                    }
                }
                // Fix 140 (Round 9 L1-P1-4): the group push runs
                // independently of the personal sync result — the old code
                // only pushed group stats inside `if (result.isSuccess)`,
                // so a personal-sync failure skipped the group upload
                // entirely with no error shown. Its result drives the
                // status message below.
                val groupPushOk = pushDirtyGroupStatsDuringBatchSync()
                // Fix 313: mirror this member's daily history into every
                // MAIN_DUROOD group (best-effort; a failure is silent
                // and the next sync retries it).
                runCatching { pushMemberHistoryForAllGroups() }
                // R1 sync-error surfacing: record the failure persistently
                // (silent or not). Cleared on the next success. A sync that
                // failed only because another sync is already running is not
                // an error — the in-flight sync covers the same data and its
                // own result sets/clears this line.
                var mappedError: String? = null
                // Round 11 Area A P3-2/P3-3: a successful sync
                // that skipped damaged/over-cap records carries
                // a warning — surface it in Settings (persisted
                // like a sync error) instead of plain success.
                val syncWarning = if (result.isSuccess) {
                    repository.peekSyncWarning(currentUserId)
                } else {
                    null
                }
                if (result.isSuccess && syncWarning != null) {
                    lastSyncErrorFlow.value = syncWarning
                    appContext.getSharedPreferences(SYNC_ERROR_PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putString(lastSyncErrorKey(currentUserId), syncWarning).apply()
                } else if (result.isSuccess) {
                    lastSyncErrorFlow.value = null
                    appContext.getSharedPreferences(SYNC_ERROR_PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().remove(lastSyncErrorKey(currentUserId)).apply()
                } else {
                    val errMsg = result.exceptionOrNull()?.message.orEmpty()
                    if (!errMsg.contains("already in progress", ignoreCase = true)) {
                        mappedError = mapSyncErrorMessage(result.exceptionOrNull())
                        lastSyncErrorFlow.value = mappedError
                        appContext.getSharedPreferences(SYNC_ERROR_PREFS_NAME, Context.MODE_PRIVATE)
                            .edit().putString(lastSyncErrorKey(currentUserId), mappedError).apply()
                    }
                }
                if (!silent) {
                    // Fix 140 (Round 9 L1-P1-4): a failed group push has
                    // its own status — the old code reported "Synced with
                    // cloud" whenever the personal sync succeeded, even
                    // when the group counts never left the phone.
                    statusMessageFlow.value = if (!groupPushOk) {
                        GroupRepository.lastMemberStatsError
                            ?: "Group sync failed — will retry"
                    } else if (result.isSuccess && syncWarning != null) {
                        syncWarning
                    } else if (result.isSuccess) {
                        "Synced with cloud"
                    } else if (mappedError?.contains(DuroodRepository.ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE) == true) {
                        // Fix 120 (Round 7 S-P3-1): a deleted account can
                        // never sync again — do not promise a retry.
                        mappedError
                    } else {
                        // Fix 157: banner asal wajah bole (quota/permissions),
                        // sirf "queued" jhoot tha aur retry schedule bhi nahi
                        // hota tha. Neeche failure par enqueue bhi hai.
                        mappedError ?: "Sync queued — will retry automatically"
                    }
                }
                // Fix 162 (Round 10 L3-P3-2): a manual day edit whose
                // cloud count moved on another device was NOT uploaded
                // this sync — say so, instead of reporting "Synced with
                // cloud" while the edit sits un-uploaded on this phone.
                // Exactly once per detection (takeNew... drains); the row
                // stays blocked until the user edits that day again.
                // Round 3 Area A P3: peek, show, THEN mark surfaced —
                // draining first marked it told even if this coroutine
                // was cancelled before the message was set.
                val newConflicts = repository.peekNewManualEditConflicts()
                if (newConflicts.isNotEmpty()) {
                    // Round 4 Area A P2: counter conflicts carry
                    // the counter name as label.
                    val days = newConflicts.take(2)
                        .joinToString(", ") { it.label.ifBlank { it.dateKey } }
                    val more = if (newConflicts.size > 2) " and ${newConflicts.size - 2} more" else ""
                    statusMessageFlow.value =
                        "Change to $days$more not uploaded — the count changed on another device. Edit it again to apply your change."
                    repository.markManualEditConflictsSurfaced(newConflicts)
                }
                if (!result.isSuccess &&
                    mappedError?.contains(DuroodRepository.ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE) != true &&
                    mappedError?.contains("daily limit") != true
                ) {
                    SyncWorker.enqueueWhenOnline(appContext)
                }
                refreshGlobalStats()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Bug-hunt 6 Dec 2026: the sync job had try/finally but no catch —
                // a Room/DataStore throw inside crashed the app on open. A failed
                // sync is a status message, never a crash.
                Log.w("MainViewModel", "Sync failed with an unexpected error", e)
                lastSyncErrorFlow.value = "Sync failed — will retry automatically"
            } finally {
                // Fix 135 (Round 9 B4): only the latest generation clears
                // the flags — a cancelled job's late finally must not wipe
                // its replacement's state.
                if (mySyncGeneration == syncGeneration) {
                    isSyncingFlow.value = false
                    syncInFlight.set(false)
                }
            }
        }
    }

    /** Round 47 Area A F1: JSON-only delegate for
     *  callers with no warning channel. The
     *  Settings export uses [exportBackupWithWarnings]
     *  so quarantine warnings reach the picker-
     *  return notice instead of a pre-picker status
     *  the banner auto-clears unseen. */
    suspend fun exportBackupJson(): String =
        exportBackupWithWarnings().json

    suspend fun exportBackupWithWarnings(
    ): DuroodRepository.ExportOutcome {
        // Round 10 Area A P2-1: no export during sign-out — the
        // snapshot would race the teardown and could hand back a
        // backup of an account already signed out.
        if (isSignOutInFlight()) {
            throw IllegalStateException(
                "Signing out — please wait and retry export."
            )
        }
        // Round 11 Area A P2-3: no export in the delete-confirm
        // credential-clear window either.
        if (backupTransferState.deleteConfirmInFlight.value) {
            throw IllegalStateException(
                "Account deletion is starting — please wait."
            )
        }
        // Round 4 Area A P1/P2: export vs delete/restore — see
        // accountOperationClaim. The repository export also runs
        // under syncMutex with a transactional snapshot; this guard
        // covers the group/ledger reads below, which happen outside
        // that mutex.
        val claimToken = accountOperationClaim.tryClaim()
            ?: throw IllegalStateException(
                "Another account operation is in progress — please wait and retry export."
            )
        exportInFlightFlow.value = true
        try {
        // Round 1 P1-3: groups are local-only, so the backup is their only
        // durability — include the user's groups as registry JSON.
        // Fix 129 (Round 8 P3-5): the registry read + JSON encode ran on
        // the caller's thread (Settings, Main) — move it to IO.
        // Round 9 Area A P3: consistent snapshot. Groups/ledger
        // were read BEFORE the personal snapshot with nothing
        // checking they still matched afterwards — a group tap
        // landing in between (it writes group + personal counts)
        // produced a backup whose halves came from different
        // instants. Re-read the group side after the personal
        // snapshot; only an unchanged group side proves the
        // halves coexisted. Retry a bounded number of times,
        // then ask the user to retry instead of handing back a
        // torn backup.
        return withContext(Dispatchers.IO) {
            fun groupSide(): Triple<
                List<String>,
                List<org.json.JSONObject>,
                Map<String, Map<String, Long>>
            > {
                val json = GroupRepository
                    .getGroupsForUser(appContext, currentUserId)
                    .map { GroupRepository.encodeGroupForBackup(it) }
                val ledger = GroupRepository
                    .getGroupDailyLedgerSnapshot(appContext, currentUserId)
                return Triple(json.map { it.toString() }, json, ledger)
            }
            var lastError: Exception? = null
            repeat(EXPORT_SNAPSHOT_ATTEMPTS) {
                val (encodedBefore, groupJsonBefore, ledgerBefore) = groupSide()
                val outcome =
                    repository.exportBackupJsonWithWarnings(
                        currentUserId, groupJsonBefore,
                        ledgerBefore
                    )
                val (encodedAfter, _, ledgerAfter) = groupSide()
                if (encodedBefore == encodedAfter &&
                    ledgerBefore == ledgerAfter
                ) {
                    // Round 46 Area A F2 + Round 47 F1:
                    // quarantined invalid-identity rows
                    // were left out of the backup — the
                    // warnings ride the outcome to the
                    // picker-return notice (save success
                    // / cancel / failure), never a
                    // pre-picker status the Settings
                    // banner auto-clears in 4s while the
                    // picker is open.
                    return@withContext outcome
                }
                lastError = IllegalStateException(
                    "Counts changed during export — please try again."
                )
            }
            throw lastError ?: IllegalStateException(
                "Backup export failed — please try again."
            )
        }
        } finally {
            // Round 16 Area A P3-1: release only OUR claim.
            if (accountOperationClaim.release(claimToken)) {
                exportInFlightFlow.value = false
            }
        }
    }

    /**
     * Round 31 Area A F9: returns true only when the
     * restore was accepted and launched. Every refusal
     * returns false so Settings keeps the picked file
     * instead of clearing it into a silent no-op.
     */
    fun restoreBackupJson(jsonText: String): Boolean {
        // Round 10 Area A P2-1: no restore during sign-out.
        if (isSignOutInFlight()) {
            statusMessageFlow.value = "Signing out — please wait."
            return false
        }
        // Round 11 Area A P2-3: nor in the delete-confirm window.
        if (backupTransferState.deleteConfirmInFlight.value) {
            statusMessageFlow.value =
                "Account deletion is starting — please wait."
            return false
        }
        // Round 4 Area A P1: restore vs delete/export — claimed
        // synchronously so a Delete tap during the restore (or a
        // second Restore tap) cannot interleave with it.
        val claimToken = accountOperationClaim.tryClaim()
        if (claimToken == null) {
            statusMessageFlow.value =
                "Another account operation is in progress — please wait and retry restore."
            return false
        }
        val restoreClaimToken: Long = claimToken
        restoreInFlightFlow.value = true
        // Round 16 Area A P3-1: every release path
        // (rejected / aborted / finally) releases only
        // THIS restore's claim token. A late abort after
        // the finally already released and a delete/
        // export/next restore claimed must not clear
        // that operation's claim or its in-flight UI.
        fun releaseRestoreClaim(): Boolean {
            val released = accountOperationClaim.release(restoreClaimToken)
            if (released) restoreInFlightFlow.value = false
            return released
        }
        launchTracked(
            // Round 8 Area A P1: if the restore block never runs
            // (delete refused it / cancelled before start), the
            // account-operation flag claimed above must still
            // release — it was only freed in the block's finally.
            onRejected = {
                if (releaseRestoreClaim()) {
                    statusMessageFlow.value =
                        "Restore could not start — please try again."
                }
            },
            // Cancelled/threw after start: the block's finally
            // releases the claim; token release here is a
            // no-op if it already did (or a newer operation
            // has since claimed).
            onAborted = { releaseRestoreClaim() }
        ) {
            // Fix 316 (BUG-10): a Room throw during a user-initiated backup
            // restore must never crash the app — guard the whole restore.
            // Round 3 Area A P3: but cancellation still rethrows (below).
            var personalRestoreSucceeded = false
            try {
            // Fix 129 (Round 8 P3-5): the backup JSON parse ran on Main.
            val result = withContext(Dispatchers.IO) {
                repository.restoreBackupJson(currentUserId, jsonText)
            }
            personalRestoreSucceeded = result.isSuccess
            // Round 1 P1-3: merge the backup's groups back into the local
            // registry (newer updatedAtMillis wins per group; locally deleted
            // groups are never resurrected).
            var restoredGroups = 0
            var restoredLedgerDays = 0
            // Round 4 Area A P3: a throw in the GROUP half must not
            // report "Invalid backup file." when the personal restore
            // already landed, nor skip the sync below — partial
            // success is reported as partial success.
            var groupRestoreFailed = false
            // Round 29 Area B F1: set when the group half
            // is refused for an account change — the
            // personal half above may already have
            // landed, so the message below reports a
            // partial restore, and no group writes run
            // under the signed-out/other session (the
            // repository entry fences are the backstop).
            var groupRestoreAccountChanged = false
            if (result.isSuccess) {
                try {
                // Fix 129 (Round 8 P3-5): the group decode + registry
                // restore are disk IO — off Main.
                val backupGroups = withContext(Dispatchers.IO) {
                    result.getOrNull()?.groupsJson
                        ?.mapNotNull { GroupRepository.decodeGroupFromBackup(it) }
                        .orEmpty()
                }
                // Fix 322 Step 7: the group's daily ledger
                // rides with the groups (restored below,
                // after the groups so its registry filter
                // sees them).
                val backupLedger = result.getOrNull()?.groupDailyLedger.orEmpty()
                if ((backupGroups.isNotEmpty() ||
                        backupLedger.isNotEmpty()) &&
                    !groupActorStillCurrent(currentUserId)
                ) {
                    groupRestoreAccountChanged = true
                } else {
                if (backupGroups.isNotEmpty()) {
                    restoredGroups = withContext(Dispatchers.IO) {
                        GroupRepository.restoreGroupsFromBackup(
                            appContext, currentUserId, backupGroups
                        )
                    }
                    // -1 = the repository fence refused
                    // (switch between the recheck above
                    // and its entry): partial restore.
                    if (restoredGroups < 0) {
                        restoredGroups = 0
                        groupRestoreAccountChanged = true
                    }
                    if (restoredGroups > 0) reloadUserGroupsAndCelebrations()
                }
                if (backupLedger.isNotEmpty()) {
                    // Recheck between the halves: a switch
                    // during the groups restore refuses
                    // the ledger half alone.
                    if (!groupActorStillCurrent(currentUserId)) {
                        groupRestoreAccountChanged = true
                    } else {
                        restoredLedgerDays = withContext(Dispatchers.IO) {
                            GroupRepository.restoreGroupDailyLedgerFromBackup(
                                appContext, currentUserId, backupLedger
                            )
                        }
                        if (restoredLedgerDays < 0) {
                            restoredLedgerDays = 0
                            groupRestoreAccountChanged = true
                        }
                        if (restoredLedgerDays > 0) reloadUserGroupsAndCelebrations()
                    }
                }
                }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("MainViewModel", "Group restore from backup failed", e)
                    groupRestoreFailed = true
                }
                try {
                    // Round 14 Area A P2-2: generation-guarded
                    // latest-profile arm — a reminder edit
                    // landing during the restore must not be
                    // overwritten by the restored snapshot.
                    scheduleRemindersFromLatestProfile()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Reminder reschedule is best-effort after restore.
                }
            }
            statusMessageFlow.value = result.fold(
                onSuccess = { outcome ->
                    // P3-4: personal records only —
                    // groups/ledger announce separately,
                    // never folded into the record total.
                    restoreSuccessMessage(
                        restoredItems = outcome.restoredItems,
                        restoredGroups = restoredGroups,
                        restoredLedgerDays = restoredLedgerDays,
                        skippedEntries = outcome.skippedEntries,
                        // Round 6 Area A P2: stale-backup warning.
                        warnings = outcome.warnings,
                        groupRestoreFailed = groupRestoreFailed,
                        groupRestoreAccountChanged =
                            groupRestoreAccountChanged
                    )
                },
                onFailure = { error ->
                    when {
                        // Round 16 Area A P1-2: bounded mutex
                        // wait — sync landing unknown, retry.
                        error is DuroodRepository.Companion
                            .SyncLandingUnknownException ->
                            error.message
                                ?: "Sync is still finishing — please retry restore in a moment."
                        // Round 4 Area A P3: empty-backup refusal says so
                        // instead of the generic invalid-file line.
                        error.message?.contains(
                            "empty", ignoreCase = true
                        ) == true ->
                            "Backup file is empty — nothing was restored."
                        // Round 29 Area A F3: the fail-closed
                        // version/app refusals carry their
                        // own honest wording — the generic
                        // line would hide the update prompt.
                        error.message ==
                            com.example.data.BackupCodec
                                .NEWER_BACKUP_MESSAGE ->
                            com.example.data.BackupCodec
                                .NEWER_BACKUP_MESSAGE
                        error.message ==
                            com.example.data.BackupCodec
                                .FOREIGN_BACKUP_MESSAGE ->
                            com.example.data.BackupCodec
                                .FOREIGN_BACKUP_MESSAGE
                        else -> "Invalid backup file."
                    }
                }
            )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainViewModel", "Backup restore failed", e)
                statusMessageFlow.value = if (personalRestoreSucceeded) {
                    "Restored your counts, but part of the backup could not be restored — try restoring again."
                } else {
                    "Invalid backup file."
                }
            } finally {
                releaseRestoreClaim()
            }
            // Round 4 Area A P3: sync runs even when the group half
            // threw — restored personal rows are pending either way.
            SyncWorker.enqueueWhenOnline(appContext)
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                triggerSync(silent = true)
            }
        }
        return true
    }

    fun refreshGlobalStats() {
        // Round 9 Area A P1: no named refresh job/listener may
        // start during account deletion — it escaped the
        // delete's cancel snapshot, re-attached listeners
        // mid-wipe, and its throttle stamp then suppressed the
        // post-failure restart refresh.
        if (deleteInFlight) return
        val cachedNow = GlobalStatsCache.getCached(appContext)
        if (cachedNow != null) {
            onGlobalStatsUpdated(cachedNow)
        }
        // Fix 245 (2 Dec 2026): the live stats/global listener used to
        // attach ONLY when no value existed yet — but the flow starts from
        // the warm cache, so on every normal start no listener attached
        // and Home only refreshed on the 30-min fetch cycle. Combined
        // with the hourly server aggregate, "Updated 1h ago" was the
        // normal state. Attach always (no-op when already attached) so
        // the total lands within seconds of the server write.
        attachGlobalStatsListenerIfNeeded()
        // S-P2-5 (SM-C3): skip a refresh started less than 2s ago, mirroring
        // refreshAnnouncementHistory's existing 2s window. The cache read and
        // listener attach above still run every time.
        val refreshNow = System.currentTimeMillis()
        if (globalStatsRefreshJob?.isActive == true || refreshNow - lastGlobalStatsRefreshMillis < 2_000L) return
        lastGlobalStatsRefreshMillis = refreshNow
        globalStatsRefreshJob = viewModelScope.launch {
          try {
            val currentCached = GlobalStatsCache.getCached(appContext)
            if (currentCached != null) {
                onGlobalStatsUpdated(currentCached)
            }
            val fetchSeq = claimGlobalStatsFetchSeq()
            val online = NetworkMonitor.isCurrentlyOnline(appContext) ||
                NetworkMonitor.hasNetworkConnection(appContext)
            val forceWhenEmpty = currentCached == null
            when (
                val outcome = repository.loadGlobalStatsDetailed(
                    context = appContext,
                    isOnline = online,
                    forceWhenEmpty = forceWhenEmpty
                )
            ) {
                is DuroodRepository.GlobalStatsLoadOutcome.Loaded -> {
                    // P3-6: a cache-source load must not stop
                    // recovery / detach the listener — the server
                    // snapshot is still owed (apply handles it).
                    applyGlobalStatsLoaded(
                        outcome.stats, outcome.fromServer, fetchSeq
                    )
                }

                is DuroodRepository.GlobalStatsLoadOutcome.ConfirmedMissing -> {
                    Log.w(
                        DuroodRepository.GLOBAL_STATS_LOG_TAG,
                        "refreshGlobalStats outcome=ConfirmedMissing on primary DB"
                    )
                    applyGlobalStatsMissing(fetchSeq)
                }

                is DuroodRepository.GlobalStatsLoadOutcome.TransientUnavailable -> {
                    if (outcome.fallbackCached != null) {
                        // P3-6: show the cache, keep recovery and
                        // the listener alive for the server copy.
                        onGlobalStatsUpdated(outcome.fallbackCached)
                    } else if (globalStatsFlow.value == null) {
                        Log.w(
                            DuroodRepository.GLOBAL_STATS_LOG_TAG,
                            "refreshGlobalStats outcome=TransientUnavailable(reason=${outcome.failureReason}); starting recovery"
                        )
                        startGlobalStatsBootstrapRecovery()
                    }
                }
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Log.w("MainViewModel", "Global stats refresh failed", e)
          }
        }
    }

    private fun onGlobalStatsUpdated(stats: GlobalCounterStats) {
        applyGlobalStatsLoaded(stats, fromServer = false, fetchSeq = null)
    }

    /**
     * Round 16 Area A P3-2: serialized monotonic apply.
     * [fetchSeq] is the fetch-start sequence (null =
     * listener event, freshest by definition when
     * [fromServer]). A server outcome older than the
     * last applied server outcome is discarded whole —
     * no flow write, no confirmed flag, no recovery
     * stop. Cache-source copies only monotonic-check
     * against the flow (Round 14 P3-4). Returns false
     * when discarded as stale.
     */
    private fun applyGlobalStatsLoaded(
        stats: GlobalCounterStats,
        fromServer: Boolean,
        fetchSeq: Long?
    ): Boolean {
        var flowUpdated = false
        synchronized(globalStatsOutcomeLock) {
            if (fromServer) {
                val seq = fetchSeq ?: ++globalStatsNextSeq
                if (seq < globalStatsAppliedServerSeq) {
                    return false
                }
                globalStatsAppliedServerSeq = seq
                globalStatsServerConfirmed = true
            }
            if (GlobalStatsCache.shouldAcceptStats(
                    globalStatsFlow.value, stats
                )
            ) {
                globalStatsFlow.value = stats
                flowUpdated = true
            }
        }
        if (fromServer) {
            stopGlobalStatsBootstrapRecovery()
        }
        if (flowUpdated &&
            MilestoneAnnouncementManager
                .getEligibleMilestoneCandidates(
                    context = appContext,
                    userId = currentUserId,
                    globalStats = stats
                ).isNotEmpty()
        ) {
            refreshAnnouncements()
        }
        return true
    }

    /** Round 16 Area A P3-2: see applyGlobalStatsLoaded. */
    private fun applyGlobalStatsMissing(fetchSeq: Long?): Boolean {
        synchronized(globalStatsOutcomeLock) {
            val seq = fetchSeq ?: ++globalStatsNextSeq
            if (seq < globalStatsAppliedServerSeq) {
                return false
            }
            globalStatsAppliedServerSeq = seq
            globalStatsFlow.value = null
            globalStatsServerConfirmed = true
        }
        stopGlobalStatsBootstrapRecovery()
        return true
    }

    internal fun attachGlobalStatsListenerIfNeeded(
        attachObserver: (
            onStatsLoaded: (GlobalCounterStats, Boolean) -> Unit,
            onConfirmedMissing: () -> Unit,
            onError: (Exception) -> Unit
        ) -> (() -> Unit)? = { onLoaded, onMissing, onErr ->
            repository.observeGlobalStatsOnce(
                context = appContext,
                onStatsLoaded = onLoaded,
                onConfirmedMissing = onMissing,
                onError = onErr
            )
        }
    ): Boolean {
        if (deleteInFlight) return false
        if (globalStatsListenerRemover != null) return true
        // P3-5: capture this attach's identity for its error
        // callback (set before attaching, so even a
        // synchronous error carries it).
        val myListenerGeneration = ++globalStatsListenerGeneration
        val remover = attachObserver(
            { stats, fromServer ->
                if (!deleteInFlight) {
                    // P3-6: Firestore delivers the cached snapshot
                    // first — stopping recovery there removed the
                    // listener before the server snapshot arrived
                    // (apply stops recovery only fromServer).
                    applyGlobalStatsLoaded(
                        stats, fromServer, fetchSeq = null
                    )
                }
            },
            {
                if (!deleteInFlight) {
                    applyGlobalStatsMissing(fetchSeq = null)
                }
            },
            { error ->
                handleGlobalStatsListenerError(
                    error, myListenerGeneration
                )
            }
        )
        return if (remover != null) {
            globalStatsListenerRemover = remover
            true
        } else {
            false
        }
    }

    internal fun handleGlobalStatsListenerError(
        error: Exception,
        listenerGeneration: Long = globalStatsListenerGeneration
    ) {
        Log.w(
            DuroodRepository.GLOBAL_STATS_LOG_TAG,
            "Global stats snapshot listener error: ${error::class.java.simpleName}: ${error.message}"
        )
        viewModelScope.launch {
            // P3-5: only the CURRENT listener's error removes
            // it. A stale error landing after a re-attach used
            // to invoke the newer listener's remover and kill
            // live updates until the next recovery cycle.
            if (listenerGeneration != globalStatsListenerGeneration) {
                return@launch
            }
            globalStatsListenerRemover?.invoke()
            globalStatsListenerRemover = null
            if (!deleteInFlight && !globalStatsServerConfirmed) {
                startGlobalStatsBootstrapRecovery(attachImmediately = false)
            }
        }
    }

    internal fun startGlobalStatsBootstrapRecovery(attachImmediately: Boolean = true) {
        if (deleteInFlight) return
        if (attachImmediately) {
            attachGlobalStatsListenerIfNeeded()
        }
        if (globalStatsRetryJob?.isActive == true) return
        globalStatsRetryJob = viewModelScope.launch {
            val delays = longArrayOf(1_200L, 2_500L, 5_000L, 10_000L)
            for (waitMs in delays) {
                delay(waitMs)
                if (deleteInFlight) return@launch
                if (globalStatsServerConfirmed) {
                    stopGlobalStatsBootstrapRecovery()
                    break
                }
                attachGlobalStatsListenerIfNeeded()
                val online = NetworkMonitor.isCurrentlyOnline(appContext) ||
                    NetworkMonitor.hasNetworkConnection(appContext)
                val fetchSeq = claimGlobalStatsFetchSeq()
                when (
                    val outcome = repository.loadGlobalStatsDetailed(
                        context = appContext,
                        isOnline = online,
                        forceWhenEmpty = true
                    )
                ) {
                    is DuroodRepository.GlobalStatsLoadOutcome.Loaded -> {
                        val applied = applyGlobalStatsLoaded(
                            outcome.stats, outcome.fromServer,
                            fetchSeq
                        )
                        if (applied && outcome.fromServer) {
                            break
                        }
                        // Cache-source / stale load: keep
                        // recovering (stale means a newer
                        // server outcome already landed; the
                        // loop head then breaks on confirmed).
                    }

                    is DuroodRepository.GlobalStatsLoadOutcome.ConfirmedMissing -> {
                        Log.w(
                            DuroodRepository.GLOBAL_STATS_LOG_TAG,
                            "Bootstrap retry outcome=ConfirmedMissing on primary DB"
                        )
                        if (applyGlobalStatsMissing(fetchSeq)) {
                            break
                        }
                    }

                    is DuroodRepository.GlobalStatsLoadOutcome.TransientUnavailable -> {
                        Log.w(
                            DuroodRepository.GLOBAL_STATS_LOG_TAG,
                            "Bootstrap retry outcome=TransientUnavailable(reason=${outcome.failureReason}, listenerAttached=${globalStatsListenerRemover != null})"
                        )
                    }
                }
            }
            if (!deleteInFlight && !globalStatsServerConfirmed) {
                attachGlobalStatsListenerIfNeeded()
            }
        }
    }

    private fun stopGlobalStatsBootstrapRecovery() {
        globalStatsRetryJob?.cancel()
        globalStatsRetryJob = null
        globalStatsListenerRemover?.invoke()
        globalStatsListenerRemover = null
    }

    fun scheduleOrPublishAnnouncement(
        item: AnnouncementItem,
        onComplete: ((Boolean, String) -> Unit)? = null
    ) {
        launchTracked(
            onRejected = {
                onComplete?.invoke(
                    false,
                    "Account deletion in progress — please wait."
                )
            },
            onAborted = {
                onComplete?.invoke(false, "Something went wrong. Please try again.")
            }
        ) {
            val now = System.currentTimeMillis()
            val result = repository.scheduleOrPublishAnnouncement(
                context = appContext,
                item = item,
                nowMillis = now
            )
            result.fold(
                onSuccess = { saved ->
                    val isFuture = saved.isScheduledForFuture(now)
                    val message = if (!saved.cloudPublished) {
                        "Saved on this phone — will send when online"
                    } else if (isFuture) {
                        "Announcement scheduled"
                    } else {
                        // Fix R5-A-P3-4 (Round 5): "Send Now" used to
                        // report "Announcement scheduled" — it was sent,
                        // not scheduled.
                        "Announcement sent"
                    }
                    statusMessageFlow.value = message
                    refreshPendingAnnouncementCount()
                    // Fix (Round 11 C-NEW-5): an edit keeps local
                    // updatedAtMillis = 0 (buildAnnouncementItemFromForm
                    // never stamps it), and dispatchedEntryMatches treats
                    // version 0 as "any entry blocks" — so the owner's own
                    // phone would not locally re-dispatch the edit until
                    // the FCM re-push (≤5 min) or a cloud fetch refreshed
                    // the stored copy. After a successful publish, stamp
                    // the stored copy with a provisional local version and
                    // re-run the dispatcher — but only when the stored copy
                    // still carries version 0 AND a dispatched entry exists
                    // that would actually block it (a fresh create, or an
                    // edit of a never-dispatched item, needs no stamp and
                    // dispatches normally). The stamp is local-only:
                    // toFirestoreMap stamps updatedAt from the server, so
                    // it can never leak back to the cloud doc; the next
                    // cloud fetch replaces the copy with the real server
                    // version (syncScheduleStoreWithCloud) and re-marks the
                    // dispatch at that version, so a later FCM re-push of
                    // the same version stays blocked.
                    val storedNow = AnnouncementScheduleStore.getAnnouncementById(appContext, saved.id)
                    if (saved.cloudPublished && storedNow != null &&
                        storedNow.updatedAtMillis == 0L &&
                        AnnouncementScheduleStore.wasPushDispatched(appContext, saved.id, 0L)
                    ) {
                        // Round 4 Area C (P1): stamp the STORED copy,
                        // version-checked — stamping the publish
                        // snapshot overwrote a concurrent edit/pause
                        // (and resurrected a concurrent delete).
                        val stamped = storedNow.copy(
                            updatedAtMillis = System.currentTimeMillis()
                        )
                        val applied = AnnouncementScheduleStore
                            .saveAnnouncementIfStoreUnchanged(appContext, storedNow, stamped)
                        if (applied == stamped) {
                            AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(
                                context = appContext,
                                item = stamped,
                                nowMillis = System.currentTimeMillis()
                            )
                        }
                    }
                    // Round 10 Area C (P2-2): the edit landed —
                    // any Scheduled refresh already in flight
                    // holds a pre-edit snapshot and must re-fetch.
                    scheduledMutationGeneration.incrementAndGet()
                    // Fix R5-A-P2-1 (Round 5): an edit can move an item
                    // into or out of the future window — refresh the
                    // Scheduled list so it never shows a stale entry.
                    refreshScheduledAnnouncements()
                    if (!isFuture && saved.cloudPublished) {
                        refreshAnnouncements()
                    }
                    onComplete?.invoke(true, message)
                },
                onFailure = { err ->
                    // A-P3-3: the write failed but the item is saved locally
                    // and the 5-minute retry loop will publish it — say that,
                    // not just the raw error, or the owner thinks it is lost.
                    Log.i(
                        DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                        "schedule failed (saved locally, will retry): ${err.message}"
                    )
                    val msg = "Saved on this phone — cloud send failed, will retry when online"
                    statusMessageFlow.value = msg
                    // Round 10 Area C (P2-2): the screen no longer
                    // refreshes concurrently, so refresh here —
                    // the locally saved pending edit belongs in
                    // the Scheduled list (mergeLocalUnpublishedFuture).
                    scheduledMutationGeneration.incrementAndGet()
                    refreshScheduledAnnouncements()
                    onComplete?.invoke(false, msg)
                }
            )
        }
    }

    // Fix 128 (Round 8 A-P3-2/A-P3-3): cancel a posted tray notification
    // when the owner deletes an announcement or a refresh finds it
    // paused — otherwise the tray copy stays tappable. Round 16
    // Area C (P3-14): the shared tag+legacy helper.
    private fun cancelTrayNotification(announcementId: String) {
        AnnouncementNotificationHelper.cancelTrayNotification(
            appContext, announcementId
        )
    }

    // Round 9 Area C (P2-2): the stored copy is another
    // account's preserved pending work — this account's tap /
    // refresh must neither show it nor destroy it. It stays
    // for its owner (whose retry meets the cloud state).
    private fun isOtherAccountPendingCopy(announcementId: String): Boolean {
        val stored = AnnouncementScheduleStore
            .getAnnouncementById(appContext, announcementId) ?: return false
        if (!stored.isPendingWork) return false
        val owner = AnnouncementScheduleStore.pendingOwnerOf(
            stored, AnnouncementScheduleStore.pendingOwnerUserId(appContext)
        )
        return owner != null && owner != currentUserId
    }

    fun deleteAnnouncement(
        item: AnnouncementItem,
        onComplete: ((Boolean, String) -> Unit)? = null
    ) {
        if (item.id.isBlank() || MilestoneAnnouncementManager.isMilestoneAnnouncementId(item.id)) {
            onComplete?.invoke(false, "Milestone announcements cannot be deleted.")
            return
        }
        launchTracked(
            onRejected = {
                onComplete?.invoke(
                    false,
                    "Account deletion in progress — please wait."
                )
            },
            onAborted = {
                onComplete?.invoke(false, "Something went wrong. Please try again.")
            }
        ) {
            val result = repository.deleteAnnouncement(item.id)
            result.fold(
                onSuccess = {
                    // Round 10 Area C (P2-2): the delete landed —
                    // invalidate in-flight refreshes holding a
                    // pre-delete snapshot (Scheduled generation +
                    // the Home refresh token), so neither can
                    // re-list or re-arm the deleted announcement.
                    scheduledMutationGeneration.incrementAndGet()
                    announcementRefreshToken.incrementAndGet()
                    // Fix R5-A-P3-2 (Round 5): the delete landed — drop
                    // any pending-delete record from an earlier failure.
                    AnnouncementScheduleStore.removePendingDelete(appContext, item.id)
                    AnnouncementHistoryStore.removeAnnouncementById(
                        context = appContext,
                        userId = currentUserId,
                        announcementId = item.id
                    )
                    // Round 1 P2-3: also drop the local schedule + alarm, or a
                    // deleted future announcement still pops up / pushes on
                    // this phone until its window expires.
                    AnnouncementScheduledDispatcher.cancelScheduledAnnouncement(
                        appContext, item.id
                    )
                    // Fix 128 (Round 8 A-P3-2): the owner's own tray copy
                    // stayed until the poller's delete push (~2 min) —
                    // cancel it at once, like the push path does.
                    cancelTrayNotification(item.id)
                    latestCloudAnnouncementsForHistory = latestCloudAnnouncementsForHistory
                        ?.filterNot { it.id == item.id }
                    // Fix R5-A-P2-1 (Round 5): a cancelled future
                    // announcement leaves the Scheduled list at once.
                    scheduledAnnouncementsFlow.value = scheduledAnnouncementsFlow.value
                        .filterNot { it.id == item.id }
                    lastHistoryCloudFetchMillis = 0L
                    if (activeAnnouncementFlow.value?.id == item.id) {
                        isCurrentAnnouncementShownRecorded = false
                        isDirectAnnouncementFlow.value = false
                        activeAnnouncementFlow.value = null
                    }
                    refreshAnnouncementHistory()
                    refreshPendingAnnouncementCount()
                    val message = "Announcement deleted"
                    statusMessageFlow.value = message
                    onComplete?.invoke(true, message)
                },
                onFailure = { err ->
                    // Fix R5-A-P3-2 (Round 5): the delete failed — queue
                    // it so the retry loop replays the tombstone write
                    // instead of silently leaving the announcement live.
                    // Round 8 Area C (P2): stamp the queued
                    // delete with its owner for the replay
                    // partition.
                    AnnouncementScheduleStore.addPendingDelete(
                        appContext, item.id, currentUserId
                    )
                    val msg = err.localizedMessage ?: "Failed to delete announcement."
                    statusMessageFlow.value = msg
                    onComplete?.invoke(false, msg)
                }
            )
        }
    }

    internal suspend fun resolveCurrentAudienceContext(
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): AnnouncementAudienceContext {
        val todayKey = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate().toString()
        val profile = runCatching { repository.getProfileOnce(currentUserId) }.getOrNull()
        // S-P2-5 (SM-C3): reuse the already-warm historyAllDaysFlow (Eagerly,
        // fix 31) instead of re-reading the whole unbounded day list from
        // Room on every announcement refresh. Fall back to the query only
        // while the flow has not emitted yet (value still empty but the DB
        // may hold rows).
        val cachedDays = historyAllDaysFlow.value
        val allDays = if (cachedDays.isNotEmpty()) cachedDays
            else runCatching { repository.observeAllDays(currentUserId).first() }.getOrDefault(emptyList())
        val todayCount = allDays.firstOrNull { it.dateKey == todayKey }?.count
            ?: runCatching { repository.getDayCountOnce(currentUserId, todayKey) }.getOrDefault(0L)
        val dailyTarget = boundedDisplayDailyTarget(
            profile?.dailyTarget
                ?: DuroodRepository.DEFAULT_DAILY_TARGET
        )

        // Round 15 Area C (P3-6): PAST days only. A future-dated
        // count (clock moved back, restored backup) is not
        // activity yet — dateKey != todayKey let it stamp
        // lastActive in the future, so the inactive-days
        // audience could never match until that date passed.
        // Same rule in the dispatcher resolver + its DAO queries.
        // Round 16 Area C (P3-7): malformed dateKeys are
        // skipped, not string-compared into "past days" with
        // an uncapped updatedAt (see isValidAudienceDateKey).
        val activePastDays = allDays.filter {
            it.count > 0L && it.dateKey < todayKey &&
                isValidAudienceDateKey(it.dateKey, todayKey)
        }
        val latestActiveDay = allDays
            .filter {
                it.count > 0L &&
                    isValidAudienceDateKey(it.dateKey, todayKey)
            }
            .maxByOrNull { it.dateKey }
        val latestPastDayMillis = activePastDays.mapNotNull { day ->
            // Fix R2-S-P3-1 (Round 2): cap the updatedAt
            // contribution at this day's end — see
            // cappedPastDayActivityMillis.
            cappedPastDayActivityMillis(day.dateKey, day.updatedAtMillis, zoneId)
        }.maxOrNull() ?: 0L

        val cachedAudience = AnnouncementFrequencyStore.readCachedAudienceContext(appContext, currentUserId)

        // Fix 70: last-active comes ONLY from counted days (same as the
        // dispatcher resolver) — app opens do not refresh it.
        val resolvedLastActiveMillis = when {
            todayCount > 0L -> nowMillis
            latestPastDayMillis > 0L -> latestPastDayMillis
            // A cached stamp from the future (written before the
            // past-only rule, or the clock moved back) is not
            // evidence of activity either.
            cachedAudience != null &&
                cachedAudience.lastActiveAtMillis in 1L..nowMillis ->
                cachedAudience.lastActiveAtMillis
            else -> 0L
        }

        return AnnouncementAudienceContext(
            todayCount = todayCount,
            dailyTarget = dailyTarget,
            lastActiveAtMillis = resolvedLastActiveMillis,
            latestActiveDateKey = latestActiveDay?.dateKey
                ?: cachedAudience?.latestActiveDateKey
                    ?.takeIf { isValidAudienceDateKey(it, todayKey) }
        ).also {
            AnnouncementFrequencyStore.cacheAudienceContext(appContext, currentUserId, it)
        }
    }

    // Round 1 P2-4: re-read how many announcements are still waiting for
    // their cloud write, so the Settings indicator stays true while the app
    // is open. Cheap local-store read; safe to call after every retry.
    private fun refreshPendingAnnouncementCount() {
        if (deleteInFlight) return
        viewModelScope.launch {
            pendingAnnouncementCountFlow.value = runCatching {
                repository.countPendingAnnouncementCloudWrites(appContext)
            }.getOrDefault(0)
        }
    }

    fun refreshAnnouncements() {
        // Round 9 Area A P1: no named refresh job/listener may
        // start during account deletion — it escaped the
        // delete's cancel snapshot, re-attached listeners
        // mid-wipe, and its throttle stamp then suppressed the
        // post-failure restart refresh.
        if (deleteInFlight) return
        if (isDirectAnnouncementFlow.value) return
        // S-P2-5 (SM-C3): same 2s recency throttle as refreshGlobalStats —
        // the entry triggers (ON_RESUME, Home Unit effect, isOnline,
        // canPresentPopups) each call this, and without it announcements
        // were re-fetched 3–4x per Home entry.
        val refreshNow = System.currentTimeMillis()
        if (announcementRefreshJob?.isActive == true || refreshNow - lastAnnouncementRefreshMillis < 2_000L) return
        lastAnnouncementRefreshMillis = refreshNow
        announcementRefreshJob = viewModelScope.launch {
            try {
                performAnnouncementRefresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainViewModel", "Announcement refresh failed", e)
            }
        }
    }

    private fun applyMergedAnnouncementHistory(
        cloudAnnouncements: List<AnnouncementItem>? = latestCloudAnnouncementsForHistory
    ) {
        // Fix 117 (Round 6 A-P3-2): NO expiry pruning — Messages History is
        // a full archive (owner, 26 Nov 2026). Pruning deleted every
        // expired entry, so history never went back more than ~7 days.
        // Fix 128 (Round 8 A-P3-3): REVERSED for expired entries by the
        // owner's decision 13:21 PKT Nov 30 ("History se bhe delete ho
        // jaen rza") — the timer deletes from EVERYWHERE including
        // history, so mergeWithCloudAnnouncements now drops non-milestone
        // entries once their window has ended. Milestones (no timer) are
        // still kept forever.
        val localHistory = AnnouncementHistoryStore.getHistoryNewestFirst(
            appContext,
            currentUserId
        )
        val merged = AnnouncementHistoryStore.mergeWithCloudAnnouncements(
            localEntries = localHistory,
            cloudAnnouncements = cloudAnnouncements,
            tombstonedIds = AnnouncementHistoryStore.getTombstonedIds(appContext, currentUserId)
        )
        announcementHistoryFlow.value = merged
        // Fix 147 (Round 9 L4-P1-4): persist the pruned merge — the merge
        // used to live in memory only, so expired/deleted entries it
        // dropped came back on the next app start from the stale
        // persisted list. Saving the merged list makes the prune stick.
        AnnouncementHistoryStore.saveHistory(appContext, currentUserId, merged)
    }

    fun refreshAnnouncementHistory() {
        if (deleteInFlight) return
        val now = System.currentTimeMillis()
        if (!NetworkMonitor.isCurrentlyOnline(appContext)) {
            applyMergedAnnouncementHistory(cloudAnnouncements = null)
            return
        }
        // The merged view refreshes from the cached cloud list at once —
        // the local history entries recorded just now (shown/dismissed/
        // acted) appear immediately without a fetch.
        applyMergedAnnouncementHistory(cloudAnnouncements = latestCloudAnnouncementsForHistory)
        // Fix 322 Step 4 (9 Dec 2026, full A–Z audit): ONE shared fetch
        // per refresh cycle — this used to run its own
        // fetchActiveAnnouncementsDetailed, so every Home entry cost 2
        // full polls (4 queries), plus another fetch on every show /
        // dismiss / action. The popup refresh
        // (performAnnouncementRefresh) already updates
        // latestCloudAnnouncementsForHistory, the Scheduled list, the
        // tombstone purge AND the merged history when it lands, so this
        // only triggers it when the cache is stale. Its own 2 s
        // throttle + in-flight guard coalesce the Home-entry triggers.
        if (now - lastHistoryCloudFetchMillis < 2_000L) return
        refreshAnnouncements()
    }

    // Fix (Round 11 C-NEW-3): the Scheduled screen showed only cloud
    // future items — an offline-created future announcement lives only in
    // AnnouncementScheduleStore (cloudPublished=false, or an offline edit
    // with needsRepush=true) until the retry loop publishes it, so the
    // owner saw "No scheduled announcements" and could not edit/cancel it.
    // Merge those local unpublished future items in, with the same future
    // filter as the cloud parser (start in the future, sane window); the
    // cloud copy wins on an id clash. The items carry
    // cloudPublished=false / needsRepush=true, which is the unsent flag.
    // Cloud order is kept; local items are appended in start order.
    private fun mergeLocalUnpublishedFuture(
        cloudFuture: List<AnnouncementItem>,
        nowMillis: Long = System.currentTimeMillis()
    ): List<AnnouncementItem> {
        // Round 18 Area C (P3-6): dedup by id — duplicate
        // cloud rows (or duplicate local rows from a
        // corrupted store) crashed the Scheduled
        // LazyColumn, which keys by id.
        val distinctCloud = cloudFuture.distinctBy { it.id }
        val cloudIds = distinctCloud.map { it.id }.toSet()
        // Round 8 Area C (P2): only THIS account's pending future
        // items merge in — another account's preserved unpublished
        // announcement was listed (and editable/deletable) here.
        val legacyPendingOwner =
            AnnouncementScheduleStore.pendingOwnerUserId(appContext)
        val localUnpublished = AnnouncementScheduleStore.getAllAnnouncements(appContext)
            .filter { item ->
                item.id !in cloudIds &&
                    item.isPendingWork &&
                    AnnouncementScheduleStore.pendingOwnerOf(item, legacyPendingOwner)
                        .let { it == null || it == currentUserId } &&
                    item.effectiveStartAtMillis > nowMillis &&
                    item.endAtMillis >= item.effectiveStartAtMillis
            }
            .distinctBy { it.id }
            .sortedBy { it.effectiveStartAtMillis }
        if (localUnpublished.isEmpty()) return distinctCloud
        return distinctCloud + localUnpublished
    }

    // Round 10 Area C (P2-2): drop future items a local delete
    // tombstone blocks — a fetch snapshot taken before the delete
    // still lists them, and neither the Scheduled list nor the
    // alarm arming may resurrect them. Version-aware, like the
    // dispatcher/FCM paths.
    private fun filterTombstonedFuture(
        futureItems: List<AnnouncementItem>
    ): List<AnnouncementItem> {
        if (futureItems.isEmpty()) return futureItems
        val tombstoneEntries =
            AnnouncementHistoryStore.getTombstonedIds(appContext, currentUserId)
        if (tombstoneEntries.isEmpty()) return futureItems
        return futureItems.filterNot { item ->
            AnnouncementHistoryStore.isTombstoneBlocking(
                tombstoneEntries, item.id, item.updatedAtMillis
            )
        }
    }

    // Fix R5-A-P2-1 (Round 5): fresh fetch for the owner "Scheduled"
    // screen — the Home/history refresh may be stale by the time the
    // owner opens it. A transient error leaves the last list in place.
    fun refreshScheduledAnnouncements() {
        launchTracked {
            // Round 10 Area C (P2-2): serialize against owner
            // delete/edit. If a mutation lands while this fetch is
            // in flight, the snapshot predates it — re-fetch
            // (bounded) instead of applying it. The tombstone
            // filter below is the second line for a snapshot the
            // server itself served stale.
            var attempts = 0
            var exhaustedByMutation = false
            while (attempts < 3) {
                attempts++
                val generationAtFetchStart = scheduledMutationGeneration.get()
                val fetchResult = runCatching {
                    repository.fetchActiveAnnouncementsDetailed(nowMillis = System.currentTimeMillis())
                }.getOrNull() ?: return@launchTracked
                if (scheduledMutationGeneration.get() != generationAtFetchStart) {
                    // Round 11 Area C (P3-3): remember WHY the
                    // bound was hit (see the re-queue below).
                    exhaustedByMutation = attempts >= 3
                    continue
                }
                exhaustedByMutation = false
                if (!fetchResult.hadTransientError) {
                    // Round 10 Area C (P2-2): tombstoned docs in
                    // this batch purge the local copy + alarm —
                    // this refresh used to ignore deletedIds, so
                    // a deleted future announcement stayed armed
                    // until a Home refresh happened to run.
                    for (deletedId in fetchResult.deletedIds) {
                        AnnouncementHistoryStore.removeAnnouncementById(
                            context = appContext,
                            userId = currentUserId,
                            announcementId = deletedId
                        )
                        if (!isOtherAccountPendingCopy(deletedId)) {
                            AnnouncementScheduledDispatcher
                                .cancelScheduledAnnouncement(appContext, deletedId)
                        }
                    }
                    val liveFuture = filterTombstonedFuture(fetchResult.futureItems)
                        .filterNot { it.id in fetchResult.deletedIds }
                    scheduledAnnouncementsFlow.value =
                        mergeLocalUnpublishedFuture(liveFuture)
                    // Round 8 Area C (P2): arm future cloud items too
                    // (re-login after the sign-out clear removed them).
                    AnnouncementScheduledDispatcher.armFutureCloudAnnouncements(
                        appContext, liveFuture
                    )
                }
                break
            }
            // Round 11 Area C (P3-3): all 3 attempts raced an
            // owner mutation, so no snapshot was ever applied and
            // the Scheduled list stayed stale until some unrelated
            // trigger refreshed it. Re-queue ONE more refresh
            // after a short pause (mutations have settled by
            // then); it is itself bounded the same way, and a
            // delete in flight still blocks it at entry.
            if (exhaustedByMutation && !deleteInFlight) {
                delay(500L)
                if (!deleteInFlight) refreshScheduledAnnouncements()
            }
        }
    }

    // Fix 119 (Round 7 A-P2-3): the schedule store is the alarm's only
    // source of truth, but nothing ever synced cloud state into it — a
    // phone that missed the retract/edit push kept firing the stale local
    // copy. On every successful cloud fetch, sync the STORED copies:
    // paused items leave (alarm cancelled), edited items are replaced
    // with the cloud copy (pending local edits preserved by
    // saveAnnouncement). New DUE cloud items are NOT added here —
    // they arrive via FCM, and the delivery path must not change.
    // Round 8 Area C (P2): future cloud items ARE armed here —
    // after a sign-out/switch clear removed them, no FCM re-push
    // is coming (the poller already marked them sent), so the
    // fetch after re-login is the only path back to an alarm.
    // Alarms are re-armed only when something actually changed.
    private fun syncScheduleStoreWithCloud(
        cloudItems: List<com.example.announcements.AnnouncementItem>,
        nowMillis: Long,
        futureItems: List<com.example.announcements.AnnouncementItem> = emptyList()
    ) {
        var scheduleStoreChanged = false
        for (cloudItem in cloudItems) {
            val stored = AnnouncementScheduleStore.getAnnouncementById(appContext, cloudItem.id)
                ?: continue
            if (!cloudItem.active) {
                // Round 3 Area C (P1): cloud pause preserves a
                // pending offline edit (alarm cancelled only).
                AnnouncementScheduledDispatcher.pauseScheduledAnnouncement(
                    appContext, cloudItem.id, cloudItem.updatedAtMillis
                )
                // Fix 128 (Round 8 A-P3-1): the direct removeAnnouncement
                // call below used to sit here — it ran AFTER the dispatcher
                // had already removed the stored copy, so its version
                // fallback found nothing and it CLEARED the dispatch flag
                // the dispatcher had just re-marked. The dispatcher's call
                // alone removes the store copy and re-marks the flag.
                // Fix 128 (Round 8 A-P3-3): the paused branch cancelled the
                // alarm and removed the store copy but never the tray copy.
                // Round 6 Area C (P2): except when a pending unpause
                // stamped newer than this cloud pause wins — its tray
                // copy is the live one.
                // Round 9 Area C (P2-3): includes the
                // production version-0 pending copy.
                val pendingUnpauseIsNewer = AnnouncementScheduleStore
                    .isPendingIntentNewerThanPause(stored, cloudItem.updatedAtMillis)
                if (!pendingUnpauseIsNewer) {
                    cancelTrayNotification(cloudItem.id)
                }
                scheduleStoreChanged = true
            } else if (!AnnouncementScheduleStore.sameAnnouncementContent(
                    stored, cloudItem
                ) || stored.updatedAtMillis != cloudItem.updatedAtMillis
            ) {
                // Round 15 Area C (P3-4): compare EVERY cloud
                // field, not the old subset (title/body/version/
                // window/active) — an edit touching only the
                // image, button, audience, caps, priority,
                // urgent or show-once flag never reached the
                // stored copy, so the alarm kept firing the stale
                // form. sameAnnouncementContent is the all-fields
                // compare (local-only pending flags/owner ignored,
                // so a pending edit alone triggers no re-save);
                // the version stamp is compared alongside it.
                // Fix 126 (Round 8 A-P2-2): the stored copy is replaced by
                // the versioned cloud copy — carry any recorded dispatch
                // forward to the cloud version, or the alarm/FCM path posts
                // the same version a SECOND time (the bare entry recorded
                // at local publish blocks only version-less checks).
                if (cloudItem.updatedAtMillis > 0L &&
                    AnnouncementScheduleStore.wasPushDispatched(appContext, cloudItem.id, 0L)
                ) {
                    AnnouncementScheduleStore.markPushDispatched(appContext, cloudItem.id, cloudItem.updatedAtMillis)
                }
                AnnouncementScheduleStore.saveAnnouncement(appContext, cloudItem, preservePendingLocalEdit = true)
                scheduleStoreChanged = true
            }
        }
        if (scheduleStoreChanged) {
            AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(appContext, nowMillis)
        }
        // Round 8 Area C (P2): future cloud arm after re-login
        // (see the function doc above).
        if (futureItems.isNotEmpty()) {
            AnnouncementScheduledDispatcher.armFutureCloudAnnouncements(
                appContext, futureItems, nowMillis
            )
        }
    }

    internal suspend fun performAnnouncementRefresh(
        nowMillis: Long = System.currentTimeMillis(),
        audienceContextOverride: AnnouncementAudienceContext? = null,
        fetchFn: suspend (Long) -> DuroodRepository.AnnouncementFetchResult = repository::fetchActiveAnnouncementsDetailed
    ) {
        if (deleteInFlight) return
        val refreshToken = announcementRefreshToken.incrementAndGet()
        if (isDirectAnnouncementFlow.value || refreshToken != announcementRefreshToken.get()) return

        val resolvedAudience = audienceContextOverride ?: resolveCurrentAudienceContext(nowMillis)
        if (refreshToken != announcementRefreshToken.get()) return

        val currentShown = activeAnnouncementFlow.value
        if (currentShown != null &&
            (nowMillis !in currentShown.effectiveStartAtMillis..currentShown.endAtMillis ||
                !AnnouncementFrequencyStore.isAudienceEligible(currentShown, resolvedAudience, nowMillis) ||
                AnnouncementFrequencyStore.hasActedOnVersion(appContext, currentUserId, currentShown))
        ) {
            isCurrentAnnouncementShownRecorded = false
            activeAnnouncementFlow.value = null
        }

        val fetchResult = fetchFn(nowMillis)
        if (isDirectAnnouncementFlow.value || refreshToken != announcementRefreshToken.get()) return

        // Round 9 Area C (P2-1): popup candidates partitioned
        // by owner — another account's preserved pending
        // announcement must not pop up here.
        val localActive = AnnouncementScheduleStore
            .getActiveAnnouncementsAtForUser(appContext, nowMillis, currentUserId)
        val milestoneCandidates = MilestoneAnnouncementManager.getEligibleMilestoneCandidates(
            context = appContext,
            userId = currentUserId,
            globalStats = globalStatsFlow.value,
            nowMillis = nowMillis
        )

        if (fetchResult.hadTransientError) {
            latestCloudAnnouncementsForHistory = null
            // Fix 117 (Round 6 A-P3-9): a transient error leaves the last
            // Scheduled list in place — the old code blanked the owner's
            // screen on a network blip.
            lastHistoryCloudFetchMillis = System.currentTimeMillis()
            applyMergedAnnouncementHistory(cloudAnnouncements = null)
            val fallbackCandidates = buildList {
                val seenIds = mutableSetOf<String>()
                localActive.forEach {
                    if (seenIds.add(it.id)) add(it)
                }
                milestoneCandidates.forEach {
                    if (seenIds.add(it.id)) add(it)
                }
            }
            // Round 15 Area C (P2-2): a transient fetch failure is
            // no evidence the OPEN popup died — it may be a
            // cloud-only item with no local copy, so the fallback
            // list is empty / ineligible and the old code cleared
            // (or replaced) the popup the user was reading on a
            // network blip. Protect it with the same
            // stillActiveShownCandidate rule the success path
            // uses: the shown copy itself is the candidate of
            // last resort (a fresher local copy in the fallback
            // still wins the match), and only a newer eligible
            // URGENT fallback preempts. The once-per-show guard
            // is left untouched while it stays up.
            val shownOnTransient = activeAnnouncementFlow.value
            val hasNewerUrgentFallback = fallbackCandidates.any { candidate ->
                candidate.isUrgent &&
                    shownOnTransient?.id != candidate.id &&
                    AnnouncementFrequencyStore.isEligibleToShow(
                        context = appContext,
                        userId = currentUserId,
                        announcement = candidate,
                        nowMillis = nowMillis,
                        audienceContext = resolvedAudience
                    )
            }
            val stillActiveOnTransient =
                AnnouncementFrequencyStore.stillActiveShownCandidate(
                    shown = shownOnTransient,
                    candidates = fallbackCandidates +
                        listOfNotNull(shownOnTransient),
                    nowMillis = nowMillis,
                    audienceContext = resolvedAudience,
                    hasNewerUrgentCandidate = hasNewerUrgentFallback,
                    hasActedOnVersion = { candidate ->
                        AnnouncementFrequencyStore.hasActedOnVersion(
                            appContext, currentUserId, candidate
                        )
                    }
                )
            if (stillActiveOnTransient != null) {
                activeAnnouncementFlow.value = stillActiveOnTransient
                Log.w(
                    DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                    "Home refresh Failed (hadTransientError=true); kept open announcement and scheduling retry"
                )
                startAnnouncementBootstrapRetry(refreshToken)
                return
            }
            if (fallbackCandidates.isEmpty()) {
                isCurrentAnnouncementShownRecorded = false
                activeAnnouncementFlow.value = null
                Log.w(
                    DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                    "Home refresh Failed (hadTransientError=true); cleared stale announcement and scheduling retry"
                )
                startAnnouncementBootstrapRetry(refreshToken)
                return
            }
            val eligibleLocal = AnnouncementFrequencyStore.selectNextEligibleAnnouncement(
                context = appContext,
                userId = currentUserId,
                candidates = fallbackCandidates,
                nowMillis = nowMillis,
                audienceContext = resolvedAudience
            )
            if (eligibleLocal != null) {
                isDirectAnnouncementFlow.value = false
                isCurrentAnnouncementShownRecorded = false
                activeAnnouncementFlow.value = eligibleLocal
            } else {
                isCurrentAnnouncementShownRecorded = false
                activeAnnouncementFlow.value = null
            }
            startAnnouncementBootstrapRetry(refreshToken)
            return
        }

        latestCloudAnnouncementsForHistory = fetchResult.items
        // Round 10 Area C (P2-2): never re-list a tombstoned
        // future item from a pre-delete snapshot.
        scheduledAnnouncementsFlow.value =
            mergeLocalUnpublishedFuture(filterTombstonedFuture(fetchResult.futureItems))
        lastHistoryCloudFetchMillis = System.currentTimeMillis()
        applyMergedAnnouncementHistory(cloudAnnouncements = fetchResult.items)

        // Fix 118 (Round 6 S6-P3-2): a pause also retracts a popup that is
        // already on screen, even on a phone that missed the retract push
        // (offline when paused). The cloud copy in this fetch carries the
        // current active flag; the shown item is the stale local copy.
        // Only clear when the cloud copy EXISTS and is paused — absence
        // alone must not clear (a parse miss is not a pause).
        val shownNow = activeAnnouncementFlow.value
        if (shownNow != null) {
            val cloudShown = fetchResult.items.firstOrNull { it.id == shownNow.id }
            if (cloudShown != null && !cloudShown.active) {
                isCurrentAnnouncementShownRecorded = false
                activeAnnouncementFlow.value = null
            }
        }

        // Fix 75 (Round 2): purge tombstoned ids from the local schedule
        // store here too — the history-refresh purge is a different path,
        // and a deleted announcement sitting in the local schedule could
        // otherwise still be picked as the Home popup (or dispatched by
        // its alarm before any history refresh runs).
        // Fix R3-A-P2-5 (Round 3): purge the local HISTORY store too, the
        // way the Fix-71 loop does — the merged view hid the deleted item,
        // but the entry stayed in the store and resurfaced offline.
        if (fetchResult.deletedIds.isNotEmpty()) {
            for (deletedId in fetchResult.deletedIds) {
                AnnouncementHistoryStore.removeAnnouncementById(
                    context = appContext,
                    userId = currentUserId,
                    announcementId = deletedId
                )
                // Round 9 Area C (P2-2): never destroy another
                // account's preserved pending copy here.
                if (!isOtherAccountPendingCopy(deletedId)) {
                    AnnouncementScheduledDispatcher
                        .cancelScheduledAnnouncement(appContext, deletedId)
                }
            }
            if (activeAnnouncementFlow.value?.id in fetchResult.deletedIds) {
                isCurrentAnnouncementShownRecorded = false
                activeAnnouncementFlow.value = null
            }
        }

        // Fix 119 (Round 7 A-P2-3): sync the schedule store with the
        // cloud fetch (see syncScheduleStoreWithCloud) — a phone that
        // missed the retract/edit push kept firing the stale local copy.
        syncScheduleStoreWithCloud(fetchResult.items, nowMillis, fetchResult.futureItems)

        val mergedCandidates = buildList {
            val seenIds = mutableSetOf<String>()
            val deletedIds = fetchResult.deletedIds.toSet()
            fetchResult.items.forEach {
                if (it.id !in deletedIds && seenIds.add(it.id)) add(it)
            }
            localActive.forEach {
                if (it.id !in deletedIds && seenIds.add(it.id)) add(it)
            }
            milestoneCandidates.forEach {
                if (seenIds.add(it.id)) add(it)
            }
        }

        // If a passive dialog is already visible and still active/eligible-to-stay-open on the server,
        // update its content in place unless a newly eligible urgent announcement should take priority.
        val hasNewerUrgentCandidate = mergedCandidates.any { candidate ->
            candidate.isUrgent &&
                activeAnnouncementFlow.value?.id != candidate.id &&
                AnnouncementFrequencyStore.isEligibleToShow(
                    context = appContext,
                    userId = currentUserId,
                    announcement = candidate,
                    nowMillis = nowMillis,
                    audienceContext = resolvedAudience
                )
        }
        // Round 6 Area C (P2): shared still-active rule (also used
        // by the bootstrap retry below) — a paused matched copy no
        // longer stays on screen either.
        val stillActiveCurrent = AnnouncementFrequencyStore.stillActiveShownCandidate(
            shown = activeAnnouncementFlow.value,
            candidates = mergedCandidates,
            nowMillis = nowMillis,
            audienceContext = resolvedAudience,
            hasNewerUrgentCandidate = hasNewerUrgentCandidate,
            hasActedOnVersion = { candidate ->
                AnnouncementFrequencyStore.hasActedOnVersion(appContext, currentUserId, candidate)
            }
        )
        if (stillActiveCurrent != null) {
            announcementRetryJob?.cancel()
            announcementRetryJob = null
            activeAnnouncementFlow.value = stillActiveCurrent
            return
        }

        val eligible = AnnouncementFrequencyStore.selectNextEligibleAnnouncement(
            context = appContext,
            userId = currentUserId,
            candidates = mergedCandidates,
            nowMillis = nowMillis,
            audienceContext = resolvedAudience
        )
        if (eligible != null) {
            announcementRetryJob?.cancel()
            announcementRetryJob = null
            isDirectAnnouncementFlow.value = false
            isCurrentAnnouncementShownRecorded = false
            activeAnnouncementFlow.value = eligible
            Log.i(
                DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                "Home refresh Loaded id=${eligible.id} priority=${eligible.priority} audience=${eligible.targetAudience.wireValue} hasButton=${eligible.hasActionButton}"
            )
        } else {
            isCurrentAnnouncementShownRecorded = false
            activeAnnouncementFlow.value = null
            Log.i(
                DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                "Home refresh Loaded empty/ineligible (serverCandidates=${fetchResult.items.size}, localCandidates=${localActive.size}, milestones=${milestoneCandidates.size})"
            )
        }
    }

    private fun startAnnouncementBootstrapRetry(expectedToken: Long) {
        if (deleteInFlight) return
        when (bootstrapRetryAction(
            jobActive = announcementRetryJob?.isActive == true,
            activeToken = announcementRetryToken,
            expectedToken = expectedToken
        )) {
            BootstrapRetryAction.KEEP -> return
            BootstrapRetryAction.REPLACE -> {
                // Stale-token job: it would only break out on
                // its token check — cancel it now so this
                // token's retry actually runs.
                announcementRetryJob?.cancel()
                announcementRetryJob = null
            }
            BootstrapRetryAction.START -> Unit
        }
        announcementRetryToken = expectedToken
        announcementRetryJob = viewModelScope.launch {
            val delays = longArrayOf(1_500L, 3_500L, 7_000L)
            for (waitMs in delays) {
                delay(waitMs)
                if (deleteInFlight) break
                if (isDirectAnnouncementFlow.value || expectedToken != announcementRefreshToken.get()) break
                val now = System.currentTimeMillis()
                val fetchResult = repository.fetchActiveAnnouncementsDetailed(nowMillis = now)
                if (isDirectAnnouncementFlow.value || expectedToken != announcementRefreshToken.get()) break
                val milestoneCandidates = MilestoneAnnouncementManager.getEligibleMilestoneCandidates(
                    context = appContext,
                    userId = currentUserId,
                    globalStats = globalStatsFlow.value,
                    nowMillis = now
                )
                if (fetchResult.hadTransientError) {
                    latestCloudAnnouncementsForHistory = null
                    lastHistoryCloudFetchMillis = System.currentTimeMillis()
                    applyMergedAnnouncementHistory(cloudAnnouncements = null)
                    val localActive = AnnouncementScheduleStore
                        .getActiveAnnouncementsAtForUser(appContext, now, currentUserId)
                    if (localActive.isEmpty() && milestoneCandidates.isEmpty()) {
                        // Round 15 Area C (P2-2): same protection
                        // as the Home refresh — a transient retry
                        // failure with no local fallback must not
                        // clear a still-active open popup.
                        val shownOnRetry = activeAnnouncementFlow.value
                        val retryAudience = if (shownOnRetry == null) {
                            null
                        } else try {
                            resolveCurrentAudienceContext(now)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        val stillActiveOnRetry =
                            AnnouncementFrequencyStore.stillActiveShownCandidate(
                                shown = shownOnRetry,
                                candidates = listOfNotNull(shownOnRetry),
                                nowMillis = now,
                                audienceContext = retryAudience,
                                hasNewerUrgentCandidate = false,
                                hasActedOnVersion = { candidate ->
                                    AnnouncementFrequencyStore.hasActedOnVersion(
                                        appContext, currentUserId, candidate
                                    )
                                }
                            )
                        if (stillActiveOnRetry == null) {
                            isCurrentAnnouncementShownRecorded = false
                            activeAnnouncementFlow.value = null
                        } else {
                            activeAnnouncementFlow.value = stillActiveOnRetry
                        }
                    }
                    Log.w(
                        DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                        "Bootstrap retry Failed (hadTransientError=true)"
                    )
                    continue
                }
                latestCloudAnnouncementsForHistory = fetchResult.items
                // Round 17 Area C (P3): the bootstrap retry is
                // the recovery path when the first refresh
                // failed — it updated history/popup but never
                // the Scheduled list, which stayed empty/stale
                // until the owner opened the Scheduled screen.
                // Same scheduled refresh as
                // performAnnouncementRefresh.
                scheduledAnnouncementsFlow.value =
                    mergeLocalUnpublishedFuture(
                        filterTombstonedFuture(fetchResult.futureItems)
                    )
                lastHistoryCloudFetchMillis = System.currentTimeMillis()
                applyMergedAnnouncementHistory(cloudAnnouncements = fetchResult.items)
                // Fix R3-A-P2-3 (Round 3): same tombstone purge as Fix 75
                // in performAnnouncementRefresh — the retry runs precisely
                // when the first fetch failed, and without this a deleted
                // announcement sitting in the local schedule comes back as
                // a popup candidate.
                if (fetchResult.deletedIds.isNotEmpty()) {
                    for (deletedId in fetchResult.deletedIds) {
                        AnnouncementHistoryStore.removeAnnouncementById(
                            context = appContext,
                            userId = currentUserId,
                            announcementId = deletedId
                        )
                        if (!isOtherAccountPendingCopy(deletedId)) {
                            AnnouncementScheduledDispatcher
                                .cancelScheduledAnnouncement(appContext, deletedId)
                        }
                    }
                    if (activeAnnouncementFlow.value?.id in fetchResult.deletedIds) {
                        isCurrentAnnouncementShownRecorded = false
                        activeAnnouncementFlow.value = null
                    }
                }
                // Fix 119 (Round 7 A-P2-3): same store sync as
                // performAnnouncementRefresh — the retry runs precisely
                // when the first fetch failed.
                syncScheduleStoreWithCloud(fetchResult.items, now, fetchResult.futureItems)
                val localActive = AnnouncementScheduleStore
                    .getActiveAnnouncementsAtForUser(appContext, now, currentUserId)
                val mergedCandidates = buildList {
                    val seenIds = mutableSetOf<String>()
                    val deletedIds = fetchResult.deletedIds.toSet()
                    fetchResult.items.forEach {
                        if (it.id !in deletedIds && seenIds.add(it.id)) add(it)
                    }
                    localActive.forEach {
                        if (it.id !in deletedIds && seenIds.add(it.id)) add(it)
                    }
                    milestoneCandidates.forEach {
                        if (seenIds.add(it.id)) add(it)
                    }
                }
                val resolvedAudience = resolveCurrentAudienceContext(now)
                if (expectedToken != announcementRefreshToken.get()) break
                // Round 6 Area C (P2): bootstrap still-active — the
                // retry used to go straight to selectNextEligible,
                // which returns null for the already-shown version
                // (frequency) or a different item, clearing/replacing
                // a popup still on screen. Same rule as the Home
                // refresh: keep the shown item while it is still
                // active; only a newer urgent candidate preempts.
                val hasNewerUrgentCandidate = mergedCandidates.any { candidate ->
                    candidate.isUrgent &&
                        activeAnnouncementFlow.value?.id != candidate.id &&
                        AnnouncementFrequencyStore.isEligibleToShow(
                            context = appContext,
                            userId = currentUserId,
                            announcement = candidate,
                            nowMillis = now,
                            audienceContext = resolvedAudience
                        )
                }
                val stillActiveCurrent = AnnouncementFrequencyStore.stillActiveShownCandidate(
                    shown = activeAnnouncementFlow.value,
                    candidates = mergedCandidates,
                    nowMillis = now,
                    audienceContext = resolvedAudience,
                    hasNewerUrgentCandidate = hasNewerUrgentCandidate,
                    hasActedOnVersion = { candidate ->
                        AnnouncementFrequencyStore.hasActedOnVersion(
                            appContext, currentUserId, candidate
                        )
                    }
                )
                if (stillActiveCurrent != null) {
                    activeAnnouncementFlow.value = stillActiveCurrent
                    break
                }
                val eligible = AnnouncementFrequencyStore.selectNextEligibleAnnouncement(
                    context = appContext,
                    userId = currentUserId,
                    candidates = mergedCandidates,
                    nowMillis = now,
                    audienceContext = resolvedAudience
                )
                if (eligible != null) {
                    isDirectAnnouncementFlow.value = false
                    isCurrentAnnouncementShownRecorded = false
                    activeAnnouncementFlow.value = eligible
                    Log.i(
                        DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                        "Bootstrap retry Loaded id=${eligible.id}"
                    )
                } else {
                    isCurrentAnnouncementShownRecorded = false
                    activeAnnouncementFlow.value = null
                }
                break
            }
        }
    }

    fun openAnnouncementFromNotification(request: AnnouncementLaunchRequest) {
        if (deleteInFlight) return
        val directToken = directAnnouncementToken.incrementAndGet()
        directAnnouncementJob?.cancel()
        pendingDirectAction = null
        directAnnouncementJob = viewModelScope.launch {
            announcementRetryJob?.cancel()
            announcementRetryJob = null
            announcementRefreshJob?.cancel()
            announcementRefreshJob = null

            // A-P3: a fresh tap is a new show cycle — reset the once-per-show
            // guard so this tap records exactly once (see
            // recordDisplayedDirectAnnouncement).
            isCurrentAnnouncementShownRecorded = false
            isDirectAnnouncementLiveConfirmed = false

            // Round 2 Area C: resolve the audience BEFORE any popup —
            // the tap path never checked targeting, so a targeted
            // announcement popped up for anyone who tapped its tray
            // notification (or a stale one after they left the
            // audience). Resolution failure leaves the context null:
            // ALL still shows, targeted fails closed.
            val directAudienceContext = runCatching {
                AnnouncementScheduledDispatcher.resolveAudienceContextFromDatabase(
                    context = appContext,
                    userIdOverride = currentUserId
                ).second
            }.getOrNull()
            if (directToken != directAnnouncementToken.get()) return@launch
            fun refusalFor(item: AnnouncementItem) =
                AnnouncementFrequencyStore.directTapRefusal(
                    announcement = item,
                    hasShownVersion = AnnouncementFrequencyStore.hasShownVersion(
                        appContext, currentUserId, item
                    ),
                    audienceContext = directAudienceContext
                )
            // Round 2 Area C: a refused tap only tombstones a
            // genuinely expired item. Paused / future / already-shown
            // / wrong-audience keep their stored copy (refreshed from
            // the cloud copy) and their history entry — all four can
            // become showable again, and already-shown belongs in
            // Messages History.
            fun handleDirectTapRefusal(
                item: AnnouncementItem,
                refusal: AnnouncementFrequencyStore.DirectTapRefusal
            ) {
                if (activeAnnouncementFlow.value?.id == request.announcementId) {
                    isDirectAnnouncementFlow.value = false
                    activeAnnouncementFlow.value = null
                }
                // Round 9 Area C (P2-2): another account's
                // preserved pending copy is not this tap's to
                // tombstone, overwrite or re-arm — only the
                // popup/queue cleanup below applies.
                val otherAccountPending =
                    isOtherAccountPendingCopy(request.announcementId)
                // Round 3 Area C: a milestone is never tombstoned
                // by a tap refusal — its history entry is permanent
                // and completion is tracked separately.
                if (AnnouncementFrequencyStore.directTapShouldTombstone(refusal) &&
                    !MilestoneAnnouncementManager.isMilestoneAnnouncementId(item.id)
                ) {
                    if (AnnouncementFrequencyStore.isShowOnceExpired(item)) {
                        AnnouncementNotificationHelper
                            .cancelTrayNotification(appContext, item.id)
                    }
                    if (!otherAccountPending) {
                        AnnouncementScheduleStore.removeAnnouncement(
                            appContext, request.announcementId, item.updatedAtMillis
                        )
                    }
                    // Round 5 Area C (P2): expiry purge — versioned
                    // tombstone, so an owner extension of this same
                    // doc (newer version) can still be delivered.
                    // Round 6 Area C (P3): isExpiryPurge even when
                    // the expired copy is unstamped (version 0) —
                    // that used to write the permanent bare id.
                    AnnouncementHistoryStore.removeAnnouncementById(
                        context = appContext,
                        userId = currentUserId,
                        announcementId = request.announcementId,
                        expiryVersionMillis = item.updatedAtMillis,
                        isExpiryPurge = true
                    )
                } else if (!otherAccountPending) {
                    // Keep the freshest copy so an unpause / the start
                    // time / rejoining the audience shows current
                    // content; preservePendingLocalEdit protects an
                    // owner's unpublished edit from being clobbered.
                    AnnouncementScheduleStore.saveAnnouncement(
                        appContext, item, preservePendingLocalEdit = true
                    )
                    // Round 3 Area C: a refused tap arms its own
                    // re-evaluation. FUTURE gets the start alarm;
                    // PAUSED / WRONG_AUDIENCE get the bounded
                    // dispatch retry (unpause / rejoining the
                    // audience is then picked up with the app
                    // closed). ALREADY_SHOWN needs neither.
                    when (refusal) {
                        AnnouncementFrequencyStore.DirectTapRefusal.FUTURE ->
                            AnnouncementScheduledDispatcher
                                .scheduleOrDispatchAnnouncement(appContext, item)
                        AnnouncementFrequencyStore.DirectTapRefusal.PAUSED,
                        AnnouncementFrequencyStore.DirectTapRefusal.WRONG_AUDIENCE ->
                            AnnouncementScheduledDispatcher.scheduleRetryAlarm(
                                appContext, item.id, item.updatedAtMillis
                            )
                        // Risala window closed (Mangal onwards):
                        // drop the tray copy so it cannot be tapped
                        // again, but keep the stored/history copy.
                        AnnouncementFrequencyStore.DirectTapRefusal.WINDOW_CLOSED ->
                            cancelTrayNotification(item.id)
                        else -> Unit
                    }
                }
                if (pendingDirectAction?.announcementId == item.id) {
                    pendingDirectAction = null
                    // Round 4 Area C (P3): the queued tap is dropped
                    // — tell the user instead of silence.
                    statusMessageFlow.value =
                        "This announcement is no longer available."
                }
            }

            // Round 4 Area C (P3): a queued action executes ONLY
            // when the confirmed announcement still carries the
            // exact action the user saw. A changed button/link
            // drops the queue with feedback and leaves the updated
            // popup up for a fresh tap; a fetch that never
            // confirms (offline) also drops it with feedback
            // instead of silently swallowing the tap forever.
            fun executeQueuedActionIfSeen(item: AnnouncementItem) {
                val queued = pendingDirectAction ?: return
                if (queued.announcementId != item.id) return
                pendingDirectAction = null
                if (queued.matches(item)) {
                    onAnnouncementActionClicked(item)
                } else {
                    statusMessageFlow.value =
                        "This announcement was updated. Please tap again."
                }
            }
            fun dropQueuedActionWithFeedback(message: String) {
                if (pendingDirectAction?.announcementId == request.announcementId) {
                    pendingDirectAction = null
                    statusMessageFlow.value = message
                }
            }

            // Round 9 Area C (P2-2): owner-check the tray tap.
            // The stored copy may be another account's preserved
            // pending announcement (its tray copy survived
            // sign-out before this round) — showing it here
            // leaked it to this account, and the refusal /
            // missing branches below destroyed it. A copy that
            // is not dispatchable for this user is treated as
            // absent locally; the live cloud copy below may
            // still show (announcements are global once
            // published), and destructive branches re-check
            // isOtherAccountPendingCopy before touching the
            // store. Milestones are exempt: generic content,
            // per-user completion tracked separately.
            val storedLocalSaved = AnnouncementScheduleStore
                .getAnnouncementById(appContext, request.announcementId)
            val localSaved = storedLocalSaved?.takeIf { stored ->
                MilestoneAnnouncementManager
                    .hasMilestoneIdPrefix(request.announcementId) ||
                    AnnouncementScheduleStore.isItemDispatchableForUser(
                        stored, currentUserId,
                        AnnouncementScheduleStore.storeOwnerUserId(appContext),
                        AnnouncementScheduleStore.pendingOwnerUserId(appContext)
                    )
            }
            val hasFallbackContent = !request.fallbackTitle.isNullOrBlank() || !request.fallbackBody.isNullOrBlank()
            // Fix 119 (Round 7 A-P2-2): a paused local copy must not flash
            // on screen from a tray tap — the fetch below is authoritative.
            // (A paused copy can only be here if the retract was missed.)
            // Fix 128 (Round 8 A-P3-4): the local branch checked only
            // active, not the window — an expired copy flashed on screen
            // and left a spurious SHOWN history row before the live fetch
            // could refuse it. (Milestones carry a real 30-day window, so
            // the check is safe for them, like the main path below.)
            // Fix 135 (Round 9 A2): also require the window to have
            // started — a not-yet-due local copy must not flash — and do
            // NOT record SHOWN here: the live fetch below is authoritative,
            // and an offline tap would otherwise record a deleted/paused/
            // expired announcement as shown. The popup still displays
            // offline; the history write waits for confirmation (see
            // onAnnouncementShown).
            // Round 4 Area C (P1): milestone tap validation —
            // threshold must be real AND crossed (global total or
            // a stored copy proves it). A fake/uncrossed milestone
            // id never flashes, never builds, never records.
            val isMilestoneTap = MilestoneAnnouncementManager
                .hasMilestoneIdPrefix(request.announcementId)
            val milestoneTapValid = !isMilestoneTap ||
                MilestoneAnnouncementManager.isValidMilestoneTap(
                    announcementId = request.announcementId,
                    globalTotalCount = (globalStatsFlow.value
                        ?: GlobalStatsCache.getCached(appContext))?.totalCount,
                    hasStoredCopy = localSaved != null
                )
            // P3-10: did THIS tap put a showable copy on
            // screen? That — not local/fallback presence —
            // decides the retry + feedback below.
            var optimisticDirectShown = false
            if (localSaved != null && milestoneTapValid &&
                refusalFor(localSaved) ==
                AnnouncementFrequencyStore.DirectTapRefusal.NONE
            ) {
                isDirectAnnouncementFlow.value = true
                activeAnnouncementFlow.value = localSaved
                optimisticDirectShown = true
            } else if (localSaved == null && hasFallbackContent) {
                // Round 1 Area C (launch-extras spoof): MainActivity is
                // exported, so ANY app can send these extras with a
                // fake title/body/Join link. Extras content is never
                // shown as a popup on its own — only the app-stored
                // copy above or the fetched announcement below (id
                // validated against the server doc) may display. A
                // genuine tray tap already showed title/body in the
                // tray; offline with no stored copy, nothing pops up
                // rather than trusting spoofable extras.
                if (activeAnnouncementFlow.value?.id != request.announcementId) {
                    isDirectAnnouncementFlow.value = false
                    activeAnnouncementFlow.value = null
                }
            } else if (activeAnnouncementFlow.value?.id != request.announcementId) {
                // Never leave an unrelated cached announcement on screen when tapping a specific notification
                isDirectAnnouncementFlow.value = false
                activeAnnouncementFlow.value = null
            }

            // Round 3 Area C: a milestone tap never goes to the
            // cloud — there is no milestone doc, so the fetch
            // read Missing and the rescue below REMOVED +
            // TOMBSTONED the milestone history entry. Completed
            // milestones refuse quietly; uncompleted ones show
            // the locally built announcement as confirmed.
            if (isMilestoneTap) {
                // Round 4 Area C (P1): invalid threshold, uncrossed
                // milestone, completed milestone, or a stored copy
                // the refusal check rejects — all refuse quietly.
                // In particular a refused stored copy is NOT
                // replaced by a freshly built one (that reset the
                // 30-day window and bypassed the refusal), and no
                // announcement is ever built for a fake threshold.
                val threshold = MilestoneAnnouncementManager
                    .parseMilestoneThresholdFromId(request.announcementId)
                val storedRefused = localSaved != null &&
                    refusalFor(localSaved) !=
                    AnnouncementFrequencyStore.DirectTapRefusal.NONE
                if (!milestoneTapValid || threshold == null || storedRefused ||
                    MilestoneAnnouncementManager.isMilestoneCompletedForUser(
                        appContext, currentUserId, request.announcementId
                    )
                ) {
                    if (activeAnnouncementFlow.value?.id == request.announcementId) {
                        isDirectAnnouncementFlow.value = false
                        activeAnnouncementFlow.value = null
                    }
                    pendingDirectAction = null
                    return@launch
                }
                val milestoneItem = localSaved
                    ?: MilestoneAnnouncementManager.buildMilestoneAnnouncement(threshold)
                isDirectAnnouncementFlow.value = true
                activeAnnouncementFlow.value = milestoneItem
                isDirectAnnouncementLiveConfirmed = true
                recordDisplayedDirectAnnouncement(milestoneItem)
                executeQueuedActionIfSeen(milestoneItem)
                return@launch
            }

            // Always fetch the live Firestore announcement doc directly (no stale cache)
            val byIdResult = repository.fetchAnnouncementByIdDetailed(request.announcementId)
            // Fix 317 (code 137): the full-collection re-read below used
            // to run whenever the single-doc read was not Found — one
            // billed read per doc in the collection, just to look up one
            // id. A server-confirmed Missing or Tombstoned result already
            // decides the purge below, so the list buys nothing there.
            // Only an Unavailable result (transient failure / unparseable
            // doc) still falls back to the list, which may rescue the
            // item or prove the tombstone via its deletedIds.
            val listResult = if (byIdResult is DuroodRepository.AnnouncementByIdResult.Found ||
                byIdResult is DuroodRepository.AnnouncementByIdResult.Missing ||
                byIdResult is DuroodRepository.AnnouncementByIdResult.Tombstoned
            ) null else repository.fetchActiveAnnouncementsDetailed()
            val fetched = (byIdResult as? DuroodRepository.AnnouncementByIdResult.Found)?.item
                ?: listResult?.items?.firstOrNull { it.id == request.announcementId }
            // Round 3 Area C: a newer tap / dismiss / action
            // superseded this fetch — land nothing.
            if (directToken != directAnnouncementToken.get()) return@launch

            if (fetched != null) {
                // Fix 119 (Round 7 A-P2-2): a paused/expired announcement
                // must not resurrect from a tray tap — the retract may have
                // been missed, so the cloud copy is the authority. Clear
                // the stale local copy like the delete rescue below.
                val fetchedRefusal = refusalFor(fetched)
                if (fetchedRefusal != AnnouncementFrequencyStore.DirectTapRefusal.NONE) {
                    handleDirectTapRefusal(fetched, fetchedRefusal)
                } else {
                    isDirectAnnouncementFlow.value = true
                    activeAnnouncementFlow.value = fetched
                    isDirectAnnouncementLiveConfirmed = true
                    recordDisplayedDirectAnnouncement(fetched)
                    Log.i(
                        DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                        "Notification open Loaded id=${fetched.id} hasButton=${fetched.hasActionButton}"
                    )
                    // Round 3 Area C: queued action executes only
                    // now, after live confirmation. Round 4: and
                    // only the exact action the user saw.
                    executeQueuedActionIfSeen(fetched)
                }
            } else if (byIdResult is DuroodRepository.AnnouncementByIdResult.Missing ||
                byIdResult is DuroodRepository.AnnouncementByIdResult.Tombstoned ||
                (listResult?.hadTransientError == false &&
                    request.announcementId in (listResult?.deletedIds ?: emptyList()))
            ) {
                // A-P3-2 + Fix 74 (Round 2): the server confirmed the doc is
                // gone (deleted) — clear the local fallback instead of showing
                // a deleted announcement, and drop the stale local copy so it
                // cannot resurface. A tombstoned doc is NOT Missing (it still
                // exists on the server; the by-id fetch returns Unavailable
                // because it parses to nothing), so the deletedIds from the
                // same list fetch are checked too. Only when the read actually
                // succeeded: a failed/offline read keeps the local copy
                // (offline behaviour unchanged).
                if (activeAnnouncementFlow.value?.id == request.announcementId) {
                    isDirectAnnouncementFlow.value = false
                    activeAnnouncementFlow.value = null
                }
                dropQueuedActionWithFeedback(
                    "This announcement is no longer available."
                )
                // Round 9 Area C (P2-2): another account's
                // preserved pending copy survives this tap.
                if (!isOtherAccountPendingCopy(request.announcementId)) {
                    AnnouncementScheduleStore
                        .removeAnnouncement(appContext, request.announcementId)
                }
                // Fix R3-A-P2-4 (Round 3): the deleted content was already
                // put on screen and recorded SHOWN above, before the server
                // check ran — purge the history entry too, or the deleted
                // announcement stays in Messages History as shown.
                AnnouncementHistoryStore.removeAnnouncementById(
                    context = appContext,
                    userId = currentUserId,
                    announcementId = request.announcementId
                )
                Log.w(
                    DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                    "Notification open Deleted on server: cleared local copy id=${request.announcementId}"
                )
            } else if (directTapShouldRetry(optimisticDirectShown)) {
                // P3-10: retry whenever nothing showable is on
                // screen — refused local copy and fallback-only
                // taps included.
                // Retry once more briefly after Auth warmup in case notification launched from killed state
                delay(1_200L)
                // Fix 317 (code 137): a second single-doc read, NOT the
                // old full-collection fallback — fetchAnnouncementById
                // already retries internally (3 server attempts + default
                // fallback), so a second call covers the same transient
                // blip the list used to rescue, for at most 1 read
                // instead of one read per doc in the collection. A
                // tombstoned / unparseable doc returns null from both,
                // exactly like the list fallback did.
                val retryFetched = repository.fetchAnnouncementById(request.announcementId)
                    ?: repository.fetchAnnouncementById(request.announcementId)
                if (directToken != directAnnouncementToken.get()) return@launch
                if (retryFetched != null) {
                    // Fix 126 (Round 8 A-P2-1): the retry branch had no
                    // active/expiry guard — a paused/expired announcement
                    // resurrected from a tray tap when the first fetch failed
                    // transiently. Same refusal as the main path above.
                    val retryRefusal = refusalFor(retryFetched)
                    if (retryRefusal != AnnouncementFrequencyStore.DirectTapRefusal.NONE) {
                        handleDirectTapRefusal(retryFetched, retryRefusal)
                    } else {
                        isDirectAnnouncementFlow.value = true
                        activeAnnouncementFlow.value = retryFetched
                        isDirectAnnouncementLiveConfirmed = true
                        recordDisplayedDirectAnnouncement(retryFetched)
                        Log.i(
                            DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                            "Notification open retry Loaded id=${retryFetched.id} hasButton=${retryFetched.hasActionButton}"
                        )
                        executeQueuedActionIfSeen(retryFetched)
                    }
                } else {
                    // P3-10: nothing showable remains — the
                    // user always hears why, queued action or
                    // not. A stale same-id popup that this tap
                    // did not show (refused local copy) clears.
                    if (activeAnnouncementFlow.value?.id == request.announcementId) {
                        isDirectAnnouncementFlow.value = false
                        activeAnnouncementFlow.value = null
                    }
                    val failureMessage = directTapFailureMessage(
                        optimisticShown = optimisticDirectShown,
                        hasQueuedAction =
                            pendingDirectAction?.announcementId ==
                                request.announcementId
                    )
                    if (pendingDirectAction?.announcementId ==
                        request.announcementId
                    ) {
                        pendingDirectAction = null
                    }
                    if (failureMessage != null) {
                        statusMessageFlow.value = failureMessage
                    }
                    Log.w(
                        DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                        "Notification open Failed: could not load id=${request.announcementId}"
                    )
                }
            } else {
                // Round 4 Area C (P3): live upgrade failed (offline)
                // — drop the queued action with feedback; the local
                // popup stays for a fresh tap when online.
                dropQueuedActionWithFeedback(
                    "Internet is not available. Please tap again when online."
                )
                Log.w(
                    DuroodRepository.ANNOUNCEMENT_LOG_TAG,
                    "Notification open Failed live upgrade for id=${request.announcementId} (showing fallback=${hasFallbackContent || localSaved != null})"
                )
            }
        }
    }

    private fun recordDisplayedDirectAnnouncement(announcement: AnnouncementItem) {
        // A-P3: one notification tap used to record the same announcement up
        // to 3x — local copy, then the live fetch upgrade, then the popup's
        // LaunchedEffect via onAnnouncementShown — each call rewrote the
        // Messages History row and refreshed history. (Verified: the history
        // row itself is deduped by id, and direct shows never touch the
        // FrequencyStore daily cap — recordShown runs only for non-direct
        // shows — so the harm was redundant history rewrites, not cap burn.)
        // Share the popup path's once-per-show guard, keyed to the
        // announcement on screen; a fresh tap resets it (above).
        if (isCurrentAnnouncementShownRecorded && activeAnnouncementFlow.value?.id == announcement.id) {
            return
        }
        isCurrentAnnouncementShownRecorded = true
        // Fix 322 Step 3: stamp the shown version for show-once —
        // direct shows never touch the daily/weekly budget, but the
        // version stamp is what stops a second tray tap showing it
        // again. (The dismiss path stamps it too, for offline taps
        // where this confirmed-show path never runs.)
        AnnouncementFrequencyStore.recordVersionSeen(appContext, currentUserId, announcement)
        if (MilestoneAnnouncementManager.isMilestoneAnnouncementId(announcement.id)) {
            MilestoneAnnouncementManager.markMilestoneCompletedForUser(appContext, currentUserId, announcement.id)
        }
        AnnouncementHistoryStore.recordAnnouncement(
            context = appContext,
            userId = currentUserId,
            announcement = announcement,
            status = AnnouncementHistoryStore.STATUS_SHOWN
        )
        refreshAnnouncementHistory()
    }

    fun onAnnouncementShown(announcement: AnnouncementItem) {
        if (activeAnnouncementFlow.value?.id != announcement.id) {
            return
        }
        val nowMillis = System.currentTimeMillis()
        // Popup-rendering diagnosis: the HomeScreen LaunchedEffect re-fires
        // whenever the popup branch re-enters composition with the same
        // announcement (e.g. an update dialog briefly takes priority), which
        // recorded a duplicate STATUS_SHOWN entry in Messages History on
        // every re-show. Record the show once per announcement, like the
        // frequency-cap record below. (Direct announcements opened from
        // history use recordDisplayedDirectAnnouncement instead — untouched.)
        // Fix 135 (Round 9 A2): a direct (tray-tap) show is recorded SHOWN
        // only once the live fetch confirmed the doc — the popup still
        // displays an offline tap's optimistic copy, but the history row
        // waits for confirmation, so a deleted/paused/expired
        // announcement never lands in Messages History as shown.
        // Round 15 Area C (P2-3): the unconfirmed optimistic show
        // must not consume the guard (or complete a milestone)
        // either — see shouldRecordAnnouncementShown. The confirm
        // path (recordDisplayedDirectAnnouncement) records the
        // history row + show-once stamp when the fetch lands.
        if (!shouldRecordAnnouncementShown(
                isDirect = isDirectAnnouncementFlow.value,
                isLiveConfirmed = isDirectAnnouncementLiveConfirmed,
                alreadyRecorded = isCurrentAnnouncementShownRecorded
            )
        ) {
            return
        }
        isCurrentAnnouncementShownRecorded = true
        if (MilestoneAnnouncementManager.isMilestoneAnnouncementId(announcement.id)) {
            MilestoneAnnouncementManager.markMilestoneCompletedForUser(appContext, currentUserId, announcement.id)
        }
        AnnouncementHistoryStore.recordAnnouncement(
            context = appContext,
            userId = currentUserId,
            announcement = announcement,
            status = AnnouncementHistoryStore.STATUS_SHOWN,
            recordedAtMillis = nowMillis
        )
        refreshAnnouncementHistory()
        if (isDirectAnnouncementFlow.value) {
            return
        }
        AnnouncementFrequencyStore.recordShown(
            context = appContext,
            userId = currentUserId,
            announcement = announcement,
            nowMillis = nowMillis
        )
    }

    fun dismissAnnouncement() {
        val current = activeAnnouncementFlow.value
        val wasDirect = isDirectAnnouncementFlow.value
        // Round 3 Area C (P2): dismissing a direct popup cancels
        // its in-flight fetch — before, the fetch landed after
        // the dismiss and resurrected the popup.
        if (wasDirect) {
            directAnnouncementToken.incrementAndGet()
            directAnnouncementJob?.cancel()
            directAnnouncementJob = null
            pendingDirectAction = null
        }
        val nowMillis = System.currentTimeMillis()
        if (current != null) {
            if (!wasDirect && !isCurrentAnnouncementShownRecorded) {
                isCurrentAnnouncementShownRecorded = true
                AnnouncementFrequencyStore.recordShown(
                    context = appContext,
                    userId = currentUserId,
                    announcement = current,
                    nowMillis = nowMillis
                )
            }
            // Fix 322 Step 3: a direct (tray-tap) show never stamped
            // the version — stamp it on dismiss too, so an offline tap
            // (no live confirmation, no recordDisplayedDirectAnnouncement)
            // still counts as shown for show-once.
            if (wasDirect) {
                AnnouncementFrequencyStore.recordVersionSeen(appContext, currentUserId, current)
            }
            if (MilestoneAnnouncementManager.isMilestoneAnnouncementId(current.id)) {
                MilestoneAnnouncementManager.markMilestoneCompletedForUser(appContext, currentUserId, current.id)
                AnnouncementFrequencyStore.markActedOn(
                    context = appContext,
                    userId = currentUserId,
                    announcementId = current.id,
                    // Fix 109: record the version acted on, so a later edit
                    // (newer updatedAt) can show the correction again.
                    actedOnVersionMillis = current.updatedAtMillis,
                    nowMillis = nowMillis
                )
            } else {
                // Round 1 P2: a dismiss suppresses for 10 minutes, then the
                // announcement is eligible again — urgent ones too. The old
                // code marked urgent dismisses actedOn, hiding them forever.
                // Only the Join/action tap (markActedOn) suppresses forever.
                AnnouncementFrequencyStore.markDismissed(
                    context = appContext,
                    userId = currentUserId,
                    announcementId = current.id,
                    nowMillis = nowMillis
                )
            }
            AnnouncementHistoryStore.recordAnnouncement(
                context = appContext,
                userId = currentUserId,
                announcement = current,
                status = AnnouncementHistoryStore.STATUS_DISMISSED,
                recordedAtMillis = nowMillis
            )
            refreshAnnouncementHistory()
        }
        isCurrentAnnouncementShownRecorded = false
        isDirectAnnouncementFlow.value = false
        activeAnnouncementFlow.value = null
    }

    fun onAnnouncementActionClicked(announcement: AnnouncementItem) {
        // Fix 126 (Round 8 A-P2-1): a paused announcement must not act
        // from a stale on-screen copy — same backstop as the history Join
        // guard. (Milestones are active by construction, unaffected.)
        if (!announcement.active) return
        // Round 18 Area C (P3-1): a LINK button whose URL is
        // not openable under strict https (a preserved
        // pre-policy http link) is not rendered any more
        // (hasActionButton) — this is the stale-UI backstop.
        // It must not mark ACTED or dismiss the popup while
        // opening nothing; the user is told plainly.
        if (announcement.buttonAction == AnnouncementAction.LINK &&
            !isValidHttpUrlWithHost(announcement.buttonUrl.orEmpty())
        ) {
            statusMessageFlow.value = "This link cannot be opened."
            return
        }
        val wasDirect = isDirectAnnouncementFlow.value
        // Round 3 Area C (P2): an action on an UNCONFIRMED direct
        // popup does not execute from the optimistic local copy
        // (it may be paused/deleted on the server). Queue it;
        // the confirmation branch executes it, a refusal drops
        // it. The popup stays until the fetch decides.
        if (wasDirect && !isDirectAnnouncementLiveConfirmed) {
            // Round 4 Area C (P3): queue the seen action snapshot
            // and tell the user it is waiting on confirmation —
            // offline, the fetch-failure branch drops it with
            // feedback instead of the tap vanishing silently.
            pendingDirectAction = SeenAnnouncementAction.from(announcement)
            statusMessageFlow.value = "Please wait…"
            return
        }
        if (wasDirect) {
            directAnnouncementToken.incrementAndGet()
            directAnnouncementJob?.cancel()
            directAnnouncementJob = null
            pendingDirectAction = null
        }
        val nowMillis = System.currentTimeMillis()
        if (!wasDirect && !isCurrentAnnouncementShownRecorded) {
            isCurrentAnnouncementShownRecorded = true
            AnnouncementFrequencyStore.recordShown(
                context = appContext,
                userId = currentUserId,
                announcement = announcement,
                nowMillis = nowMillis
            )
        }
        if (MilestoneAnnouncementManager.isMilestoneAnnouncementId(announcement.id)) {
            MilestoneAnnouncementManager.markMilestoneCompletedForUser(appContext, currentUserId, announcement.id)
        }
        AnnouncementFrequencyStore.markActedOn(
            context = appContext,
            userId = currentUserId,
            announcementId = announcement.id,
            // Fix 109: record the version acted on, so a later edit
            // (newer updatedAt) can show the correction again.
            actedOnVersionMillis = announcement.updatedAtMillis,
            nowMillis = nowMillis
        )
        AnnouncementHistoryStore.recordAnnouncement(
            context = appContext,
            userId = currentUserId,
            announcement = announcement,
            status = AnnouncementHistoryStore.STATUS_ACTED,
            recordedAtMillis = nowMillis
        )
        refreshAnnouncementHistory()
        isCurrentAnnouncementShownRecorded = false
        isDirectAnnouncementFlow.value = false
        activeAnnouncementFlow.value = null

        executeAnnouncementAction(announcement)
    }

    fun onHistoryAnnouncementActionClicked(announcement: AnnouncementItem) {
        // Fix 119 (Round 7 A-P2-2): a paused announcement must not
        // resurrect from a history Join tap — its button is hidden in the
        // UI, and this is the backstop for a stale history entry.
        // (Milestones are active by construction, so they are unaffected.)
        if (!announcement.active) return
        // Round 18 Area C (P3-1): same non-openable-link
        // backstop as the popup tap — no ACTED mark, no
        // silent dead tap.
        if (announcement.buttonAction == AnnouncementAction.LINK &&
            !isValidHttpUrlWithHost(announcement.buttonUrl.orEmpty())
        ) {
            statusMessageFlow.value = "This link cannot be opened."
            return
        }
        // Fix 117 (Round 6 A-P3-3): a Join tap from history marks the
        // announcement acted-on (with its version), like the popup tap —
        // otherwise the same announcement could still pop up later.
        val nowMillis = System.currentTimeMillis()
        if (MilestoneAnnouncementManager.isMilestoneAnnouncementId(announcement.id)) {
            MilestoneAnnouncementManager.markMilestoneCompletedForUser(appContext, currentUserId, announcement.id)
        }
        AnnouncementFrequencyStore.markActedOn(
            context = appContext,
            userId = currentUserId,
            announcementId = announcement.id,
            actedOnVersionMillis = announcement.updatedAtMillis,
            nowMillis = nowMillis
        )
        AnnouncementHistoryStore.recordAnnouncement(
            context = appContext,
            userId = currentUserId,
            announcement = announcement,
            status = AnnouncementHistoryStore.STATUS_ACTED,
            recordedAtMillis = nowMillis
        )
        refreshAnnouncementHistory()
        executeAnnouncementAction(announcement)
    }

    private fun executeAnnouncementAction(announcement: AnnouncementItem) {
        when (announcement.buttonAction) {
            AnnouncementAction.UPDATE -> {
                val existingUpdate = updateStateFlow.value.availableUpdate
                if (existingUpdate != null) {
                    openUpdateDialog()
                } else {
                    viewModelScope.launch {
                        // Bug-hunt 6 Dec 2026: checkForUpdate can throw
                        // (DataStore failure) — an unguarded call here
                        // crashed the app when an UPDATE announcement
                        // was tapped with no update cached.
                        // Round 28 Area C (P3): the tap was a silent
                        // no-op whenever no update was found — popup
                        // closed, marked acted-on, nothing said. The
                        // raw fetch tells "checked, already latest"
                        // (remote answered, not newer) apart from
                        // "could not check" (fetch failed / threw,
                        // no cached update either); both now say so
                        // in plain English via the status banner.
                        val outcome = runCatching {
                            val remote =
                                AppUpdateManager.fetchLatestReleaseInfo()
                            val latest = AppUpdateManager.applyFetchedRelease(
                                appContext,
                                remote = remote
                            )
                            remote to latest
                        }
                        outcome.exceptionOrNull()?.let { error ->
                            if (error is CancellationException) throw error
                        }
                        val (remote, latest) = outcome.getOrNull()
                            ?: (null to null)
                        when {
                            latest != null -> {
                                updateStateFlow.value = updateStateFlow.value.copy(
                                    availableUpdate = latest,
                                    showDialog = true,
                                    isCheckSettled = true,
                                    errorMessage = null
                                )
                            }
                            outcome.isFailure || remote == null -> {
                                statusMessageFlow.value =
                                    "Could not check for updates. Please try again."
                            }
                            else -> {
                                statusMessageFlow.value =
                                    "You are already on the latest version."
                            }
                        }
                    }
                }
            }

            AnnouncementAction.SHARE -> {
                viewModelScope.launch {
                    AppUpdateManager.shareApp(appContext)
                }
            }

            AnnouncementAction.LINK -> {
                val url = announcement.buttonUrl?.trim().orEmpty()
                // Round 16 Area C (P3-6): strict https, no
                // userinfo — a stored http/trusted@evil link
                // from an older build never opens.
                if (isValidHttpUrlWithHost(url)) {
                    val opened = runCatching {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse(
                                httpsUrlForOpening(url) ?: url
                            )
                        ).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        appContext.startActivity(intent)
                        true
                    }.getOrDefault(false)
                    if (!opened) {
                        statusMessageFlow.value =
                            "Could not open this link."
                    }
                } else {
                    // Round 18 Area C (P3-1): never a silent
                    // dead tap (see the action handlers).
                    statusMessageFlow.value =
                        "This link cannot be opened."
                }
            }

            AnnouncementAction.NONE -> Unit
        }
    }

    private suspend fun restoreDownloadedUpdateIfAvailable(targetUpdate: AppUpdateInfo? = null) {
        if (updateStateFlow.value.isDownloading || updateStateFlow.value.isPreparingUpdate) return
        val update = targetUpdate ?: AppUpdateManager.getCachedAvailableUpdate(appContext)
        if (update == null) {
            // Round 30 Area A F4: no cached update —
            // a posted install tray item is stale.
            UpdateDownloadCompleteReceiver
                .cancelInstallNotification(appContext)
            if (downloadedApkFile != null || updateStateFlow.value.pendingInstallReady) {
                activeDownloadId = null
                downloadedApkFile = null
                updateStateFlow.value = updateStateFlow.value.copy(
                    needsInstallPermission = false,
                    pendingInstallReady = false
                )
            }
            return
        }
        val completed = AppUpdateManager.findCompletedDownload(appContext, update.versionCode, expected = update)
        if (completed != null) {
            val (downloadId, apkFile) = completed
            activeDownloadId = downloadId
            downloadedApkFile = apkFile
            val canInstall = AppUpdateManager.canInstallPackages(appContext)
            updateStateFlow.value = updateStateFlow.value.copy(
                availableUpdate = updateStateFlow.value.availableUpdate ?: update,
                needsInstallPermission = !canInstall,
                pendingInstallReady = true,
                downloadStatusText = "Download complete",
                errorMessage = null
            )
        } else if (downloadedApkFile != null || updateStateFlow.value.pendingInstallReady) {
            activeDownloadId = null
            downloadedApkFile = null
            // Round 30 Area A F4: ready state settled
            // to nothing-ready — retract the tray item.
            UpdateDownloadCompleteReceiver
                .cancelInstallNotification(appContext)
            updateStateFlow.value = updateStateFlow.value.copy(
                needsInstallPermission = false,
                pendingInstallReady = false
            )
        }
    }

    private suspend fun restoreDownloadedApkIfReady(update: AppUpdateInfo, autoShow: Boolean) {
        val downloadsDir = appContext.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: return
        val file = java.io.File(downloadsDir, "1crore-update-${update.versionCode}.apk")
        // Fix R5-U-P3-1 (Round 5): a remembered APK is only "ready" if it
        // still matches the expected release (size + SHA-256) — a stale or
        // swapped file used to pass the structure check alone.
        if (!file.exists() || file.length() == 0L) return
        // Fix 129 (Round 8 P2-1): the structure + SHA-256 checks stream a
        // ~27MB file and parse its ZIP — never on Main.
        val valid = withContext(Dispatchers.IO) {
            AppUpdateManager.isValidApkFile(appContext, file) &&
                AppUpdateManager.matchesExpectedRelease(file, update, appContext)
        }
        if (!valid) return
        downloadedApkFile = file
        updateStateFlow.value = updateStateFlow.value.copy(
            isDownloading = false,
            downloadProgress = 1f,
            downloadStatusText = "Download complete",
            needsInstallPermission = false,
            pendingInstallReady = true,
            // Round 1 U-P2-1: the dialog only auto-opens when the Later
            // cooldown allows it (autoShow). The old code set showDialog =
            // true whenever a downloaded APK existed, so "Later" was
            // bypassed on the next app open. The install stays reachable
            // meanwhile via Home's update badge / "Install now".
            showDialog = updateStateFlow.value.showDialog || autoShow,
            errorMessage = null
        )
    }

    // Fix 116 (Round 6 U-6-P3-1): Home's onCheckForUpdate() fires on every
    // Home entry, so a network version check ran on every tab switch back
    // to Home. Skip the re-check within 15 minutes of the last one — the
    // flow already holds the cached result, and a finished download re-arms
    // the install dialog on its own.
    private var lastUpdateCheckAtMillis = 0L
    private val updateCheckThrottleMillis = 15 * 60 * 1000L

    fun checkForAppUpdate(force: Boolean = false) {
        val nowMillis = System.currentTimeMillis()
        if (!force &&
            nowMillis - lastUpdateCheckAtMillis < updateCheckThrottleMillis &&
            updateStateFlow.value.isCheckSettled
        ) {
            return
        }
        viewModelScope.launch {
            val settleWatchdog = launch {
                delay(2_000L)
                if (!updateStateFlow.value.isCheckSettled) {
                    updateStateFlow.value = updateStateFlow.value.copy(isCheckSettled = true)
                }
            }
            // Round 33 Area A F2: resume at most once
            // per version in this check — the cached
            // branch and the fresh branch both resumed
            // the same download.
            var resumedForVersionCode: Int? = null
            try {
                val cached = AppUpdateManager.getCachedAvailableUpdate(appContext)
                if (cached != null) {
                    val autoShow = AppUpdateManager.shouldAutoShowDialog(appContext, cached)
                    restoreDownloadedApkIfReady(cached, autoShow)
                    updateStateFlow.value = updateStateFlow.value.copy(
                        availableUpdate = cached,
                        showDialog = updateStateFlow.value.showDialog || autoShow,
                        isCheckSettled = true,
                        checkCompletedNoUpdate = false
                    )
                    restoreDownloadedUpdateIfAvailable(cached)
                    resumeInProgressDownloadIfAny(cached)
                    resumedForVersionCode = cached.versionCode
                    settleWatchdog.cancel()
                }

                val online = NetworkMonitor.isCurrentlyOnline(appContext) ||
                    NetworkMonitor.hasNetworkConnection(appContext)
                if (!online) {
                    // Round 32 Area A F4: offline settles
                    // the announcement watchdog (finally
                    // below) but proves nothing about a
                    // newer version — a tray tap must not
                    // claim "latest" from this.
                    if (updateStateFlow.value.availableUpdate == null) {
                        updateStateFlow.value =
                            updateStateFlow.value.copy(
                                checkCompletedNoUpdate = false
                            )
                    }
                    return@launch
                }

                // Fix 122 (Round 7 U-P3-9): the 15-min throttle used to be
                // stamped BEFORE the offline early-return, so an offline
                // open suppressed the next online check for 15 minutes.
                // Stamp only once the check actually runs.
                lastUpdateCheckAtMillis = nowMillis

                // Round 33 Area A F1: distinguish proven
                // no-update from fetch failure. A failed
                // fetch with no cache also resolved to
                // null and was treated as latest: tray
                // 7001 cancelled, state wiped, stale tap
                // claimed the latest version.
                val checkResult = AppUpdateManager
                    .checkForUpdateWithOutcome(appContext)
                val latest = checkResult.update
                if (checkResult.outcome ==
                    AppUpdateManager.UpdateCheckOutcome
                        .FETCH_FAILED && latest == null
                ) {
                    // Proves nothing: keep any state and
                    // the tray item, settle only.
                    updateStateFlow.value =
                        updateStateFlow.value.copy(
                            isCheckSettled = true,
                            checkCompletedNoUpdate = false
                        )
                } else if (latest == null) {
                    // Proven no-update (remote answered,
                    // not newer).
                    activeDownloadId = null
                    downloadedApkFile = null
                    // Round 30 Area A F4: the check
                    // settled with nothing to install
                    // (already installed / superseded) —
                    // retract the stale tray item.
                    UpdateDownloadCompleteReceiver
                        .cancelInstallNotification(appContext)
                    updateStateFlow.value = UpdateUiState(
                        isCheckSettled = true,
                        // Round 32 Area A F4: the online
                        // check completed, no update —
                        // only now may a stale tray tap
                        // claim the latest version.
                        checkCompletedNoUpdate = true
                    )
                } else {
                    val autoShow = AppUpdateManager.shouldAutoShowDialog(appContext, latest)
                    restoreDownloadedApkIfReady(latest, autoShow)
                    updateStateFlow.value = updateStateFlow.value.copy(
                        availableUpdate = latest,
                        showDialog = updateStateFlow.value.showDialog || autoShow,
                        isCheckSettled = true,
                        checkCompletedNoUpdate = false
                    )
                    restoreDownloadedUpdateIfAvailable(latest)
                    // Round 33 Area A F2: skip the
                    // duplicate resume for the version
                    // the cached branch already resumed.
                    if (resumedForVersionCode !=
                        latest.versionCode
                    ) {
                        resumeInProgressDownloadIfAny(latest)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Bug-hunt 6 Dec 2026: an update-check throw (DataStore read/write
                // failure, DownloadManager failure) used to escape this launch and
                // crash the app ("1 Crore keeps stopping") on every Home entry.
                // An update check must never crash the app — settle and stay silent.
                Log.w("MainViewModel", "App update check failed", e)
                // Round 32 Area A F4: a failed check
                // proves nothing — no "latest" claim.
                updateStateFlow.value = updateStateFlow.value.copy(
                    isCheckSettled = true,
                    checkCompletedNoUpdate = false
                )
            } finally {
                settleWatchdog.cancel()
                if (!updateStateFlow.value.isCheckSettled) {
                    updateStateFlow.value = updateStateFlow.value.copy(isCheckSettled = true)
                }
            }
        }
    }

    /**
     * Round 30 Area A F4 (P3): the "Update download
     * complete" tray item was tapped but the update
     * check settled with no APK ready (installed via
     * the dialog meanwhile, superseded, file gone).
     * The tap used to be consumed silently. Retract
     * the tray item and say so — the Round 28 Area C
     * wording when nothing newer exists; when an
     * update exists but its APK is not downloaded,
     * open its dialog instead of claiming latest.
     */
    fun onStaleUpdateInstallTap() {
        val state = updateStateFlow.value
        when (
            staleUpdateTapAction(
                hasAvailableUpdate =
                    state.availableUpdate != null,
                checkCompletedNoUpdate =
                    state.checkCompletedNoUpdate
            )
        ) {
            StaleUpdateTapAction.OPEN_DIALOG -> {
                UpdateDownloadCompleteReceiver
                    .cancelInstallNotification(appContext)
                openUpdateDialog()
            }
            StaleUpdateTapAction.CLAIM_LATEST -> {
                UpdateDownloadCompleteReceiver
                    .cancelInstallNotification(appContext)
                statusMessageFlow.value =
                    "You are already on the latest version."
            }
            StaleUpdateTapAction.KEEP_TRAY_AND_RECHECK -> {
                // Round 32 Area A F4: the check never
                // actually completed (offline / watchdog
                // settle / failure), so an update may
                // still exist. Keep the tray item, say
                // so honestly, and re-check for real —
                // the next tap then opens the dialog or
                // truthfully claims latest.
                statusMessageFlow.value =
                    "Could not check for updates right " +
                        "now. Please check your " +
                        "connection and try again."
                checkForAppUpdate(force = true)
            }
        }
    }

    fun openUpdateDialog() {
        val current = updateStateFlow.value.availableUpdate ?: return
        updateStateFlow.value = updateStateFlow.value.copy(
            availableUpdate = current,
            showDialog = true,
            isCheckSettled = true,
            errorMessage = null
        )
    }

    // Round 1 U-NEW-1 (user, 28 Nov): hide the update dialog WITHOUT cancelling
    // the download and WITHOUT marking it dismissed-for-later — the download
    // keeps running in the background while the user uses the app. The Home
    // update badge keeps showing progress; when the download finishes, the
    // ReadyToInstall state sets showDialog = true, so the install popup
    // comes back to the front on its own.
    fun hideUpdateDialogTemporarily() {
        val current = updateStateFlow.value.availableUpdate ?: return
        // U-P3-2: hiding while a download runs is safe even for forced
        // updates (nothing is cancelled; the install popup returns on its
        // own) — but a forced dialog may only be hidden once its escape
        // hatch is open after repeated download failures.
        if (current.isForced && !updateStateFlow.value.forcedEscapeAvailable) return
        updateStateFlow.value = updateStateFlow.value.copy(
            showDialog = false,
            isCheckSettled = true
        )
    }

    fun dismissUpdateDialogForLater() {
        val current = updateStateFlow.value.availableUpdate ?: return
        val state = updateStateFlow.value
        if (state.isPreparingUpdate) return
        // U-P3-2: a forced dialog only becomes dismissible once its escape
        // hatch is open — and even then it is hidden for this session only,
        // never marked dismissed-for-later, so the next cold start re-arms it.
        if (current.isForced && !state.forcedEscapeAvailable) return
        updateStateFlow.value = state.copy(
            showDialog = false,
            isCheckSettled = true,
            errorMessage = null
        )
        if (current.isForced) return
        viewModelScope.launch {
            AppUpdateManager.markDismissedForLater(appContext, current.versionCode)
        }
    }

    fun cancelUpdateDownload() {
        val state = updateStateFlow.value
        val current = state.availableUpdate
        // U-P3-2: a forced download can only be cancelled once its escape
        // hatch is open after repeated failures.
        if (current?.isForced == true && !state.forcedEscapeAvailable) return
        // Round 32 Area A F1: mark this download's
        // generation cancelled SYNCHRONOUSLY, before
        // cancelling the job — an enqueue landing after
        // this tap (cancel before the first Downloading
        // emission) is then removed by downloadApk
        // itself instead of running to a 7001 post.
        val cancelledGeneration = activeDownloadGeneration
        // Round 34 Area A F5: generation mark +
        // 7001 retract under the receiver's lock,
        // atomic against its recheck+post.
        UpdateDownloadCompleteReceiver
            .cancelGenerationAndInstallNotification(
                appContext, cancelledGeneration
            )
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        // Round 34 Area A F4: release only the
        // claim this observation owned.
        activeDownloadClaimToken?.let {
            downloadObservationClaim.release(it)
        }
        activeDownloadClaimToken = null
        // Round 30 Area A F4: no download, no tray item.
        UpdateDownloadCompleteReceiver
            .cancelInstallNotification(appContext)
        val cancelledDownloadId = activeDownloadId
        AppUpdateManager.cancelDownload(appContext, cancelledDownloadId, current?.versionCode)
        // Round 31 Area A F2: remove the persisted
        // DownloadManager row too — with no active id
        // the file was deleted but the DM entry stayed.
        // Expected-id fenced, so a download started
        // right after the cancel is never touched.
        viewModelScope.launch {
            // Round 32 Area A F1: generation-fenced — a
            // fresh download started after this cancel
            // is never removed by this late clear, even
            // when cancelledDownloadId was null.
            AppUpdateManager.clearPendingDownload(
                appContext,
                cancelledDownloadId,
                cancelledGeneration
            )
        }
        activeDownloadId = null
        downloadedApkFile = null
        updateStateFlow.value = state.copy(
            showDialog = false,
            isPreparingUpdate = false,
            isDownloading = false,
            downloadProgress = null,
            downloadStatusText = null,
            needsInstallPermission = false,
            pendingInstallReady = false,
            errorMessage = null
        )
    }

    // U-P3-3: a downloaded APK can corrupt after restore (partial write,
    // storage glitch). Launching it anyway only produced a system installer
    // parse error. Validate first; a damaged file is deleted, the persisted
    // download is forgotten, and the user gets a clear in-app message — the
    // next "Update now" re-downloads fresh.
    private fun handleDamagedDownloadedApk(versionCode: Int?) {
        // Round 30 Area A F4: the tray item pointed at
        // this damaged file.
        UpdateDownloadCompleteReceiver
            .cancelInstallNotification(appContext)
        downloadedApkFile = null
        val damagedDownloadId = activeDownloadId
        val damagedGeneration = activeDownloadGeneration
        // Round 32 Area A F1: same generation fence as
        // cancel — a still-collecting flow must not
        // resurrect the damaged download, and the late
        // clear must not kill a fresh one.
        // Round 34 Area A F5: mark + retract atomic
        // against the receiver's recheck+post.
        UpdateDownloadCompleteReceiver
            .cancelGenerationAndInstallNotification(
                appContext, damagedGeneration
            )
        activeDownloadId = null
        AppUpdateManager.cleanupPartialApkFiles(appContext, versionCode)
        viewModelScope.launch {
            // Round 31 Area A F2: this also removes the
            // DownloadManager row that pointed at the
            // damaged file (expected-id fenced).
            AppUpdateManager.clearPendingDownload(
                appContext,
                damagedDownloadId,
                damagedGeneration
            )
        }
        updateStateFlow.value = updateStateFlow.value.copy(
            needsInstallPermission = false,
            pendingInstallReady = false,
            isDownloading = false,
            downloadProgress = null,
            errorMessage = "Downloaded file is damaged. Please download the update again."
        )
    }

    fun onResumeInstallCheck() {
        val state = updateStateFlow.value
        val apkFile = downloadedApkFile
        if (state.needsInstallPermission && apkFile != null && apkFile.exists() &&
            AppUpdateManager.canInstallPackages(appContext)
        ) {
            updateStateFlow.value = state.copy(
                needsInstallPermission = false,
                pendingInstallReady = true,
                errorMessage = null
            )
            viewModelScope.launch {
                // Fix R5-U-P3-1 (Round 5): same fingerprint check as the
                // restore path — a swapped file must not reach the installer.
                // Fix 129 (Round 8 P2-1): the checks stream a ~27MB file —
                // never on Main.
                val valid = withContext(Dispatchers.IO) {
                    AppUpdateManager.isValidApkFile(appContext, apkFile) &&
                        AppUpdateManager.matchesExpectedRelease(apkFile, state.availableUpdate, appContext)
                }
                if (!valid) {
                    handleDamagedDownloadedApk(state.availableUpdate?.versionCode)
                    return@launch
                }
                if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                    isSyncingFlow.value = true
                    try {
                        withTimeoutOrNull(5_000L) {
                            runCatching { repository.syncWithCloud() }
                        }
                    } finally {
                        isSyncingFlow.value = false
                    }
                }
                // Fix 129 (Round 8 P2-1): launchApkInstaller re-validates
                // (ZIP + package + signature) — also off Main.
                val launched = withContext(Dispatchers.IO) {
                    AppUpdateManager.launchApkInstaller(appContext, apkFile)
                }
                if (launched) {
                    // Round 30 Area A F4: install path
                    // taken — retract the tray item.
                    UpdateDownloadCompleteReceiver
                        .cancelInstallNotification(appContext)
                } else {
                    updateStateFlow.value = updateStateFlow.value.copy(
                        errorMessage = "Could not open the Android installer for the downloaded APK."
                    )
                }
            }
        }
    }

    fun onUpdateNowClicked() {
        val state = updateStateFlow.value
        val current = state.availableUpdate ?: return
        if (state.isPreparingUpdate || state.isDownloading) return

        val readyFile = downloadedApkFile
        if (state.pendingInstallReady && readyFile != null && readyFile.exists()) {
            if (AppUpdateManager.canInstallPackages(appContext)) {
                // R4-D-U5: the old code fired triggerSync (async, un-awaited) and
                // opened the installer on the next line, so the install could
                // replace the app before the counts reached the cloud. Await
                // the pre-install sync first (5s timeout), like onResumeInstallCheck.
                viewModelScope.launch {
                    // U-P3-3: re-validate before launching — the file may
                    // have corrupted since it was restored.
                    // Fix R3-U-P2-1 (Round 3): also compare the fingerprint
                    // — a same-versionCode republish leaves a stale file
                    // that isValidApkFile alone would still accept.
                    // Fix 129 (Round 8 P2-1): the checks stream a ~27MB
                    // file — never on Main.
                    val valid = withContext(Dispatchers.IO) {
                        AppUpdateManager.isValidApkFile(appContext, readyFile) &&
                            AppUpdateManager.matchesExpectedRelease(readyFile, current, appContext)
                    }
                    if (!valid) {
                        handleDamagedDownloadedApk(current.versionCode)
                        return@launch
                    }
                    if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                        isSyncingFlow.value = true
                        try {
                            withTimeoutOrNull(5_000L) {
                                runCatching { repository.syncWithCloud() }
                            }
                        } finally {
                            isSyncingFlow.value = false
                        }
                    }
                    // Fix 129 (Round 8 P2-1): launchApkInstaller
                    // re-validates (ZIP + package + signature) — off Main.
                    val launched = withContext(Dispatchers.IO) {
                        AppUpdateManager.launchApkInstaller(appContext, readyFile)
                    }
                    if (launched) {
                        UpdateDownloadCompleteReceiver
                            .cancelInstallNotification(appContext)
                    } else {
                        updateStateFlow.value = state.copy(
                            errorMessage = "Could not open the Android installer. Please try again."
                        )
                    }
                }
            } else {
                updateStateFlow.value = state.copy(
                    needsInstallPermission = true,
                    errorMessage = null
                )
                AppUpdateManager.openInstallUnknownAppsSettings(appContext)
            }
            return
        }

        startDownloadObservation(current, isResume = false)
    }

    // Round 1 U-P2-5: observes the DownloadManager download for [current],
    // re-attaching to an in-progress one when the app was killed mid-download.
    // [isResume] skips the pre-install sync (it already ran when the user
    // first tapped "Update now") and shows "Resuming download...".
    private fun startDownloadObservation(current: AppUpdateInfo, isResume: Boolean) {
        // Round 32 Area A F1: begin the generation
        // synchronously, before the async pre-download
        // sync — a cancel in that window marks this
        // exact download.
        val generation =
            AppUpdateManager.beginDownloadGeneration()
        activeDownloadGeneration = generation
        // Round 33 Area A F2: never overwrite a live
        // observation job without cancelling it — the
        // orphaned collector kept running (installer
        // twice, its Failed handling lost).
        activeDownloadJob?.cancel()
        // Round 34 Area A F4: this observation's
        // owner token; the superseded job's
        // completion release is then a no-op.
        val claimToken = downloadObservationClaim.claim()
        activeDownloadClaimToken = claimToken
        val observationJob = viewModelScope.launch {
            if (!isResume) {
                updateStateFlow.value = updateStateFlow.value.copy(
                    isPreparingUpdate = true,
                    isDownloading = false,
                    downloadProgress = null,
                    downloadStatusText = "Syncing your counts to cloud...",
                    needsInstallPermission = false,
                    pendingInstallReady = false,
                    errorMessage = null
                )

                // Mandatory pre-install Firestore batch sync before starting download/install
                if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                    isSyncingFlow.value = true
                    try {
                        withTimeoutOrNull(10_000L) { repository.syncWithCloud() }
                    } finally {
                        isSyncingFlow.value = false
                    }
                }

            }

            updateStateFlow.value = updateStateFlow.value.copy(
                isPreparingUpdate = false,
                isDownloading = true,
                downloadProgress = null,
                downloadStatusText = if (isResume) "Resuming download..." else "Starting download..."
            )

            AppUpdateManager.downloadApk(
                appContext, current, generation
            ).collect { downloadState ->
                when (downloadState) {
                    is ApkDownloadState.Downloading -> {
                        activeDownloadId = downloadState.downloadId
                        // U-P3-2: bytes are flowing, so the download works —
                        // any earlier consecutive-failure count is wiped.
                        forcedDownloadFailures = 0
                        updateStateFlow.value = updateStateFlow.value.copy(
                            isDownloading = true,
                            downloadProgress = downloadState.progress,
                            downloadStatusText = AppUpdateManager.formatDownloadProgressText(
                                downloadState.bytesDownloaded,
                                downloadState.totalBytes
                            )
                        )
                    }

                    is ApkDownloadState.ReadyToInstall -> {
                        activeDownloadId = null
                        downloadedApkFile = downloadState.apkFile
                        forcedDownloadFailures = 0
                        updateStateFlow.value = updateStateFlow.value.copy(
                            isDownloading = false,
                            downloadProgress = 1f,
                            downloadStatusText = "Download complete. Opening installer...",
                            needsInstallPermission = false,
                            pendingInstallReady = true,
                            showDialog = true,
                            errorMessage = null
                        )
                        // Sync once more before the installer opens, so the latest counts are on the server before the update restarts the app. A failed sync must never block the installer.
            withTimeoutOrNull(5_000L) { runCatching { repository.syncWithCloud() } }
            // Fix 129 (Round 8 P2-1): launchApkInstaller re-validates
            // (ZIP + package + signature) — off Main.
            val launched = withContext(Dispatchers.IO) {
                AppUpdateManager.launchApkInstaller(appContext, downloadState.apkFile)
            }
                        if (launched) {
                            UpdateDownloadCompleteReceiver
                                .cancelInstallNotification(appContext)
                        } else {
                            updateStateFlow.value = updateStateFlow.value.copy(
                                errorMessage = "Could not open the Android installer for this APK."
                            )
                        }
                    }

                    is ApkDownloadState.NeedsInstallPermission -> {
                        activeDownloadId = null
                        downloadedApkFile = downloadState.apkFile
                        updateStateFlow.value = updateStateFlow.value.copy(
                            isDownloading = false,
                            downloadProgress = 1f,
                            downloadStatusText = "Download complete",
                            needsInstallPermission = true,
                            pendingInstallReady = true,
                            errorMessage = null
                        )
                        AppUpdateManager.openInstallUnknownAppsSettings(appContext)
                    }

                    is ApkDownloadState.Failed -> {
                        activeDownloadId = null
                        downloadedApkFile = null
                        // U-P3-1: a paused (resumable) failure keeps its
                        // partial file — the retry re-attaches to the same
                        // DownloadManager download. Only a dead download
                        // gets its partial file cleaned up.
                        if (!downloadState.resumable) {
                            AppUpdateManager.cleanupPartialApkFiles(appContext, current.versionCode)
                        }
                        // U-P3-2: a forced update whose download keeps
                        // failing (bad apkUrl, dead server) used to trap the
                        // user on a dialog with no Later, no Cancel and no
                        // minimise — the app was unusable until the owner
                        // fixed version.json. After 2 consecutive failures
                        // for the same forced version, the dialog gets an
                        // escape hatch for this session: the user can dismiss
                        // it and keep counting. The next cold start re-arms
                        // the forced dialog, so a fixed release still lands.
                        var escapeAvailable = updateStateFlow.value.forcedEscapeAvailable
                        if (current.isForced) {
                            if (forcedFailureVersionCode != current.versionCode) {
                                forcedFailureVersionCode = current.versionCode
                                forcedDownloadFailures = 0
                            }
                            forcedDownloadFailures++
                            if (forcedDownloadFailures >= 2) {
                                escapeAvailable = true
                            }
                        }
                        updateStateFlow.value = updateStateFlow.value.copy(
                            isPreparingUpdate = false,
                            isDownloading = false,
                            downloadProgress = null,
                            downloadStatusText = null,
                            needsInstallPermission = false,
                            forcedEscapeAvailable = escapeAvailable,
                            pendingInstallReady = false,
                            errorMessage = downloadState.message
                        )
                    }
                }
            }
        }
        activeDownloadJob = observationJob
        observationJob.invokeOnCompletion {
            // Round 33 Area A F2: clear the job slot
            // only if this job is still the current
            // observation (a replacement owns it now).
            if (activeDownloadJob === observationJob) {
                activeDownloadJob = null
                if (activeDownloadClaimToken ==
                    claimToken
                ) {
                    activeDownloadClaimToken = null
                }
            }
            // Round 34 Area A F4: token release — a
            // superseded job cannot free the live
            // observation's claim.
            downloadObservationClaim.release(claimToken)
        }
    }

    // Round 1 U-P2-5: the user killed the app mid-download, the download kept
    // running in DownloadManager, but reopening the app showed no progress at
    // all — it looked like the download never started. Re-attach the UI to the
    // in-progress download so progress shows again. Completed downloads are
    // handled by restoreDownloadedApkIfReady; this only covers RUNNING / PAUSED
    // / PENDING ones.
    private fun resumeInProgressDownloadIfAny(update: AppUpdateInfo) {
        val state = updateStateFlow.value
        if (state.pendingInstallReady || state.isDownloading || state.isPreparingUpdate) return
        if (downloadedApkFile != null) return
        if (activeDownloadJob?.isActive == true) return
        // Round 33 Area A F2: claim SYNCHRONOUSLY,
        // before the async probe — the check-then-
        // launch window let two resumes both start
        // collectors for the same download.
        // Round 34 Area A F4: keep the probe's own
        // token — its miss must not release a live
        // observation started during the probe.
        val probeToken =
            downloadObservationClaim.tryClaim() ?: return
        viewModelScope.launch {
            // Fix 316 (BUG-9): the nested launch escapes the outer BUG-1 try
            // in checkForAppUpdate, so guard it here — a DataStore throw
            // must never crash the app on Home entry.
            val resumed = runCatching {
                if (activeDownloadJob?.isActive == true) {
                    // A user-started observation landed
                    // during the probe; it owns the claim.
                    true
                } else if (AppUpdateManager.findResumableDownloadId(appContext) > 0L) {
                    startDownloadObservation(update, isResume = true)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (!resumed) {
                // Nothing to resume (or the probe
                // failed): release the probe's claim
                // so a later check can retry. Token-
                // fenced: if a live observation took
                // the claim during the probe, this is
                // a no-op and its claim stands.
                downloadObservationClaim.release(
                    probeToken
                )
            }
        }
    }

    fun dismissMilestoneBadgeCelebration() {
        val badge = pendingMilestoneBadgeFlow.value ?: return
        MilestoneBadgeManager.markBadgeCelebrated(appContext, currentUserId, badge.tier)
        pendingMilestoneBadgeFlow.value = MilestoneBadgeManager.getPendingCelebrationBadge(
            context = appContext,
            userId = currentUserId,
            mainDuroodTotalCount = uiState.value.totalCount
        )
        badgeRefreshTickFlow.value = badgeRefreshTickFlow.value + 1
    }

    fun dismissGroupCelebrationPopup() {
        val current = pendingGroupCelebrationFlow.value ?: return
        GroupCelebrationStore.markSeen(appContext, currentUserId, current.id)
        reloadUserGroupsAndCelebrations()
    }

    /**
     * Scopes ONE live single-document Firestore snapshot listener strictly to [groupId] while Group Detail is open,
     * flushes the current member's pending counts immediately if needed, and refreshes the group document on open.
     */
    fun openGroupDetail(groupId: String) {
        // Round 9 Area A P1: opening detail during delete
        // attached the single-doc listener + refresh/flush
        // jobs after the delete's cancel snapshot.
        if (deleteInFlight) return
        if (groupId.isBlank()) return
        // Round 7 Area B P3 (detail membership verify): a
        // detail route for a group this user is not a member
        // of (stale navigation, removed elsewhere, another
        // account's group on this phone) must not attach the
        // listener, refresh-merge the group into the
        // registry, or load member histories. Membership is
        // judged on the fresh registry copy for THIS user.
        val isMember = GroupRepository.getGroupsForUser(appContext, currentUserId)
            .any { it.id == groupId }
        if (!isMember) {
            statusMessageFlow.value =
                "This group is only available to its members."
            return
        }
        openGroupIdFlow.value = groupId
        attachOpenGroupSingleDocListener(groupId)
        openGroupRefreshJob?.cancel()
        openGroupRefreshJob = viewModelScope.launch {
            try {
                performOpenGroupRefresh(groupId, reason = "open_refresh", forceCloudFlush = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainViewModel", "Group detail refresh failed", e)
            }
        }
        // Fix 314: load every member's daily record so the detail screen
        // can sum Week / Month / Custom periods.
        loadGroupPeriodHistories(groupId)
    }

    /**
     * Detaches the screen-scoped single-document listener immediately when Group Detail closes,
     * and flushes any unsent pending batch cleanly without keeping background listeners or polling alive.
     */
    fun closeGroupDetail(groupId: String) {
        if (openGroupListenerGroupId == groupId || openGroupIdFlow.value == groupId) {
            openGroupIdFlow.value = null
            // Fix 139 (Round 9 L1-P1-3): do NOT cancel the debounced
            // flush on close — the old cancel threw away taps made just
            // before leaving the screen, and the close flush below ran
            // with forceCloudFlush=false so it only flushed the
            // in-memory flag. Leaving the screen must never lose counts:
            // the debounced job still fires (its guard is dirty-flag
            // based now) and the close flush forces the push.
            openGroupRefreshJob?.cancel()
            openGroupRefreshJob = null
            isGroupRefreshingFlow.value = false
            openGroupListenerRemover?.invoke()
            openGroupListenerRemover = null
            openGroupListenerGroupId = null
            // Fix 323 Item A: do NOT cancel the period-histories load
            // here (Fix 314 did) — the Group History screen opens FROM
            // the detail screen, so closing the detail can cancel a load
            // the history route just started, and nothing restarts it.
            // The load is idempotent and keyed by groupId; the listener
            // and flush cleanup above is unchanged.
            // Fix 322 Step 5: do NOT clear the histories here — the
            // Group History screen opens from the detail screen and
            // would otherwise re-fetch from scratch behind a
            // full-screen spinner. The last-loaded histories stay
            // (keyed by groupId; loadGroupPeriodHistories only reuses
            // them when the group matches, and the reload on entry
            // refreshes them in the background).
            launchTracked {
                flushPendingCountsForGroup(groupId, reason = "close_flush", forceCloudFlush = true)
            }
        }
    }

    // Fix 320 (9 Dec 2026): opens a member's GROUP-ONLY Durood history
    // inside a group. Group-members only: the viewer must be a member
    // of the group (checked here against the local registry) and the
    // member must belong to it; the Firestore rules enforce the same
    // check server-side, so a non-member can never read another
    // member's history even by forging the route. Tapping yourself
    // reads this group's own daily ledger (local, no network, always
    // fresh) — never the personal Room history.
    // Fix 324 Item 2: after a (re-)join the per-user ledger is empty
    // (cleared on join) — the member's older group days live only in
    // their member_history doc.
    // Fix 326 F1: MERGE the two sources instead of picking one —
    // the all-or-nothing fallback hid the viewer's legit pre-cutover
    // days from Group history the moment the ledger went non-empty
    // (Yesterday read 12 instead of 21). Max per day
    // (Round 15 P2-4), explicit-reduce markers excepted.
    // One extra doc read per self load (the price of the
    // merge); creation-guarded like every other doc read. A fetch
    // failure returns the ledger days alone (best-effort; the next
    // load retries) rather than showing a stale or partial view.
    // Round 3 Area B P3-15: second value = the self-doc fetch
    // succeeded. A failed self fetch is NOT a clean load — the
    // period-celebration judge must not treat ledger-only days as
    // the complete self history.
    private suspend fun selfGroupDaysWithDocFallback(
        group: com.example.groups.GroupItem,
        groupId: String,
        // Round 25 Area B P3: the actor bound by the
        // caller. This helper had NO actor fence — the
        // self member-history path fetched and merged the
        // previous account's doc/ledger after an auth
        // switch under the live VM and published it.
        actorUserId: String = currentUserId
    ): Pair<Map<String, Long>, Boolean> {
        if (!groupActorStillCurrent(actorUserId)) {
            return emptyMap<String, Long>() to false
        }
        val docResult = GroupRepository.fetchMemberHistory(appContext, groupId, actorUserId)
        // Round 25: an auth switch during the fetch shows
        // nothing — never the previous account's days.
        if (!groupActorStillCurrent(actorUserId)) {
            return emptyMap<String, Long>() to false
        }
        // Round 22 Area B P3: re-read the FRESH group/member
        // and ledger AFTER the fetch. The captured group row
        // predates any taps landed during the fetch, and
        // sanitizing the merge against its stale aggregates
        // capped today/lifetime to the pre-tap values,
        // cutting those taps from the displayed history.
        // Round 25: fresh = getGroupsForUser under the
        // actor (member + not-deleted-for-user), never the
        // retained userGroupsFlow copy or the captured
        // group — a viewer removed / group deleted during
        // the fetch shows nothing, no captured fallback.
        val freshGroup = GroupRepository
            .getGroupsForUser(appContext, actorUserId)
            .firstOrNull { it.id == groupId }
        if (freshGroup == null ||
            freshGroup.type != GroupType.MAIN_DUROOD
        ) {
            return emptyMap<String, Long>() to docResult.isSuccess
        }
        val effectiveGroup = freshGroup
        val selfMember = effectiveGroup.members
            .firstOrNull { it.userId == actorUserId }
        if (selfMember == null) {
            return emptyMap<String, Long>() to docResult.isSuccess
        }
        // P2-10: days before this member JOINED never show either —
        // group history starts at joining, not at group creation.
        val selfJoinedAt = selfMember?.joinedAtMillis ?: 0L
        val ledgerDays = filterDaysFromGroupAndJoin(
            GroupRepository.readGroupDailyLedgerForGroup(appContext, groupId, actorUserId),
            effectiveGroup.createdAtMillis, selfJoinedAt
        )
        val docDays = docResult.getOrNull()
            ?.let {
                filterDaysFromGroupAndJoin(
                    it.days, effectiveGroup.createdAtMillis, selfJoinedAt
                )
            } ?: emptyMap()
        // Round 15 P2-4: max per day; an explicit-reduce
        // marker is the only day allowed below the max.
        // P3-15: future days drop even with no member row
        // to sanitize against.
        val days = if (selfMember != null) {
            sanitizedSelfGroupDaysMerge(
                ledgerDays, docDays,
                GroupRepository.readPendingHistoryReduceDays(
                    appContext, groupId, actorUserId
                ),
                selfMember
            )
        } else {
            dropFutureGroupDays(
                mergeSelfGroupDays(
                    ledgerDays, docDays,
                    GroupRepository.readPendingHistoryReduceDays(
                        appContext, groupId, actorUserId
                    )
                )
            )
        }
        return days to docResult.isSuccess
    }

    fun openMemberHistory(groupId: String, memberId: String) {
        if (groupId.isBlank() || memberId.isBlank()) return
        if (deleteInFlight) {
            // Settle, never wedge isLoading (Round 9 Area A P2).
            memberHistoryLoadGeneration++
            memberHistoryStateFlow.value = MemberHistoryUiState(
                groupId = groupId,
                memberId = memberId,
                displayName = "",
                days = emptyList(),
                dailyTarget = 0,
                isLoading = false,
                errorMessage = "Account deletion in progress — please wait."
            )
            return
        }
        val loadGeneration = ++memberHistoryLoadGeneration
        // Round 25 Area B P3: bind the actor and fence
        // EVERY stage on it. The self path had no actor
        // fence at all (entry instant-ledger render,
        // background doc merge, empty-ledger fallback):
        // an auth switch under the live VM re-opened /
        // retried / merged the PREVIOUS account's self
        // history and published it under the new account.
        // Blocked publishes carry NO name and NO days —
        // the old blocked state still carried the
        // member's display name.
        val actorUserId = currentUserId
        fun showMembersOnly() {
            memberHistoryStateFlow.value = MemberHistoryUiState(
                groupId = groupId,
                memberId = memberId,
                displayName = "",
                days = emptyList(),
                dailyTarget = 0,
                isLoading = false,
                errorMessage = "This history is only available to group members."
            )
        }
        if (!groupActorStillCurrent(actorUserId)) {
            showMembersOnly()
            return
        }
        // Round 25: entry roster is the FRESH registry
        // read for the actor (member + not-deleted), not
        // the retained userGroupsFlow copy, which can
        // still list a removed viewer/member.
        val group = GroupRepository.getGroupsForUser(appContext, actorUserId)
            .firstOrNull { it.id == groupId }
        val member = group?.members?.firstOrNull { it.userId == memberId }
        val isViewerMember = group?.members?.any { it.userId == actorUserId } == true
        if (group == null || member == null || !isViewerMember ||
            group.type != GroupType.MAIN_DUROOD
        ) {
            showMembersOnly()
            return
        }
        val displayName = boundedTrimmedName(member.displayName, "Friend")
        if (memberId == actorUserId) {
            // Fix 320: own GROUP history only — this group's daily
            // ledger, never the local Room personal rows.
            // Fix 321: drop days before the group was created — a
            // ledger written on the old build can carry personal days
            // from before the group existed; they never show here.
            // Fix 322 Step 5: seed today's missing delta first, so
            // your own history shows the counts added on the old build.
            GroupRepository.seedGroupDailyLedgerTodayIfMissing(appContext, groupId, group, actorUserId)
            val ledgerDays = sanitizeGroupMemberDays(
                filterDaysFromGroupAndJoin(
                    GroupRepository.readGroupDailyLedgerForGroup(appContext, groupId, actorUserId),
                    group.createdAtMillis, member.joinedAtMillis
                ),
                member
            )
            if (ledgerDays.isNotEmpty()) {
                val days = ledgerDays.entries.map { (dateKey, count) ->
                    DailyCountEntity(
                        userId = memberId,
                        dateKey = dateKey,
                        count = count,
                        pendingSync = false,
                        dailyTarget = uiState.value.dailyTarget
                    )
                }.sortedByDescending { it.dateKey }
                memberHistoryStateFlow.value = MemberHistoryUiState(
                    groupId = groupId,
                    memberId = memberId,
                    displayName = displayName,
                    days = days,
                    dailyTarget = uiState.value.dailyTarget,
                    isLoading = false,
                    errorMessage = null
                )
                // Fix 326 F1: the ledger holds only post-migration
                // days — the doc may still hold legit pre-cutover
                // days. Fetch and merge in the background (max
                // per day, Round 15 P2-4); the state updates only if the
                // merge differs from the displayed days, and only
                // while this history
                // is still open — the instant ledger render above
                // stays the first paint. The ledger is re-read here
                // (not the captured copy): the viewer may have tapped
                // since this screen opened, and the merged state must
                // never overwrite fresh ledger days with stale ones.
                launchTracked(onAborted = {
                    // Round 25: instant render stands only
                    // while the actor is still current; a
                    // switch clears the retained self days.
                    if (loadGeneration == memberHistoryLoadGeneration &&
                        !groupActorStillCurrent(actorUserId)
                    ) {
                        showMembersOnly()
                    }
                }) {
                    if (!groupActorStillCurrent(actorUserId)) {
                        if (loadGeneration == memberHistoryLoadGeneration) {
                            showMembersOnly()
                        }
                        return@launchTracked
                    }
                    val rawDocDays = GroupRepository.fetchMemberHistory(appContext, groupId, actorUserId).getOrNull()
                        ?.days ?: emptyMap()
                    // Round 22 Area B P3: re-read the FRESH
                    // group/member after the fetch, not only
                    // the fresh ledger. Sanitizing against
                    // the member row captured at open capped
                    // the merge to pre-tap aggregates, so
                    // taps landed during the fetch were cut
                    // from the displayed history. A fresh
                    // group that no longer lists the viewer
                    // (left/removed mid-fetch) never gets
                    // overwritten by this merge.
                    // Round 25: fresh = getGroupsForUser
                    // under the actor fence, never the
                    // retained flow / captured group; any
                    // doubt clears the retained instant
                    // render instead of leaving it standing.
                    val freshGroup = if (groupActorStillCurrent(actorUserId)) {
                        GroupRepository.getGroupsForUser(appContext, actorUserId)
                            .firstOrNull { it.id == groupId }
                    } else {
                        null
                    }
                    val freshMember = freshGroup
                        ?.takeIf { it.type == GroupType.MAIN_DUROOD }
                        ?.members
                        ?.firstOrNull { it.userId == actorUserId }
                    if (freshGroup == null || freshMember == null) {
                        if (loadGeneration == memberHistoryLoadGeneration) {
                            showMembersOnly()
                        }
                        return@launchTracked
                    }
                    val effectiveGroup = freshGroup
                    val docDays = filterDaysFromGroupAndJoin(
                        rawDocDays, effectiveGroup.createdAtMillis,
                        freshMember.joinedAtMillis
                    )
                    val freshLedgerDays = filterDaysFromGroupAndJoin(
                        GroupRepository.readGroupDailyLedgerForGroup(appContext, groupId, actorUserId),
                        effectiveGroup.createdAtMillis,
                        freshMember.joinedAtMillis
                    )
                    // Round 7 P3: generation guard — a close /
                    // reopen (even of the same member) or an
                    // account switch supersedes this merge;
                    // group/member equality alone let the stale
                    // merge overwrite the fresh screen.
                    if (loadGeneration != memberHistoryLoadGeneration) return@launchTracked
                    if (!groupActorStillCurrent(actorUserId)) {
                        showMembersOnly()
                        return@launchTracked
                    }
                    val merged = sanitizedSelfGroupDaysMerge(
                        freshLedgerDays, docDays,
                        GroupRepository.readPendingHistoryReduceDays(
                            appContext, groupId, actorUserId
                        ),
                        freshMember
                    )
                    // Round 22 Area B P3: compare against the
                    // DISPLAYED days, not the fresh ledger —
                    // taps during the fetch change the ledger
                    // without the doc adding anything, and
                    // the old merged != freshLedger check then
                    // left the stale instant render on screen.
                    val current = memberHistoryStateFlow.value
                    if (current != null && current.groupId == groupId && current.memberId == memberId &&
                        merged != current.days.associate { it.dateKey to it.count }
                    ) {
                        val mergedDays = merged.entries.map { (dateKey, count) ->
                            DailyCountEntity(
                                userId = memberId,
                                dateKey = dateKey,
                                count = count,
                                pendingSync = false,
                                dailyTarget = uiState.value.dailyTarget
                            )
                        }.sortedByDescending { it.dateKey }
                        memberHistoryStateFlow.value = current.copy(
                            days = mergedDays,
                            // Fresh row name, never the
                            // captured-at-open name.
                            displayName = boundedTrimmedName(
                                freshMember.displayName, "Friend"
                            )
                        )
                    }
                }
                return
            }
            // Fix 324 Item 2: ledger empty (a fresh re-join clears it)
            // — fall back to the self member_history doc so the old day
            // rows don't vanish from the self view. The fetch runs in
            // a coroutine; the screen shows loading until it lands.
            memberHistoryStateFlow.value = MemberHistoryUiState(
                groupId = groupId,
                memberId = memberId,
                displayName = displayName,
                days = emptyList(),
                dailyTarget = uiState.value.dailyTarget,
                isLoading = true,
                errorMessage = null
            )
            launchTracked(
                onAborted = {
                    if (loadGeneration == memberHistoryLoadGeneration) {
                        if (!groupActorStillCurrent(actorUserId)) {
                            showMembersOnly()
                        } else {
                            memberHistoryStateFlow.value =
                                memberHistoryStateFlow.value?.copy(
                                    isLoading = false,
                                    errorMessage =
                                        "Could not load history. Check your connection and try again."
                                )
                        }
                    }
                }
            ) {
                val fallbackDays = selfGroupDaysWithDocFallback(
                    group, groupId, actorUserId
                ).first
                if (loadGeneration != memberHistoryLoadGeneration) return@launchTracked
                // Round 25: publish only under the actor
                // fence + fresh roster; doubt clears to
                // members-only (no name, no days).
                val freshGroup = if (groupActorStillCurrent(actorUserId)) {
                    GroupRepository.getGroupsForUser(appContext, actorUserId)
                        .firstOrNull { it.id == groupId }
                } else {
                    null
                }
                val freshMember = freshGroup
                    ?.takeIf { it.type == GroupType.MAIN_DUROOD }
                    ?.members
                    ?.firstOrNull { it.userId == actorUserId }
                if (freshMember == null) {
                    showMembersOnly()
                    return@launchTracked
                }
                val days = fallbackDays.entries.map { (dateKey, count) ->
                    DailyCountEntity(
                        userId = memberId,
                        dateKey = dateKey,
                        count = count,
                        pendingSync = false,
                        dailyTarget = uiState.value.dailyTarget
                    )
                }.sortedByDescending { it.dateKey }
                memberHistoryStateFlow.value = MemberHistoryUiState(
                    groupId = groupId,
                    memberId = memberId,
                    displayName = boundedTrimmedName(
                        freshMember.displayName, "Friend"
                    ),
                    days = days,
                    dailyTarget = uiState.value.dailyTarget,
                    isLoading = false,
                    errorMessage = null
                )
            }
            return
        }
        memberHistoryStateFlow.value = MemberHistoryUiState(
            groupId = groupId,
            memberId = memberId,
            displayName = displayName,
            days = emptyList(),
            dailyTarget = 0,
            isLoading = true,
            errorMessage = null
        )
        launchTracked(
            onAborted = {
                if (loadGeneration == memberHistoryLoadGeneration) {
                    if (!groupActorStillCurrent(actorUserId)) {
                        showMembersOnly()
                    } else {
                        memberHistoryStateFlow.value =
                            memberHistoryStateFlow.value?.copy(
                                isLoading = false,
                                errorMessage =
                                    "Could not load history. Check your connection and try again."
                            )
                    }
                }
            }
        ) {
            val result = GroupRepository.fetchMemberHistory(appContext, groupId, memberId)
            if (loadGeneration != memberHistoryLoadGeneration) return@launchTracked
            // Round 23 Area B F2: re-read the FRESH group
            // after the fetch — the group/member captured
            // at open predates a removal landed during the
            // fetch, and the old code still displayed the
            // removed member's days sanitized against the
            // stale row. The registry re-read
            // (getGroupsForUser) also drops a group the
            // viewer left/was removed from or deleted
            // locally; an account switch mid-fetch shows
            // nothing either. No fresh viewer/member
            // roster = no display, whatever the fetch
            // returned.
            val freshGroup = if (groupActorStillCurrent(actorUserId)) {
                GroupRepository.getGroupsForUser(appContext, actorUserId)
                    .firstOrNull { it.id == groupId }
            } else {
                null
            }
            val freshMember = freshGroup?.members
                ?.firstOrNull { it.userId == memberId }
            if (freshGroup == null || freshMember == null ||
                freshGroup.type != GroupType.MAIN_DUROOD ||
                freshGroup.members.none { it.userId == actorUserId }
            ) {
                showMembersOnly()
                return@launchTracked
            }
            result.fold(
                onSuccess = { doc ->
                    // Fix 321 creation-date guard + Round 23
                    // F2: filter/sanitize against the FRESH
                    // group/member, never the captured row.
                    val freshDays = freshOtherMemberHistoryDays(
                        freshGroup, actorUserId, memberId, doc.days
                    )
                    if (freshDays == null) {
                        showMembersOnly()
                    } else {
                        val days = freshDays.entries.map { (dateKey, count) ->
                            DailyCountEntity(
                                userId = memberId,
                                dateKey = dateKey,
                                count = count,
                                pendingSync = false,
                                dailyTarget = doc.dailyTarget
                            )
                        }
                        memberHistoryStateFlow.value = MemberHistoryUiState(
                            groupId = groupId,
                            memberId = memberId,
                            // Round 25: fresh roster name
                            // only — the doc/captured name
                            // is stale after a rename.
                            displayName = boundedTrimmedName(
                                freshMember.displayName, "Friend"
                            ),
                            days = days,
                            dailyTarget = doc.dailyTarget,
                            isLoading = false,
                            errorMessage = null
                        )
                    }
                },
                onFailure = { err ->
                    memberHistoryStateFlow.value = MemberHistoryUiState(
                        groupId = groupId,
                        memberId = memberId,
                        displayName = boundedTrimmedName(
                            freshMember.displayName, "Friend"
                        ),
                        days = emptyList(),
                        dailyTarget = 0,
                        isLoading = false,
                        errorMessage = err.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "Could not load history. Check your connection and try again."
                    )
                }
            )
        }
    }

    fun closeMemberHistory() {
        memberHistoryLoadGeneration++
        memberHistoryStateFlow.value = null
    }

    // Fix 320 (9 Dec 2026): mirrors this member's GROUP-ONLY daily
    // ledger into one group (groups/{groupId}/member_history/{userId})
    // so the other members can open it. Best-effort — a failure is
    // silent; the next sync retries it. Only MAIN_DUROOD groups
    // (custom-zikr groups have no daily history). The personal (main)
    // Durood history is never mirrored.
    private suspend fun pushMemberHistoryForGroup(groupId: String) {
        // Round 2 Area B P1-1/P2-11: ONE mirror implementation in
        // the repository (refresh-aggregates-first + max(local,
        // doc-implied) cap), shared with the background flush — the
        // ViewModel copy diverged and could trim legit doc days
        // against stale local aggregates.
        GroupRepository.mirrorMemberHistoryForGroup(
            context = appContext,
            userId = currentUserId,
            groupId = groupId,
            fallbackDisplayName = fallbackDisplayName
        )
    }

    private suspend fun pushMemberHistoryForAllGroups() {
        val groups = runCatching { GroupRepository.getGroupsForUser(appContext, currentUserId) }.getOrNull() ?: return
        groups.filter { it.type == GroupType.MAIN_DUROOD }.forEach { pushMemberHistoryForGroup(it.id) }
    }

    // Fix 320 (9 Dec 2026): loads every member's GROUP-ONLY daily
    // record for the open group, so the detail screen can sum Week /
    // Month / Custom periods. Self comes from this group's own daily
    // ledger (local, always fresh, no network — works offline); other
    // members come from their member_history docs (group-members only).
    // The other members are fetched IN PARALLEL — the old sequential
    // loop waited up to 8 s per member on slow data. A failed member
    // keeps the others — the screen shows Retry instead of an empty
    // list. The last-loaded totals stay on screen while reloading, so
    // the card never blanks to a full-card spinner.
    fun loadGroupPeriodHistories(groupId: String, force: Boolean = false) {
        if (groupId.isBlank()) return
        // 27 Dec 2026 (owner bug: Group history spinner
        // ghoomta raha, history nahi aayi): detail open
        // starts this load and the history route started
        // it AGAIN, cancelling the in-flight fetch and
        // re-fetching up to 512 member docs from zero —
        // in a big active group the screen spun for
        // minutes. Same group already loading = let it
        // finish; same group loaded moments ago = reuse.
        // Retry (force) always reloads.
        if (!force) {
            val current = groupPeriodHistoriesFlow.value
            if (current.groupId == groupId) {
                if (current.isLoading &&
                    openGroupPeriodHistoriesJob?.isActive == true
                ) {
                    return
                }
                if (!current.isLoading &&
                    current.errorMessage == null &&
                    current.histories.isNotEmpty() &&
                    System.currentTimeMillis() - current.loadedAtMillis <
                    GROUP_PERIOD_HISTORIES_REUSE_MS
                ) {
                    return
                }
            }
        }
        // Round 24 Area B P3: bind the actor at entry and
        // fence every stage on it (see groupActorStillCurrent)
        // — this load had NO actor fence, so an auth switch
        // under the live VM still fetched, retained and
        // published the previous account's period histories
        // (and judged its celebration) under the new account.
        val actorUserId = currentUserId
        if (deleteInFlight) {
            // Round 9 Area A P1/P2: no load during delete, and
            // never leave isLoading wedged behind it. Round 24:
            // retained histories are re-judged against the
            // FRESH roster (getGroupsForUser) — a removed
            // member's/viewer's retained days never survive
            // even this no-load path; absence clears.
            val previous = groupPeriodHistoriesFlow.value
            val freshGroup = if (groupActorStillCurrent(actorUserId)) {
                GroupRepository.getGroupsForUser(appContext, actorUserId)
                    .firstOrNull { it.id == groupId }
            } else {
                null
            }
            groupPeriodHistoriesFlow.value = previous.copy(
                groupId = groupId,
                histories = if (previous.groupId == groupId) {
                    freshPeriodHistories(
                        previous.histories, freshGroup, actorUserId
                    ) ?: emptyMap()
                } else {
                    emptyMap()
                },
                isLoading = false
            )
            return
        }
        if (!groupActorStillCurrent(actorUserId)) {
            // Switched before the load even starts: cancel
            // any in-flight load and CLEAR retained
            // histories — the route's absence handling
            // (auto-back) owns what happens next.
            groupPeriodHistoriesGeneration++
            openGroupPeriodHistoriesJob?.cancel()
            openGroupPeriodHistoriesJob = null
            groupPeriodHistoriesFlow.value =
                GroupPeriodHistoriesUiState(groupId = groupId)
            return
        }
        val loadGeneration = ++groupPeriodHistoriesGeneration
        openGroupPeriodHistoriesJob?.cancel()
        openGroupPeriodHistoriesJob = viewModelScope.launch {
            // P2-9: a superseded load (another group opened, or a
            // retry) must never write its histories over the current
            // group's state. CancellationException from the fetches
            // propagates (repository rethrows it) instead of landing
            // here as a fake partial load.
            val thisJob = coroutineContext[Job]
            fun stillCurrent(): Boolean =
                thisJob?.isActive == true &&
                    openGroupPeriodHistoriesJob == thisJob &&
                    loadGeneration == groupPeriodHistoriesGeneration
            // Round 9 Area A P2: settle isLoading on cancel/
            // failure — a delete cancelling this load (or a
            // throw) left the history card spinning forever.
            // Generation (not isActive) decides ownership here:
            // a cancelled job is by definition not active, but
            // a superseded load must still not write state.
            fun settleLoading(error: String?) {
                if (loadGeneration == groupPeriodHistoriesGeneration &&
                    groupPeriodHistoriesFlow.value.groupId == groupId
                ) {
                    // Round 24 Area B P3: settling (cancel/
                    // failure) re-judges retained histories
                    // against the fresh roster + actor — the
                    // old settle kept whatever was retained
                    // at load start, removed member/viewer
                    // included. Absence/switch clears (and
                    // drops the error: retry is not owed to
                    // a non-member).
                    val freshGroup =
                        if (groupActorStillCurrent(actorUserId)) {
                            GroupRepository.getGroupsForUser(
                                appContext, actorUserId
                            ).firstOrNull { it.id == groupId }
                        } else {
                            null
                        }
                    val retained = freshPeriodHistories(
                        groupPeriodHistoriesFlow.value.histories,
                        freshGroup, actorUserId
                    )
                    groupPeriodHistoriesFlow.value =
                        if (retained == null) {
                            GroupPeriodHistoriesUiState(groupId = groupId)
                        } else {
                            groupPeriodHistoriesFlow.value.copy(
                                histories = retained,
                                isLoading = false,
                                errorMessage = error
                            )
                        }
                }
            }
            // Round 24: absence/switch mid-load clears the
            // retained histories instead of leaving them
            // merged on screen; the history route auto-backs
            // when the group is absent for the viewer.
            fun clearHistories() {
                if (loadGeneration == groupPeriodHistoriesGeneration) {
                    groupPeriodHistoriesFlow.value =
                        GroupPeriodHistoriesUiState(groupId = groupId)
                }
            }
            fun actorFencePassed(): Boolean {
                if (groupActorStillCurrent(actorUserId)) return true
                clearHistories()
                return false
            }
            try {
            // Round 24 Area B P3: the roster is read FRESH
            // from getGroupsForUser on every attempt — never
            // userGroupsFlow (stale after a removal the reload
            // has not landed, or retained across an auth
            // switch whose reload is actor-blocked) and never
            // getGroupById (the raw registry copy: it returns
            // groups deleted-for-this-user and groups whose
            // roster no longer lists the viewer, so retained
            // histories loaded for a removed viewer).
            // getGroupsForUser is also the registry the flow
            // itself is filled from, so its aggregates are
            // never older than the flow copy Fix 323 read.
            var attempt = 0
            while (true) {
                if (!actorFencePassed()) return@launch
                val group = GroupRepository
                    .getGroupsForUser(appContext, actorUserId)
                    .firstOrNull { it.id == groupId }
                // Round 7 P3: histories load only for a group
                // this user actually belongs to (see
                // openGroupDetail) — a non-member load fetched
                // every member's doc against the rules and
                // rendered the denial as a partial history.
                // Absence here = removed/left/deleted-for-user:
                // clear, never retain.
                if (group == null || group.type != GroupType.MAIN_DUROOD) {
                    if (stillCurrent()) clearHistories()
                    return@launch
                }
                if (!stillCurrent()) return@launch
                val previous = groupPeriodHistoriesFlow.value
                // Round 24: retained histories are filtered to
                // the fresh member ids (and re-sanitized)
                // BEFORE the loading state publishes — a
                // removed member's days no longer ride the
                // reload (or a failed reload's settle).
                val previousHistories = if (previous.groupId == groupId) {
                    freshPeriodHistories(
                        previous.histories, group, actorUserId
                    ) ?: emptyMap()
                } else {
                    emptyMap()
                }
                groupPeriodHistoriesFlow.value = GroupPeriodHistoriesUiState(groupId = groupId, histories = previousHistories, isLoading = true)
                val histories = LinkedHashMap<String, MemberHistoryDoc>()
                var failures = 0
                val profile = runCatching { repository.getProfileOnce(actorUserId) }.getOrNull()
                if (!stillCurrent()) return@launch
                if (!actorFencePassed()) return@launch
                // Fix 322 Step 5: seed today's missing delta BEFORE reading
                // the ledger, so history shows the counts added on the old
                // build right away (not only after the next mirror push).
                GroupRepository.seedGroupDailyLedgerTodayIfMissing(appContext, groupId, group, actorUserId)
                val (selfDays, selfFetchOk) = selfGroupDaysWithDocFallback(group, groupId, actorUserId)
                // P3-15: self-fetch failure = not clean (see above).
                if (!selfFetchOk) failures++
                if (!stillCurrent()) return@launch
                // Round 24: viewer removed / auth switched
                // during the self fetch — clear and stop
                // before fetching everyone else's docs.
                if (!actorFencePassed()) return@launch
                if (GroupRepository.getGroupsForUser(appContext, actorUserId)
                        .none { it.id == groupId }
                ) {
                    clearHistories()
                    return@launch
                }
                histories[actorUserId] = MemberHistoryDoc(
                    userId = actorUserId,
                    displayName = boundedNonBlankOrNull(profile?.displayName) ?: fallbackDisplayName,
                    dailyTarget = profile?.dailyTarget ?: 0,
                    // Fix 321: creation-date guard (see openMemberHistory).
                    // Fix 324 Item 2: self-doc fallback — if the ledger is
                    // empty (fresh re-join), the doc's days fill the self
                    // view instead of showing nothing.
                    days = selfDays,
                    updatedAtMillis = System.currentTimeMillis()
                )
                // Round 14 Area B P3-5: dedupe members and
                // bound fetch parallelism — a large group
                // fired one unbounded history read per member
                // (duplicates included) on every detail open.
                // Round 39 Area B N3: bound the fetch COUNT
                // too (Top 3 proof/cap pattern) — ranking
                // order, proven-zero members never fetched,
                // the rest deferred past the cap as honest
                // partial instead of 10,000 reads (x3 on
                // signature-change retries).
                val (_, fetchPeriodEnd, _) = targetPeriodRange(group)
                val fetchPlan = periodHistoryFetchPlan(
                    group.members, actorUserId, fetchPeriodEnd
                )
                for (member in fetchPlan.provenZeroMembers) {
                    histories[member.userId] = MemberHistoryDoc(
                        userId = member.userId,
                        displayName = member.displayName,
                        dailyTarget = 0,
                        days = emptyMap(),
                        updatedAtMillis = member.updatedAtMillis
                    )
                }
                // 27 Dec 2026 (owner bug): publish self +
                // proven-zero histories NOW, while the
                // other members fetch — the screen renders
                // real days + members[] floors with a small
                // spinner instead of a blank full-screen
                // spinner for the whole fetch.
                if (stillCurrent() && actorFencePassed()) {
                    groupPeriodHistoriesFlow.value =
                        GroupPeriodHistoriesUiState(
                            groupId = groupId,
                            histories = LinkedHashMap(histories),
                            isLoading = true
                        )
                }
                val deferredIds = fetchPlan.deferredMembers
                    .mapTo(mutableSetOf()) { it.userId }
                val fetchGate = Semaphore(8)
                val fetched = fetchPlan.fetchMembers
                    .map { member ->
                        async {
                            fetchGate.withPermit {
                                member.userId to GroupRepository.fetchMemberHistory(appContext, groupId, member.userId)
                            }
                        }
                    }.awaitAll()
                for ((userId, result) in fetched) {
                    result.fold(
                        // Fix 321: creation-date guard — a member's OLD app
                        // mirrored personal days from before the group
                        // existed; they never reach the totals.
                        onSuccess = { doc ->
                            val memberProgress = group.members.firstOrNull { it.userId == userId }
                            // Round 42 Area B N6: floor
                            // folded into the cached
                            // single-pass sanitize — the
                            // fresh judge below hits the
                            // cache instead of
                            // re-sanitizing every doc.
                            histories[userId] = doc.copy(
                                days = if (memberProgress != null) {
                                    cachedSanitizeGroupMemberDays(
                                        doc.days,
                                        memberProgress,
                                        minDateKey = groupDateKeyOfMillis(
                                            maxOf(
                                                group.createdAtMillis,
                                                memberProgress.joinedAtMillis
                                            )
                                        )
                                    )
                                } else {
                                    dropFutureGroupDays(
                                        filterDaysFromGroupAndJoin(
                                            doc.days,
                                            group.createdAtMillis,
                                            0L
                                        )
                                    )
                                }
                            )
                        },
                        onFailure = { failures++ }
                    )
                }
                // Round 13 Area B P3: reload/recheck after the
                // fetch. The snapshot above can be stale by the
                // time histories land (member removed/joined,
                // aggregates moved) — sanitize/filter/judge
                // against the FRESH group, restarting the load
                // (bounded) when membership/rows changed.
                // Round 24: fresh = getGroupsForUser under
                // the actor fence, as at load start — the
                // flow/getGroupById copies could still list
                // a viewer/member removed during the fetch.
                if (!actorFencePassed()) return@launch
                val freshGroup = GroupRepository
                    .getGroupsForUser(appContext, actorUserId)
                    .firstOrNull { it.id == groupId }
                if (freshGroup == null ||
                    freshGroup.type != GroupType.MAIN_DUROOD
                ) {
                    if (stillCurrent()) clearHistories()
                    return@launch
                }
                // 27 Dec 2026 (owner bug): the signature
                // used to include today/weekly/lifetime
                // counts — in an ACTIVE group someone
                // counts during the long fetch, so the
                // signature always differed and the whole
                // fetch repeated up to 3 times behind the
                // spinner. Only MEMBERSHIP changes (who is
                // in, when they joined) invalidate fetched
                // histories; count changes are already
                // floored from members[] at render.
                fun memberSignature(g: com.example.groups.GroupItem) =
                    g.members.associate { m ->
                        m.userId to listOf(m.joinedAtMillis)
                    } to listOf(
                        g.createdAtMillis,
                        g.targetPeriodKind.ordinal,
                        g.targetPeriodStartDateKey,
                        g.targetPeriodEndDateKey
                    )
                if (memberSignature(freshGroup) != memberSignature(group) &&
                    attempt < 2
                ) {
                    attempt++
                    continue
                }
                // Final attempt (or unchanged): filter to fresh
                // members and re-sanitize with fresh rows; a
                // fresh member with no fetched history is a
                // failure, never a clean load. Round 24: the
                // shared fresh-roster judge (key + doc userId
                // must both be a fresh member).
                val freshHistories = freshPeriodHistories(
                    histories, freshGroup, actorUserId
                )
                if (freshHistories == null) {
                    if (stillCurrent()) clearHistories()
                    return@launch
                }
                // Round 39 N3: deferred members are not
                // failures — only genuinely missing
                // (failed fetch / fresh joiner) count.
                val freshMemberIds = freshGroup.members
                    .mapTo(mutableSetOf()) { it.userId }
                // Round 42 Area B N6: a fetched doc the
                // fresh judge omitted past the total
                // day-entry budget is DEFERRED (honest
                // partial note + proof bound), not a
                // failure and not a silent truncation.
                val freshDeferredIds = deferredIds
                    .intersect(freshMemberIds) +
                    (histories.keys.intersect(freshMemberIds) -
                        freshHistories.keys)
                failures += (freshGroup.members
                    .distinctBy { it.userId }.size -
                    freshHistories.size -
                    freshDeferredIds.size).coerceAtLeast(0)
                histories.clear()
                histories.putAll(freshHistories)
                // Fix 324 Item 3: invariant — docs sum must not exceed
                // members[] lifetimes on clean data. Log only; the
                // display still uses the docs.
                if (com.example.groups.historyLifetimeInvariantViolated(histories, freshGroup.members)) {
                    Log.w("MainViewModel", "Group $groupId: member_history docs sum exceeds members[] lifetime total — possible leak (Fix 324 Item 3).")
                }
                if (!stillCurrent()) return@launch
                if (!actorFencePassed()) return@launch
                groupPeriodHistoriesFlow.value = GroupPeriodHistoriesUiState(
                    groupId = groupId,
                    histories = histories,
                    isLoading = false,
                    errorMessage = if (failures > 0) "Could not load some members' history. Check your connection and try again." else null,
                    deferredMemberCount = freshDeferredIds.size,
                    loadedAtMillis = System.currentTimeMillis()
                )
                // P2-15: MONTH/CUSTOM target completion is judged HERE,
                // from the authoritative period histories on detail
                // open — never guessed from weekly totals at app open.
                // Deterministic id + seen store show it
                // once. Round 39 N3: proof-based — a
                // fetched sum at/above target proves
                // completion even with deferred/failed
                // members; below that with deferred
                // bounds able to reach it, judgement
                // defers instead of guessing.
                if (groupActorStillCurrent(actorUserId) &&
                    freshGroup.targetPeriodKind != GroupPeriodKind.WEEK) {
                    val (periodStart, periodEnd, _) = targetPeriodRange(freshGroup)
                    // Round 42 Area B N6: single-pass
                    // totals, no per-entry parse.
                    val periodTotal = periodTotals(
                        histories,
                        histories.keys.toList(),
                        periodStart, periodEnd
                    ).first
                    val deferredBound = freshGroup.members
                        .distinctBy { it.userId }
                        .filter { it.userId in freshDeferredIds }
                        .sumOf {
                            com.example.groups
                                .memberPeriodUpperBound(it, periodEnd)
                        }
                    val proof = periodTargetProof(
                        periodTotal, deferredBound,
                        freshGroup.weeklyTargetCount ?: 0L
                    )
                    // Fetched sum alone proves COMPLETE;
                    // deferred/failed members only add.
                    val notice = if (
                        proof == PeriodTargetProof.COMPLETE
                    ) {
                        GroupLogic.periodTargetCompleteNotice(
                            freshGroup, periodTotal
                        )
                    } else {
                        null
                    }
                    if (notice != null &&
                        notice.id !in GroupCelebrationStore.getSeenIds(appContext, actorUserId) &&
                        pendingGroupCelebrationFlow.value == null
                    ) {
                        pendingGroupCelebrationFlow.value = notice
                    }
                }
            break
            }
            } catch (e: CancellationException) {
                settleLoading(null)
                throw e
            } catch (e: Exception) {
                Log.w("MainViewModel", "Group period histories load failed", e)
                settleLoading(
                    "Could not load some members' history. Check your connection and try again."
                )
            }
        }
    }

    fun retryGroupPeriodHistories(groupId: String) =
        loadGroupPeriodHistories(groupId, force = true)

    /**
     * Triggered when opening manual header Refresh or resuming while Group Detail is open.
     */
    fun refreshOpenGroupDetailNow(groupId: String? = openGroupIdFlow.value) {
        if (deleteInFlight) return
        val targetId = groupId?.takeIf { it.isNotBlank() } ?: return
        groupFlushJobs.remove(targetId)?.cancel()
        openGroupRefreshJob?.cancel()
        openGroupRefreshJob = viewModelScope.launch {
            try {
                performOpenGroupRefresh(targetId, reason = "manual_refresh", forceCloudFlush = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainViewModel", "Group detail refresh failed", e)
            }
        }
    }

    /**
     * Live counter (owner order 28 Dec 2026): hub/home screen khuli ho
     * to har group (max 5) ka live listener — doosray member ka count
     * foran nazar aaye, refresh na dabana pare. Screen band honay par
     * [stopLiveGroupCounters] saaray listener band kar deta hai, is
     * liye quota sirf screen khuli honay tak lagta hai: attach par
     * 1 read/group, phir har asal tabdeeli par 1 read/group/device.
     * Detail screen wala group yahan skip hai (uska apna listener hai,
     * dohra read nahi).
     */
    fun startLiveGroupCounters(groupIds: List<String>) {
        if (deleteInFlight) return
        val wanted = groupIds.filter { it.isNotBlank() && it != openGroupIdFlow.value }
            .distinct().take(5).toSet()
        // Jo group ab list mein nahi, uska listener band.
        liveGroupListenerRemovers.keys.filter { it !in wanted }.forEach { id ->
            liveGroupListenerRemovers.remove(id)?.invoke()
        }
        wanted.forEach { groupId ->
            if (groupId in liveGroupListenerRemovers) return@forEach
            val customHook = groupListenerAttachHook
            val remover = if (customHook != null) {
                customHook(groupId) hook@{ remoteGroup ->
                    if (deleteInFlight) return@hook
                    val preserveLocalMember = if (groupId in dirtyGroupSyncIds ||
                        groupId in GroupRepository.getDirtyGroupSyncIds(appContext, currentUserId)
                    ) currentUserId else null
                    GroupRepository.upsertRemoteGroupLocally(
                        appContext,
                        remoteGroup,
                        preserveLocalMemberUserId = preserveLocalMember
                    )
                    reloadUserGroupsAndCelebrations()
                }
            } else {
                GroupRepository.attachSingleGroupListener(
                    context = appContext,
                    groupId = groupId,
                    onUpdated = {
                        if (!deleteInFlight) reloadUserGroupsAndCelebrations()
                    },
                    onDeleted = {
                        if (!deleteInFlight) reloadUserGroupsAndCelebrations()
                    },
                    // Hub/home par banner spam nahi: wajah
                    // lastGroupReadError mein rehti hai, hub refresh
                    // usay banner mein dikha deta hai (Fix 190).
                    onError = null
                )
            }
            if (remover != null) liveGroupListenerRemovers[groupId] = remover
        }
    }

    fun stopLiveGroupCounters() {
        liveGroupListenerRemovers.values.forEach { runCatching { it.invoke() } }
        liveGroupListenerRemovers.clear()
    }

    /**
     * One-shot fetch when opening the My Groups Hub. Live listeners
     * [startLiveGroupCounters] se alag lagtay hain; ye refresh pending
     * join/create retry ke liye rehta hai.
     */
    fun refreshGroupsHubOnce() {
        launchTracked {
            runCatching { GroupRepository.refreshGroupsFromServer(appContext, currentUserId) }
                .onFailure { Log.w("MainViewModel", "Groups hub refresh failed", it) }
            // Fix 190 (Lane C audit, 1 Dec 2026): a failed hub query used
            // to die silently — surface the reason in the hub banner the
            // way the detail screen does (Fix 150), instead of showing
            // the saved copy as if it were fresh.
            GroupRepository.lastGroupReadError?.let { statusMessageFlow.value = it }
            reloadUserGroupsAndCelebrations()
        }
    }

    private fun attachOpenGroupSingleDocListener(groupId: String) {
        if (deleteInFlight) return
        if (openGroupListenerRemover != null && openGroupListenerGroupId == groupId) return
        openGroupListenerRemover?.invoke()
        openGroupListenerRemover = null
        openGroupListenerGroupId = groupId
        val customHook = groupListenerAttachHook
        val remover = if (customHook != null) {
            customHook(groupId) hook@{ remoteGroup ->
                if (deleteInFlight) return@hook
                // A-NEW-3 (Round 11): same dirty-member guard as the
                // production listener path (GroupManager.kt:1680-1681) —
                // a hooked merge must not adopt the remote member over
                // unpushed local taps.
                val preserveLocalMember = if (groupId in dirtyGroupSyncIds ||
                    groupId in GroupRepository.getDirtyGroupSyncIds(appContext, currentUserId)
                ) currentUserId else null
                GroupRepository.upsertRemoteGroupLocally(
                    appContext,
                    remoteGroup,
                    preserveLocalMemberUserId = preserveLocalMember
                )
                reloadUserGroupsAndCelebrations()
            }
        } else {
            GroupRepository.attachSingleGroupListener(
                context = appContext,
                groupId = groupId,
                onUpdated = {
                    if (!deleteInFlight) reloadUserGroupsAndCelebrations()
                },
                onDeleted = {
                    if (!deleteInFlight) reloadUserGroupsAndCelebrations()
                },
                // Fix 150 (Round 10 L1-P2-2): a dead listener used to
                // leave stale data on screen with no hint — surface the
                // reason in the detail-screen status banner.
                onError = { statusMessageFlow.value = it }
            )
        }
        if (remover != null) {
            openGroupListenerRemover = remover
        } else {
            openGroupListenerGroupId = null
        }
    }

    private suspend fun performOpenGroupRefresh(
        groupId: String,
        reason: String,
        forceCloudFlush: Boolean
    ) {
        if (deleteInFlight) return
        isGroupRefreshingFlow.value = true
        try {
            flushPendingCountsForGroup(groupId, reason = reason, forceCloudFlush = forceCloudFlush)
            val customRefresh = groupSingleRefreshHook
            if (customRefresh != null) {
                val remote = customRefresh(groupId)
                if (remote != null) {
                    // A-NEW-3 (Round 11): same dirty-member guard as the
                    // production single-refresh path
                    // (GroupManager.kt:1741-1742) — a hooked merge must
                    // not adopt the remote member over unpushed local taps.
                    val preserveLocalMember = if (groupId in dirtyGroupSyncIds ||
                        groupId in GroupRepository.getDirtyGroupSyncIds(appContext, currentUserId)
                    ) currentUserId else null
                    GroupRepository.upsertRemoteGroupLocally(
                        appContext,
                        remote,
                        preserveLocalMemberUserId = preserveLocalMember
                    )
                }
            } else {
                GroupRepository.refreshSingleGroupFromServer(appContext, groupId)
                // Fix 150 (Round 10 L1-P2-2): a failed server get() used
                // to silently serve the local copy — surface the reason
                // in the detail-screen status banner instead of
                // presenting stale data as fresh.
                GroupRepository.lastGroupReadError?.let { statusMessageFlow.value = it }
            }
            reloadUserGroupsAndCelebrations()
        } finally {
            isGroupRefreshingFlow.value = false
        }
    }

    private fun scheduleDebouncedOpenGroupFlush(groupId: String) {
        if (deleteInFlight) return
        groupFlushJobs.remove(groupId)?.cancel()
        groupFlushJobs[groupId] = viewModelScope.launch {
            delay(groupFlushDebounceMillis)
            if (deleteInFlight) return@launch
            // Fix 139 (Round 9 L1-P1-3): no open-screen guard — a flush
            // for a dirty group is still useful after leaving the screen
            // (that is the whole point: counts must reach the cloud
            // without the user staying on the page). The flush itself is
            // a no-op when nothing is dirty.
            flushPendingCountsForGroup(
                groupId = groupId,
                reason = "debounced_open_flush",
                forceCloudFlush = false
            )
        }
    }

    /**
     * Round 14 Area B P2-2: actor fence for group actions.
     * [currentUserId] is fixed at VM creation, but Firebase
     * auth can switch underneath a live VM (sign-out/in on
     * another path) — a tap captured for account A must not
     * execute, report status, or fire navigation callbacks
     * under account B. Each action binds actorUserId at tap
     * and rechecks at coroutine entry and after awaits.
     * Round 26 Area B: STRICT fence — signed-out does NOT
     * pass. authUidMismatch(null, actor) is false, so a
     * sign-out to the login screen left captured group /
     * member actions (and their status/navigation
     * callbacks) running for an account no longer signed
     * in. The VM only exists inside the authenticated
     * root, and offline signed-in keeps the cached auth
     * uid, so only a real sign-out/switch blocks.
     */
    private fun groupActorStillCurrent(actorUserId: String): Boolean =
        GroupRepository.actorStillSignedIn(actorUserId)

    private suspend fun flushPendingCountsForGroup(
        groupId: String,
        reason: String,
        forceCloudFlush: Boolean
    ) {
        if (deleteInFlight) return
        // Fix 322 Step 6: coalesce — if a flush for this group is
        // already in flight (e.g. the open refresh still running on slow
        // data when the debounced tap flush fires), let it finish and
        // re-schedule a debounced flush so taps that landed during it
        // still get pushed shortly after — never dropped. A skipped
        // flush that had nothing dirty no-ops again on its own
        // shouldFlush check when the debounced job fires.
        if (!inFlightGroupFlushes.add(groupId)) {
            scheduleDebouncedOpenGroupFlush(groupId)
            return
        }
        try {
            flushPendingCountsForGroupInner(groupId, reason, forceCloudFlush)
        } finally {
            inFlightGroupFlushes.remove(groupId)
        }
    }

    private suspend fun flushPendingCountsForGroupInner(
        groupId: String,
        reason: String,
        forceCloudFlush: Boolean
    ) {
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        val group = GroupRepository.getGroupById(appContext, groupId)
        // Fix 139 (Round 9 L1-P1-3): flush-on-open must be unconditional
        // for persistently-dirty groups — the old check read only the
        // in-memory set, so after a process restart the open refresh
        // skipped the flush entirely and only a manual Refresh could
        // push. The persistent set (Fix 137) survives restarts.
        val hasDirtyGroup = groupId in dirtyGroupSyncIds ||
            groupId in GroupRepository.getDirtyGroupSyncIds(appContext, currentUserId)
        val shouldFlush = forceCloudFlush || hasDirtyGroup
        if (!shouldFlush) return

        val flushCountNow = groupBatchFlushCountForTest.incrementAndGet()
        Log.d("Groups", "flushPendingCountsForGroup($groupId, reason=$reason, batch=#$flushCountNow)")

        val customFlush = groupBatchFlushHook
        if (customFlush != null) {
            dirtyGroupSyncIds.remove(groupId)
            customFlush(groupId, reason)
            reloadUserGroupsAndCelebrations()
            return
        }

        val online = NetworkMonitor.isCurrentlyOnline(appContext) ||
            NetworkMonitor.hasNetworkConnection(appContext)
        if (!online) return

        if (group != null) {
            // Fix 138 (Round 9 L1-P1-2): the old code cleared the flag
            // BEFORE the push and ignored its Boolean, so one failed
            // transaction orphaned the contribution permanently and
            // silently. Clear only on success; on failure keep both the
            // in-memory flag and the persistent dirty flag, and say WHY
            // (timeout / rejected / conflict / offline) so the failure is
            // visible instead of silent.
            // Fix 187 (Lane C audit): PUSHED_STALE means the push landed
            // but a newer tap is already waiting — keep both flags and
            // let the next flush carry it. No error: nothing failed.
            val outcome = GroupRepository.pushGroupMemberSnapshotToCloud(
                appContext, actorUserId, groupId
            )
            // Switched mid-push: flag clearing/status/mirror
            // belong to the captured account's session only —
            // the dirty flag stays owed for their return.
            if (!groupActorStillCurrent(actorUserId)) return
            when (outcome) {
                GroupRepository.GroupStatsPushOutcome.SYNCED -> {
                    dirtyGroupSyncIds.remove(groupId)
                    GroupRepository.clearGroupDirtyForSync(appContext, groupId, actorUserId)
                    // Fix 313: the member's counts just landed in the
                    // group — mirror the daily history alongside them.
                    runCatching { pushMemberHistoryForGroup(groupId) }
                }
                GroupRepository.GroupStatsPushOutcome.MEMBER_GONE -> {
                    // Fix 315: removed from the cloud group — clear the
                    // dirty flag and mirror NOTHING (mirroring would
                    // re-create the deleted member_history doc).
                    dirtyGroupSyncIds.remove(groupId)
                    GroupRepository.clearGroupDirtyForSync(appContext, groupId, actorUserId)
                }
                GroupRepository.GroupStatsPushOutcome.PUSHED_STALE -> {
                    GroupRepository.markGroupDirtyForSync(appContext, groupId, actorUserId)
                    SyncWorker.enqueueWhenOnline(appContext)
                }
                GroupRepository.GroupStatsPushOutcome.FAILED -> {
                    GroupRepository.markGroupDirtyForSync(appContext, groupId, actorUserId)
                    statusMessageFlow.value = GroupRepository.lastMemberStatsError
                        ?: "Group sync failed — will retry"
                }
            }
        }
    }

    // Fix 140 (Round 9 L1-P1-4): reports whether every dirty group
    // pushed — the caller surfaces a group failure with its own status
    // instead of hiding it behind the personal sync's "Synced" message.
    // True when nothing was dirty or every push landed.
    private suspend fun pushDirtyGroupStatsDuringBatchSync(): Boolean {
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return false
        val groupIds = (dirtyGroupSyncIds + GroupRepository.getDirtyGroupSyncIds(appContext, actorUserId)).distinct()
        var allPushed = true
        groupIds.forEach { dirtyGroupId ->
            if (!groupActorStillCurrent(actorUserId)) {
                allPushed = false
                return@forEach
            }
            // Round 1 P2-1: push FIRST, clear the dirty flag only on success.
            // The old code cleared before pushing and discarded the result, so
            // a failed stats push was never retried via the dirty set.
            // Fix 187 (Lane C audit): PUSHED_STALE means the push landed
            // but a newer tap is already waiting — keep the flag, but the
            // batch itself did not fail, so it must not report
            // "Group sync failed".
            when (GroupRepository.pushGroupMemberSnapshotToCloud(appContext, actorUserId, dirtyGroupId)) {
                GroupRepository.GroupStatsPushOutcome.SYNCED -> {
                    dirtyGroupSyncIds.remove(dirtyGroupId)
                    GroupRepository.clearGroupDirtyForSync(appContext, dirtyGroupId, actorUserId)
                    // Fix 313: mirror the daily history alongside the
                    // group stats (best-effort).
                    runCatching { pushMemberHistoryForGroup(dirtyGroupId) }
                }
                GroupRepository.GroupStatsPushOutcome.MEMBER_GONE -> {
                    // Fix 315: removed from the cloud group — clear the
                    // dirty flag and mirror NOTHING (mirroring would
                    // re-create the deleted member_history doc).
                    dirtyGroupSyncIds.remove(dirtyGroupId)
                    GroupRepository.clearGroupDirtyForSync(appContext, dirtyGroupId, actorUserId)
                }
                GroupRepository.GroupStatsPushOutcome.PUSHED_STALE -> {
                    GroupRepository.markGroupDirtyForSync(appContext, dirtyGroupId, actorUserId)
                    SyncWorker.enqueueWhenOnline(appContext)
                }
                GroupRepository.GroupStatsPushOutcome.FAILED -> {
                    GroupRepository.markGroupDirtyForSync(appContext, dirtyGroupId, actorUserId)
                    allPushed = false
                }
            }
        }
        return allPushed
    }

    private fun reloadUserGroupsAndCelebrations() {
        // Round 9 Area A P1: group-update collector / leave
        // loop reloads during delete re-synced the pill and
        // repopulated group state mid-wipe. The delete-failure
        // restore reloads after the guard releases.
        if (deleteInFlight) return
        // Round 14 P2-2: never repopulate this VM's UI with
        // the captured account's groups under a switched auth.
        if (!groupActorStillCurrent(currentUserId)) return
        val groups = GroupRepository.getGroupsForUser(appContext, currentUserId)
        userGroupsFlow.value = groups
        userGroupSlotCountFlow.value =
            GroupRepository.groupSlotCountForUser(appContext, currentUserId)
        userGroupsLoadedFlow.value = true
        com.example.floating.FloatingCounterManager.syncActiveGroupState(appContext, currentUserId)
        val today = currentDateFlow.value
        val nextCelebration = GroupCelebrationStore.getNextUnseenCelebration(
            context = appContext,
            userId = currentUserId,
            groups = groups,
            today = today,
            // Round 4 P2: per-group server-confirmation stamps —
            // only a group actually read from the server (for this
            // user) can stamp its week snapshot, at confirmation
            // time. No global fresh flag.
            serverConfirmedAtByGroup =
                GroupRepository.serverConfirmedAtByGroup(currentUserId)
        )
        // Round 10 Area B P3-10: never replace an undismissed
        // celebration with null/another notice on reload —
        // a MONTH/CUSTOM notice set from the period histories
        // was overwritten by the next reload's weekly check
        // before the user ever saw it. Only a seen (dismissed)
        // current notice lets the next one in.
        val currentCelebration = pendingGroupCelebrationFlow.value
        pendingGroupCelebrationFlow.value =
            if (currentCelebration != null &&
                currentCelebration.id !in
                GroupCelebrationStore.getSeenIds(appContext, currentUserId)
            ) {
                currentCelebration
            } else {
                nextCelebration
            }
    }

    fun onCreateGroup(
        name: String,
        type: GroupType,
        zikrName: String? = null,
        targetCount: Long = DuroodRepository.ONE_CRORE,
        // Fix 324 Item 5 (G1): the mandatory weekly target + period.
        weeklyTargetCount: Long? = null,
        targetPeriodKind: GroupPeriodKind = GroupPeriodKind.WEEK,
        targetPeriodStartDateKey: String = "",
        targetPeriodEndDateKey: String = "",
        onCreated: (GroupItem) -> Unit = {}
    ) {
        if (blockedByDelete()) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        // P3-19: one create at a time — a double-tap used to create
        // two groups (two codes, two slots). Duplicate taps while a
        // create is running are ignored; the first tap's callback
        // and status are the only ones that fire.
        if (!createGroupInFlight.compareAndSet(false, true)) return
        launchSafe(onRejected = { createGroupInFlight.set(false) }) {
            try {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            val today = refreshCurrentDate()
            val todayKey = today.toString()
            val profile = runCatching { repository.getProfileOnce(actorUserId) }.getOrNull()
            val displayName = boundedNonBlankOrNull(profile?.displayName) ?: fallbackDisplayName

            val result = GroupRepository.createGroup(
                context = appContext,
                creatorUserId = actorUserId,
                creatorDisplayName = displayName,
                name = name,
                type = type,
                zikrName = zikrName,
                targetCount = targetCount,
                creatorTodayCount = 0L,
                creatorLifetimeTotal = 0L,
                creatorWeeklyCount = 0L,
                todayDateKey = todayKey,
                weeklyTargetCount = weeklyTargetCount,
                targetPeriodKind = targetPeriodKind,
                targetPeriodStartDateKey = targetPeriodStartDateKey,
                targetPeriodEndDateKey = targetPeriodEndDateKey
            )
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            result.fold(
                onSuccess = { created ->
                    reloadUserGroupsAndCelebrations()
                    // Round 41 Area B F1 (audit):
                    // exact-or-bounded code in the
                    // status banner / TalkBack.
                    // Fix 156: a create whose cloud push did not land
                    // is local-only (invite code resolves for nobody
                    // yet) — say that plainly instead of "created".
                    // The pending-create retry lands it on refresh /
                    // next sync; the code stays the same.
                    statusMessageFlow.value =
                        if (GroupRepository.isGroupCreatePendingSync(
                                appContext, created.id, actorUserId
                            )
                        ) {
                            "Group saved on this phone · Code: ${GroupLogic.boundedInviteCodeForDisplay(created.inviteCode)} · server sync pending — invite will work after sync"
                        } else {
                            "Group created · Code: ${GroupLogic.boundedInviteCodeForDisplay(created.inviteCode)}"
                        }
                    // Fix 313: seed this member's history doc in the new
                    // group so the other members can open it.
                    if (created.type == GroupType.MAIN_DUROOD) {
                        launchSafe { runCatching { pushMemberHistoryForGroup(created.id) } }
                    }
                    onCreated(created)
                },
                onFailure = { err ->
                    statusMessageFlow.value = err.localizedMessage ?: "Could not create group."
                }
            )
            } finally {
                createGroupInFlight.set(false)
            }
        }
    }

    // P2-12: join requests queue instead of dropping. The old
    // in-flight guard returned silently, so a pending-invite join
    // arriving while a manual join ran lost its callbacks forever
    // (persisted invite never cleared, navigation never happened).
    // Round 6 Area B P3 (join queue user/callbacks): the
    // request is bound to the account that asked; callbacks
    // are lists so a duplicate same-code request merges into
    // the queued one instead of joining/navigating twice.
    private class PendingJoinRequest(
        val code: String,
        val userId: String,
        val onJoinedCallbacks: MutableList<(GroupItem) -> Unit>,
        val onJoinFailedCallbacks: MutableList<(Throwable) -> Unit>
    ) {
        // Guarded by pendingJoinLock: callbacks have been
        // snapshotted for firing, so a duplicate arriving
        // now must queue a fresh request instead of merging
        // into lists nobody will read again.
        var callbacksFired: Boolean = false
    }

    // Round 16 Area B P3-1: the queue, the active request
    // and the processor-running flag are ONE synchronized
    // state. The old unsynchronized ArrayDeque + flow-flag
    // check-then-act raced across threads: two callers
    // could both start a processor, a request enqueued
    // between the processor's empty check and its flag
    // reset was stranded forever (callbacks never fired,
    // persisted invite never cleared), and duplicate
    // callbacks merged into a list mid-iteration.
    private val pendingJoinLock = Any()
    private val pendingJoinRequests = ArrayDeque<PendingJoinRequest>()
    private var activeJoinRequest: PendingJoinRequest? = null
    private var joinProcessorRunning: Boolean = false
    private var joinProcessorGeneration: Long = 0L

    /** Snapshot + fire a request's callbacks exactly once. */
    private fun fireJoinCallbacks(
        request: PendingJoinRequest,
        joined: GroupItem?,
        failure: Throwable?
    ) {
        var joinedCallbacks: List<(GroupItem) -> Unit> = emptyList()
        var failedCallbacks: List<(Throwable) -> Unit> = emptyList()
        synchronized(pendingJoinLock) {
            if (request.callbacksFired) return
            request.callbacksFired = true
            joinedCallbacks = request.onJoinedCallbacks.toList()
            failedCallbacks = request.onJoinFailedCallbacks.toList()
        }
        if (joined != null) {
            joinedCallbacks.forEach { callback ->
                runCatching { callback(joined) }
            }
        }
        if (failure != null) {
            failedCallbacks.forEach { callback ->
                runCatching { callback(failure) }
            }
        }
    }

    fun onJoinGroupByCode(
        code: String,
        onJoined: (GroupItem) -> Unit = {},
        // Pending-invite fix: the caller must learn WHY a join failed
        // (definitive invalid code vs transient) before deciding
        // whether the persisted invite may be cleared.
        onJoinFailed: (Throwable) -> Unit = {}
    ) {
        if (blockedByDelete()) {
            // The caller must still learn the join did not run
            // (transient — a persisted invite is preserved).
            runCatching {
                onJoinFailed(
                    IllegalStateException("Account deletion in progress — please wait.")
                )
            }
            return
        }
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) {
            runCatching {
                onJoinFailed(
                    IllegalStateException(
                        "Account changed — please try joining again."
                    )
                )
            }
            return
        }
        // Fix 163 (owner phone verdict 23 Dec 2026): the
        // manual join box passes the RAW input — a pasted
        // invite LINK, not just a bare code. Normalizing
        // the raw link stripped every non-alphanumeric
        // into one long garbage string
        // (HTTPSGENLANG...JOINSLGABG), so the repository's
        // own extract saw no link and answered
        // "Invalid code" — bare codes joined, links never
        // did. Extract here, at the single entry point:
        // link/share-message/bare code all resolve to the
        // six-char code the queue, dedupe and
        // PendingInviteStore keys expect.
        val normalizedCode = GroupLogic.extractInviteCodeInput(code)
        var processorId: Long = -1L
        synchronized(pendingJoinLock) {
            val duplicate = (listOfNotNull(activeJoinRequest) +
                pendingJoinRequests).firstOrNull {
                !it.callbacksFired &&
                    it.userId == actorUserId && it.code == normalizedCode
            }
            if (duplicate != null) {
                duplicate.onJoinedCallbacks += onJoined
                duplicate.onJoinFailedCallbacks += onJoinFailed
                return
            }
            pendingJoinRequests.addLast(
                PendingJoinRequest(
                    normalizedCode, actorUserId,
                    mutableListOf(onJoined), mutableListOf(onJoinFailed)
                )
            )
            if (joinProcessorRunning) return
            joinProcessorRunning = true
            isJoiningGroupFlow.value = true
            processorId = ++joinProcessorGeneration
        }
        launchSafe(onRejected = {
            // Delete refused the queued join: fail every queued
            // request instead of wedging the joining flag/queue.
            val queued: List<PendingJoinRequest> =
                synchronized(pendingJoinLock) {
                    if (joinProcessorGeneration != processorId) {
                        emptyList()
                    } else {
                        val all = pendingJoinRequests.toList()
                        pendingJoinRequests.clear()
                        activeJoinRequest = null
                        joinProcessorRunning = false
                        isJoiningGroupFlow.value = false
                        all
                    }
                }
            queued.forEach { request ->
                fireJoinCallbacks(
                    request, joined = null,
                    failure = IllegalStateException(
                        "Account deletion in progress — please wait."
                    )
                )
            }
        }) {
            try {
                while (true) {
                    // Poll + running-flag reset in ONE lock
                    // hold: an enqueue either lands before
                    // the empty check (and is processed) or
                    // after the reset (and starts a fresh
                    // processor) — never stranded between.
                    val request = synchronized(pendingJoinLock) {
                        if (pendingJoinRequests.isEmpty()) {
                            activeJoinRequest = null
                            joinProcessorRunning = false
                            isJoiningGroupFlow.value = false
                            null
                        } else {
                            pendingJoinRequests.removeFirst().also {
                                activeJoinRequest = it
                            }
                        }
                    } ?: break
                    // Account switched while queued: never join
                    // as the new account or fire the old
                    // account's navigation. Transient failure —
                    // the persisted invite survives.
                    if (request.userId != currentUserId ||
                        !groupActorStillCurrent(request.userId)
                    ) {
                        fireJoinCallbacks(
                            request, joined = null,
                            failure = IllegalStateException(
                                "Account changed — please try joining again."
                            )
                        )
                        continue
                    }
                    try {
                        val today = refreshCurrentDate()
                        val todayKey = today.toString()
                        val profile = runCatching { repository.getProfileOnce(request.userId) }.getOrNull()
                        val displayName = boundedNonBlankOrNull(profile?.displayName) ?: fallbackDisplayName
                        if (!groupActorStillCurrent(request.userId)) {
                            fireJoinCallbacks(
                                request, joined = null,
                                failure = IllegalStateException(
                                    "Account changed — please try joining again."
                                )
                            )
                            continue
                        }
                        val result = GroupRepository.joinGroupByCode(
                            context = appContext,
                            userId = request.userId,
                            displayName = displayName,
                            rawInviteCode = request.code,
                            userTodayCount = 0L,
                            userLifetimeTotal = 0L,
                            userWeeklyCount = 0L,
                            todayDateKey = todayKey
                        )
                        if (!groupActorStillCurrent(request.userId)) {
                            // Joined (or not) for the captured
                            // account; no status/navigation under
                            // the switched account. Transient
                            // failure keeps a persisted invite;
                            // rejoining takes the already-member
                            // path. Round 14 P3-4: a manual join
                            // that DID land still clears the
                            // kept notice for its account.
                            if (result.isSuccess) {
                                PendingInviteStore.clearKeptInviteNotice(
                                    appContext, request.code, request.userId
                                )
                                // Owner rule (16 Dec 2026): joined once = handled;
                                // the clipboard prompt never repeats for this code.
                                PendingInviteStore.markInviteHandled(
                                    appContext, request.code, request.userId
                                )
                            }
                            fireJoinCallbacks(
                                request, joined = null,
                                failure = IllegalStateException(
                                    "Account changed — please try joining again."
                                )
                            )
                            continue
                        }
                        result.fold(
                            onSuccess = { joined ->
                                // Round 14 P3-4: manual join
                                // resolves the kept notice.
                                PendingInviteStore.clearKeptInviteNotice(
                                    appContext, request.code, request.userId
                                )
                                // Owner rule (16 Dec 2026): joined once = handled;
                                // the clipboard prompt never repeats for this code.
                                PendingInviteStore.markInviteHandled(
                                    appContext, request.code, request.userId
                                )
                                reloadUserGroupsAndCelebrations()
                                // Round 41 Area B F1
                                // (audit): bounded group
                                // name — a corrupt mega
                                // name composed whole
                                // into the status banner.
                                statusMessageFlow.value = "Joined ${boundedNameForDisplay(joined.name, "Group")}"
                                // Fix 313: seed this member's history doc in the
                                // joined group so the other members can open it.
                                if (joined.type == GroupType.MAIN_DUROOD) {
                                    launchSafe { runCatching { pushMemberHistoryForGroup(joined.id) } }
                                }
                                // A throwing callback must not
                                // kill the queue or re-fire as a
                                // join failure.
                                fireJoinCallbacks(
                                    request, joined = joined,
                                    failure = null
                                )
                            },
                            onFailure = { err ->
                                // Round 14 P3-4: a DEFINITIVE
                                // invalid code resolves the kept
                                // notice too (transient keeps it).
                                if (err is GroupJoinException &&
                                    err.kind ==
                                    GroupJoinFailureKind.INVALID_CODE
                                ) {
                                    PendingInviteStore
                                        .clearKeptInviteNotice(
                                            appContext, request.code,
                                            request.userId
                                        )
                                }
                                statusMessageFlow.value = err.localizedMessage?.takeIf { it.isNotBlank() } ?: "Invalid code"
                                fireJoinCallbacks(
                                    request, joined = null, failure = err
                                )
                            }
                        )
                    } catch (err: Exception) {
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        fireJoinCallbacks(
                            request, joined = null, failure = err
                        )
                    }
                }
            } finally {
                // Round 7 Area A P3 (launchSafe leak): cancelled
                // mid-queue (delete), the queued requests were
                // stranded — callbacks never fired and the next
                // join merged into a dead queue. Drain + fail
                // them; onRejected only covers never-ran.
                // Round 16 P3-1: generation-guarded — a fresh
                // processor may already own the queue after a
                // normal empty-exit, and this finally must not
                // reset its flag or drain its requests. A
                // cancelled processor still owns its generation
                // (no new processor can start while running),
                // so its active + queued requests all fail.
                val cancelled = !currentCoroutineContext().isActive
                val drained: List<PendingJoinRequest> =
                    synchronized(pendingJoinLock) {
                        if (joinProcessorGeneration != processorId) {
                            emptyList()
                        } else {
                            joinProcessorRunning = false
                            isJoiningGroupFlow.value = false
                            val active = activeJoinRequest
                            activeJoinRequest = null
                            if (cancelled) {
                                val all = listOfNotNull(active) +
                                    pendingJoinRequests.toList()
                                pendingJoinRequests.clear()
                                all
                            } else {
                                emptyList()
                            }
                        }
                    }
                drained.forEach { request ->
                    fireJoinCallbacks(
                        request, joined = null,
                        failure = IllegalStateException(
                            "Account deletion in progress — please wait."
                        )
                    )
                }
            }
        }
    }

    fun onRenameGroup(groupId: String, newName: String) {
        if (blockedByDelete()) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        launchSafe {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            val result = GroupRepository.renameGroup(
                context = appContext,
                userId = actorUserId,
                groupId = groupId,
                newName = newName
            )
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            result.fold(
                onSuccess = {
                    reloadUserGroupsAndCelebrations()
                    statusMessageFlow.value = "Group renamed"
                },
                onFailure = { err ->
                    statusMessageFlow.value = err.localizedMessage?.takeIf { it.isNotBlank() } ?: "Could not rename group."
                }
            )
        }
    }

    // Fix 314: an owner sets (or removes) the group's weekly target.
    // Fix 324 Item 6 (G2): the target's period rides along — null kind
    // = don't change the period (an amount-only change, or a removal).
    fun onSetWeeklyTarget(
        groupId: String,
        targetCount: Long?,
        targetPeriodKind: GroupPeriodKind? = null,
        targetPeriodStartDateKey: String = "",
        targetPeriodEndDateKey: String = ""
    ) {
        if (blockedByDelete()) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        // Round 32 Area B F3: status/failure labels
        // name the effective period kind — the kind
        // being set, else the group's current kind
        // (removal / amount-only), else Weekly.
        val labelKind = targetPeriodKind
            ?: GroupRepository.getGroupById(appContext, groupId)
                ?.targetPeriodKind
            ?: GroupPeriodKind.WEEK
        launchSafe {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            val result = GroupRepository.setWeeklyTarget(
                context = appContext,
                userId = actorUserId,
                groupId = groupId,
                targetCount = targetCount,
                targetPeriodKind = targetPeriodKind,
                targetPeriodStartDateKey = targetPeriodStartDateKey,
                targetPeriodEndDateKey = targetPeriodEndDateKey
            )
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            result.fold(
                onSuccess = {
                    reloadUserGroupsAndCelebrations()
                    statusMessageFlow.value = periodTargetStatusMessage(
                        labelKind, removed = targetCount == null
                    )
                },
                onFailure = { err ->
                    // Fix 324 Item 4: a NotOwnerInCloud failure rolls the
                    // local target back AND corrects the stale owner list
                    // in the registry — reload so the detail screen
                    // recomposes from the corrected owners at once and
                    // the owner-only target control disappears instead
                    // of lingering until the next refresh.
                    reloadUserGroupsAndCelebrations()
                    statusMessageFlow.value = err.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: periodTargetFailureMessage(labelKind)
                }
            )
        }
    }

    fun onLeaveGroup(groupId: String, onLeft: () -> Unit = {}) {
        if (blockedByDelete()) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        launchSafe {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            val before = GroupRepository.getGroupById(appContext, groupId)
            val result = GroupRepository.leaveGroup(appContext, actorUserId, groupId)
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            result.fold(
                onSuccess = { leftGroup ->
                    closeGroupDetail(groupId)
                    dirtyGroupSyncIds.remove(groupId)
                    reloadUserGroupsAndCelebrations()
                    // C-P3-6: if ownership moved, name the new owner instead
                    // of leaving silently.
                    statusMessageFlow.value = if (leftGroup != null && before?.creatorUserId != leftGroup.creatorUserId) {
                        val newOwner = leftGroup.members.firstOrNull { it.userId == leftGroup.creatorUserId }
                        // Round 42 Area B N5: bounded
                        // name — blank mega reads "a
                        // member", mega text caps, legit
                        // verbatim; no whole-mega scan or
                        // compose into the status.
                        "Left group — ${boundedNameForDisplay(newOwner?.displayName, "a member")} is now the group owner"
                    } else {
                        "Left group"
                    }
                    onLeft()
                },
                onFailure = { err ->
                    statusMessageFlow.value = err.localizedMessage?.takeIf { it.isNotBlank() } ?: "Could not leave group."
                }
            )
        }
    }

    fun onDeleteGroup(groupId: String, onDeleted: () -> Unit = {}) {
        if (blockedByDelete()) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        launchSafe {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            // Round 6 P3: close the detail only when the delete
            // lands. Closing first stranded the user at the hub
            // when the delete failed (e.g. demoted in cloud).
            val result = GroupRepository.deleteGroup(appContext, actorUserId, groupId)
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            result.fold(
                onSuccess = {
                    closeGroupDetail(groupId)
                    dirtyGroupSyncIds.remove(groupId)
                    reloadUserGroupsAndCelebrations()
                    statusMessageFlow.value = "Group deleted"
                    onDeleted()
                },
                onFailure = { err ->
                    reloadUserGroupsAndCelebrations()
                    statusMessageFlow.value = err.localizedMessage?.takeIf { it.isNotBlank() } ?: "Could not delete group."
                }
            )
        }
    }

    fun onAddGroupOwner(groupId: String, memberUserId: String, memberDisplayName: String) {
        if (blockedByDelete()) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        launchSafe {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            // Fix 142 (Round 9 L2-P1-2): the row's tap target is disabled
            // while the cloud write runs — a tap with no visible effect
            // ("nothing happens") is replaced by a busy row.
            groupOwnerActionUserIdFlow.value = memberUserId
            try {
                val result = GroupRepository.addGroupOwner(appContext, actorUserId, groupId, memberUserId)
                if (!groupActorStillCurrent(actorUserId)) return@launchSafe
                result.fold(
                    onSuccess = {
                        reloadUserGroupsAndCelebrations()
                        // Round 41 Area B F1 (audit):
                        // bounded member name (blank
                        // mega = Member, no whole-mega
                        // isNotBlank scan).
                        val name = boundedNameForDisplay(memberDisplayName, "Member")
                        statusMessageFlow.value = "$name is now a group owner"
                    },
                    onFailure = { err ->
                        statusMessageFlow.value = err.localizedMessage?.takeIf { it.isNotBlank() } ?: "Could not add owner."
                    }
                )
            } finally {
                groupOwnerActionUserIdFlow.value = null
            }
        }
    }

    fun onRemoveGroupOwner(groupId: String, memberUserId: String, memberDisplayName: String) {
        if (blockedByDelete()) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        launchSafe {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            // Fix 142 (Round 9 L2-P1-2): same busy-row rule as add.
            groupOwnerActionUserIdFlow.value = memberUserId
            try {
                val result = GroupRepository.removeGroupOwner(appContext, actorUserId, groupId, memberUserId)
                if (!groupActorStillCurrent(actorUserId)) return@launchSafe
                result.fold(
                    onSuccess = {
                        reloadUserGroupsAndCelebrations()
                        // Round 41 Area B F1 (audit):
                        // bounded member name (blank
                        // mega = Member, no whole-mega
                        // isNotBlank scan).
                        val name = boundedNameForDisplay(memberDisplayName, "Member")
                        statusMessageFlow.value = "$name is no longer a group owner"
                    },
                    onFailure = { err ->
                        statusMessageFlow.value = err.localizedMessage?.takeIf { it.isNotBlank() } ?: "Could not remove owner."
                    }
                )
            } finally {
                groupOwnerActionUserIdFlow.value = null
            }
        }
    }

    fun onRemoveGroupMember(groupId: String, memberUserId: String, memberDisplayName: String) {
        if (blockedByDelete()) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        launchSafe {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            // Fix 244: same busy-row rule as the owner actions (Fix 142) —
            // the row goes busy while the cloud removal runs instead of
            // looking dead. The owner stays in the group, so unlike Leave
            // the detail screen stays open and reloads the member list.
            groupOwnerActionUserIdFlow.value = memberUserId
            try {
                val result = GroupRepository.removeGroupMember(appContext, actorUserId, groupId, memberUserId)
                if (!groupActorStillCurrent(actorUserId)) return@launchSafe
                result.fold(
                    onSuccess = {
                        reloadUserGroupsAndCelebrations()
                        // Round 41 Area B F1 (audit):
                        // bounded member name (blank
                        // mega = Member, no whole-mega
                        // isNotBlank scan).
                        val name = boundedNameForDisplay(memberDisplayName, "Member")
                        statusMessageFlow.value = "$name removed from the group"
                    },
                    onFailure = { err ->
                        statusMessageFlow.value = err.localizedMessage?.takeIf { it.isNotBlank() } ?: "Could not remove member."
                    }
                )
            } finally {
                groupOwnerActionUserIdFlow.value = null
            }
        }
    }

    fun onAdjustMainGroupCount(groupId: String, delta: Long) {
        if (blockedByDelete()) return
        if (delta == 0L) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        launchSafe {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            val today = refreshCurrentDate()
            val todayKey = today.toString()
            val profile = runCatching { repository.getProfileOnce(actorUserId) }.getOrNull()
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            val displayName = boundedNonBlankOrNull(profile?.displayName) ?: fallbackDisplayName
            val result = GroupRepository.adjustMainGroupCount(
                context = appContext,
                userId = actorUserId,
                displayName = displayName,
                groupId = groupId,
                delta = delta,
                todayDateKey = todayKey,
                pushToCloud = false
            )
            // Round 29 Area B F3: post-await actor check
            // (remove-member twin) — a queued tap landing
            // after sign-out/switch must not post its
            // status (or flush/reload) into the next
            // session. The count itself is deliberately
            // unfenced and already landed with its
            // persistent dirty flag; only the session
            // effects are suppressed.
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            result.onSuccess {
                dirtyGroupSyncIds.add(groupId)
                // Live counter (28 Dec): detail band ho tab bhi tap
                // 1.5s debounce se cloud jaye — baqiyon ko foran
                // nazar aaye, 15-min worker ka intezaar na ho.
                scheduleDebouncedOpenGroupFlush(groupId)
            }.onFailure { err ->
                // Round 12 Area B P3-5: a partial add DID land
                // (persisted + dirty) — flush it like a success
                // and report the shortfall, never swallow it.
                if (err is GroupRepository.PartialGroupCountException) {
                    dirtyGroupSyncIds.add(groupId)
                    scheduleDebouncedOpenGroupFlush(groupId)
                }
                statusMessageFlow.value = err.localizedMessage ?: "Failed to update group count."
            }
            reloadUserGroupsAndCelebrations()
        }
    }

    fun onIncrementCustomZikrGroup(groupId: String, delta: Long) {
        if (blockedByDelete()) return
        if (delta == 0L) return
        val actorUserId = currentUserId
        if (!groupActorStillCurrent(actorUserId)) return
        launchSafe {
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            val today = refreshCurrentDate()
            val todayKey = today.toString()
            val profile = runCatching { repository.getProfileOnce(actorUserId) }.getOrNull()
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            val displayName = boundedNonBlankOrNull(profile?.displayName) ?: fallbackDisplayName
            val result = GroupRepository.incrementCustomZikrGroup(
                context = appContext,
                userId = actorUserId,
                displayName = displayName,
                groupId = groupId,
                delta = delta,
                todayDateKey = todayKey,
                pushToCloud = false
            )
            // Round 29 Area B F3: post-await actor check
            // (see onAdjustMainGroupCount).
            if (!groupActorStillCurrent(actorUserId)) return@launchSafe
            result.onSuccess {
                dirtyGroupSyncIds.add(groupId)
                // Live counter (28 Dec): detail band ho tab bhi tap
                // 1.5s debounce se cloud jaye — baqiyon ko foran
                // nazar aaye, 15-min worker ka intezaar na ho.
                scheduleDebouncedOpenGroupFlush(groupId)
            }.onFailure { err ->
                if (err is GroupRepository.PartialGroupCountException) {
                    dirtyGroupSyncIds.add(groupId)
                    scheduleDebouncedOpenGroupFlush(groupId)
                }
                statusMessageFlow.value = err.localizedMessage ?: "Failed to add zikr count."
            }
            reloadUserGroupsAndCelebrations()
        }
    }

    private fun computeLast7DaysTotal(days: List<DailyCountEntity>, today: LocalDate): Long {
        val cutoffKey = today.minusDays(6).toString()
        val todayKey = today.toString()
        return days
            .filter { it.dateKey in cutoffKey..todayKey }
            // Round 43 Area A F3: per-row clamp —
            // two corrupt near-MAX days overflowed
            // this sum exactly like the SQL total.
            .sumOf { boundedDisplayCount(it.count) }
    }

    /**
     * [onSuccess] receives the sign-out-landed callback: it must
     * start sign-out and invoke the callback when sign-out
     * completes. Round 10 Area A P2-1: the delete guard (VM flags
     * + persisted closed-system guard) is held until that callback
     * fires — previously it released in the delete coroutine's
     * finally, immediately after merely LAUNCHING the async
     * sign-out, so widget/counter taps could write under the
     * deleted uid during the credential clear.
     */
    fun deleteAccount(onSuccess: (() -> Unit) -> Unit) {
        // Round 11 Area A P2-3: a dropped delete (sign-out or
        // another account operation won the window) clears the
        // confirm flag and says plainly that nothing was
        // deleted — the confirmed delete used to vanish
        // silently behind a logout.
        fun dropDelete(message: String) {
            backupTransferState.clearDeleteConfirm()
            // Round 25 Area A F2: ONE source only. This
            // used to set BOTH the Settings local notice
            // and the status to the same text: the banner
            // showed the notice, its timer/X cleared only
            // the notice, and the identical status was
            // then revealed for a second full display —
            // the same message twice. Status alone (like
            // every other delete-failure path below)
            // shows once in the Settings banner, waits
            // under any unrelated local notice, and
            // snackbars if the user has left Settings.
            statusMessageFlow.value = message
        }
        // Round 10 Area A P2-1: no delete during sign-out.
        if (isSignOutInFlight()) {
            dropDelete(
                "Account deletion did not start — signing out. " +
                    "Nothing was deleted."
            )
            return
        }
        // Round 13 Area A P3-4: no delete while an export
        // picker/write or a restore read is in flight (like
        // logout). Those live in BackupTransferState, past
        // the account-operation flag's release, so the flag
        // below never saw them.
        if (backupTransferState.exportInFlight.value ||
            backupTransferState.restoreReadInFlight.value
        ) {
            dropDelete(
                "Account deletion did not start — a backup " +
                    "export or restore is in progress. Nothing " +
                    "was deleted; please try again."
            )
            return
        }
        // Round 4 Area A P2: double-tap guard, claimed synchronously
        // before launching — a second tap used to launch a second
        // delete (double group-leave / tombstone / wipe). Also
        // blocks delete during a restore/export (P1 race).
        val claimToken = accountOperationClaim.tryClaim()
        if (claimToken == null) {
            dropDelete(
                "Account deletion did not start — another account " +
                    "operation is in progress. Nothing was deleted; " +
                    "please try again."
            )
            return
        }
        val deleteClaimToken: Long = claimToken
        deleteInFlightFlow.value = true
        // Delete has started: isDeletingAccount fences from
        // here, the confirm-window flag can clear.
        backupTransferState.clearDeleteConfirm()
        // Round 6 Area A P1: persisted closed-system guard,
        // committed BEFORE anything else so widget/floating taps,
        // reminders, background sync and repository mutations all
        // refuse from this instant — not only VM entry points.
        // Round 9 Area A P2: a failed begin (commit failure /
        // bounded tap-mutex wait) ABORTS the delete — the old
        // runCatching proceeded with no persisted guard at all.
        val beginResult = runCatching {
            WidgetAndFloatingBridge.beginAccountDeletion(appContext, currentUserId)
        }
        if (beginResult.isFailure) {
            Log.w(
                "MainViewModel", "Account deletion could not start",
                beginResult.exceptionOrNull()
            )
            // Round 16 Area A P2-1: do NOT endAccountDeletion
            // here. A failed begin committed no persisted
            // guard (bridge withdraws only its own pending
            // uid), so any guard still standing is
            // PRE-EXISTING from an earlier landing-unknown
            // delete — clearing it resumed taps under an
            // account whose deletion may still land.
            deleteInFlightFlow.value = false
            accountOperationClaim.release(deleteClaimToken)
            backupTransferState.clearDeleteConfirm()
            // Round 25 Area A F2: status only, never the
            // same text in the local notice too (see
            // dropDelete — dual-set revealed it twice).
            statusMessageFlow.value =
                "Account deletion could not start — please try again."
            return
        }
        // Round 7 Area A P1: one total deadline for the whole
        // delete, under the persisted guard's expiry — every
        // phase below (and the repository's) draws from it.
        val deleteDeadlineMillis = System.currentTimeMillis() +
            WidgetAndFloatingBridge.DELETE_TOTAL_BUDGET_MILLIS
        fun deleteRemainingMillis(cap: Long): Long =
            DuroodRepository.deletePhaseBudgetMillis(deleteDeadlineMillis, cap)
        // Round 4 Area A P1: cancel the in-flight sync and block new
        // ones (triggerSync checks deleteInFlight) so nothing
        // re-pushes counts while the account is being deleted. The
        // repository delete additionally waits on syncMutex.
        // Round 6 Area A P1: also cancel every tracked in-flight
        // mutation plus the group refresh/flush and initial-load
        // jobs (their writes could land through the wipe or
        // resurrect a left group in the local registry); the
        // delete coroutine waits for them below.
        syncGeneration++
        // If the initial load is still running, cancelling it below
        // leaves initializedFlow=false forever on a failed delete
        // (stuck on the loading screen) — remember to restart it on
        // every failure path.
        val initialLoadWasPending = !initializedFlow.value
        // Round 9 Area A P2: loads the delete is about to
        // cancel whose state would otherwise wedge — the init
        // stores load, an in-flight member-history load, and
        // an in-flight period-histories load. A failed delete
        // re-runs each (restoreAfterDeleteFailure).
        val initialLoadWasActive = initialLoadJob?.isActive == true
        val initialStoresWasActive = initialStoresJob?.isActive == true
        val memberHistoryAtDelete = memberHistoryStateFlow.value
            ?.takeIf { it.isLoading }
        val periodHistoriesAtDelete = groupPeriodHistoriesFlow.value
            .takeIf { it.isLoading && it.groupId.isNotBlank() }
        // Round 8 Area A P2 (delete failure restart): remember
        // what the delete is about to cancel/detach so a
        // failed delete can put it back — the old restore
        // left the open-group listener detached forever (the
        // detail screen went stale until reopened) and the
        // cancelled announcement/global-stats/sync/flush jobs
        // simply never ran again.
        val openGroupIdAtDelete = openGroupIdFlow.value
        val syncWasActive = syncJob?.isActive == true
        val directAnnouncementWasActive =
            directAnnouncementJob?.isActive == true
        val announcementJobWasActive = directAnnouncementWasActive ||
            announcementRefreshJob?.isActive == true ||
            announcementRetryJob?.isActive == true
        val globalStatsJobWasActive =
            globalStatsRefreshJob?.isActive == true ||
                globalStatsRetryJob?.isActive == true
        val globalStatsListenerWasAttached =
            globalStatsListenerRemover != null
        val openGroupFlushWasActive =
            groupFlushJobs.values.any { it.isActive }
        val jobsToCancel = buildList {
            syncJob?.let { add(it) }
            addAll(mutationJobs)
            addAll(groupFlushJobs.values)
            openGroupRefreshJob?.let { add(it) }
            initialLoadJob?.let { add(it) }
            // Round 7 Area A P1 (untracked jobs): named
            // one-shot jobs that write/merge user data.
            openGroupPeriodHistoriesJob?.let { add(it) }
            announcementRefreshJob?.let { add(it) }
            announcementRetryJob?.let { add(it) }
            directAnnouncementJob?.let { add(it) }
            globalStatsRefreshJob?.let { add(it) }
            globalStatsRetryJob?.let { add(it) }
        }
        jobsToCancel.forEach { it.cancel() }
        // The open-group listener merges registry writes on
        // every snapshot — detach it for the delete; a failed
        // delete re-attaches it in restoreAfterDeleteFailure.
        runCatching { openGroupListenerRemover?.invoke() }
        openGroupListenerRemover = null
        openGroupListenerGroupId = null
        // Live hub/home listeners bhi delete ke doran band (28 Dec).
        runCatching { stopLiveGroupCounters() }
        // Same for the global-stats listener: it writes the
        // stats cache and can trigger an announcement refresh
        // mid-delete. Detached here, re-attached on failure
        // via refreshGlobalStats.
        runCatching { stopGlobalStatsBootstrapRecovery() }
        syncJob = null
        isSyncingFlow.value = false
        syncInFlight.set(false)
        // Round 6 Area A P2: release is idempotent and runs from
        // the delete coroutine's finally (plus invokeOnCompletion
        // for a job cancelled before it starts) — the old code
        // released only on the paths it remembered, so an
        // exception anywhere else wedged the guard (and every
        // mutation) until process death.
        val guardReleased = java.util.concurrent.atomic.AtomicBoolean(false)
        // Landing-unknown failure: VM flags release (retry
        // delete stays possible) but the persisted guard stays
        // until expiry/retry — taps must not resume under an
        // account whose tombstone/Auth delete may still land.
        var keepPersistedGuard = false
        // Round 10 Area A P2-1: true once the delete succeeded and
        // the guard's release was handed to the sign-out callback.
        var awaitingSignOutAfterDelete = false
        // Round 15 Area A P2-5: cancellation state, visible
        // to the finally + invokeOnCompletion below. Once
        // destructive steps start (group leaves, reminder
        // cancel, repository wipe), a cancellation leaves
        // the landing UNKNOWN — writes may still land —
        // so the persisted guard must stand until expiry /
        // retry, exactly like landing-unknown failure. The
        // old finally/invokeOnCompletion released it
        // unconditionally, and taps resumed under an
        // account whose deletion may have landed.
        var destructiveDeleteStarted = false
        var deleteSucceeded = false
        var knownDeleteFailureRestored = false
        fun releaseDeleteGuard() {
            if (!guardReleased.compareAndSet(false, true)) return
            if (!keepPersistedGuard) {
                val cleared = runCatching {
                    WidgetAndFloatingBridge.endAccountDeletion(appContext, currentUserId)
                }.getOrDefault(false)
                if (!cleared) {
                    // Guard stands until expiry; taps stay fenced
                    // rather than resuming under a stale delete.
                    Log.w(
                        "MainViewModel",
                        "Deletion guard clear could not be committed"
                    )
                }
            }
            deleteInFlightFlow.value = false
            accountOperationClaim.release(deleteClaimToken)
        }
        fun restartInitialLoadIfNeeded() {
            // Round 9 Area A P2: re-run whatever init work the
            // delete cancelled — not only the pending-initial
            // case. An active initial session load that was
            // cancelled after initialized=true never finished
            // its refresh/sync tail; the stores load left the
            // loaded flags unset (Messages History blank).
            if (initialStoresWasActive ||
                !announcementHistoryLoadedFlow.value ||
                !userGroupsLoadedFlow.value
            ) {
                loadInitialStores()
            }
            if (initialLoadWasPending && !initializedFlow.value) {
                loadInitialUserSession()
            } else if (initialLoadWasActive) {
                loadInitialUserSession(keepInitialized = true)
            }
        }
        // Round 16 Area A P1-1: delete + sign-out handoff
        // run in a process-lifetime NON-VM scope. The Auth
        // delete fires the auth-state listener, which
        // clears the ViewModel store (AppNavigation) —
        // in viewModelScope that cancelled this coroutine
        // mid-delete, skipping the local wipe and the
        // guard-release handoff. Main dispatcher keeps
        // the thread assumptions the delete body had.
        val deleteJob = accountDeleteScope.launch {
            // Fix R4-U-P3-1 (Round 4): stop the floating button and clear
            // the widget user BEFORE the delete starts, not only on success
            // (signOutUser does it at the end). During the network-bound
            // delete the pill stayed up and tappable, and a tap wrote an
            // orphaned +1 under the UID being deleted. Same guarded calls
            // signOutUser uses; repeated there on success, idempotent.
            // Round 3 Area A P3: capture the pill's prior state so a
            // failed delete restores exactly that — the old restore
            // started the MAIN pill unconditionally, turning it on
            // for users who had it off and replacing a group pill.
            val priorPillState = com.example.floating.FloatingCounterManager.state.value
            fun restorePriorPill() {
                runCatching { WidgetAndFloatingBridge.setActiveUserId(appContext, currentUserId) }
                if (!priorPillState.isRunning) return
                runCatching {
                    if (priorPillState.mode ==
                        com.example.floating.FloatingTargetMode.GROUP &&
                        !priorPillState.activeGroupId.isNullOrBlank()
                    ) {
                        val group = GroupRepository.getGroupById(
                            appContext, priorPillState.activeGroupId
                        )
                        if (group != null) {
                            com.example.floating.FloatingCounterManager
                                .startGroupFloatingButton(appContext, group)
                        }
                    } else {
                        com.example.floating.FloatingCounterManager
                            .startFloatingButton(appContext)
                    }
                }
            }
            // Round 7 Area A P3 (delete failure restore): one
            // restore path for every failure, tracking what
            // actually changed — the old paths each restored a
            // different subset (exception path: no group
            // snapshot, no reminders; leave/repo failure:
            // snapshot restored even after leaves had landed,
            // resurrecting left groups locally).
            var groupsSnapshot: Map<String, Any?>? = null
            var leavesCompleted = 0
            var remindersCancelled = false
            var pillStopped = false
            suspend fun restoreAfterDeleteFailure(
                message: String,
                landingUnknown: Boolean = false
            ) {
                if (landingUnknown) {
                    keepPersistedGuard = true
                    releaseDeleteGuard()
                    statusMessageFlow.value = message
                    return
                }
                if (groupsSnapshot != null && leavesCompleted == 0) {
                    runCatching {
                        GroupRepository.restoreGroupStoreSnapshot(
                            appContext, groupsSnapshot!!
                        )
                    }
                }
                // Release before restoring pill/reminders so
                // their own deletion guards let them run.
                // Round 15 Area A P2-5: this is a KNOWN
                // failure — the account is alive, so a later
                // cancellation during the restore below must
                // not re-keep the persisted guard.
                knownDeleteFailureRestored = true
                releaseDeleteGuard()
                if (pillStopped) restorePriorPill()
                else runCatching {
                    WidgetAndFloatingBridge.setActiveUserId(appContext, currentUserId)
                }
                runCatching {
                    WidgetAndFloatingBridge.refreshWidgetsFromDatabaseAsync(appContext)
                }
                // Round 8 Area C (P3): announcements reschedule on
                // delete failure, like reminders below. An alarm
                // that fired during the deletion was consumed by
                // the blocked dispatch, and retry alarms refused
                // to arm under the signed-out marker — without
                // this, due/future announcements stayed dead
                // until the next app open. Runs after the guard
                // release + active-user restore above, so
                // ensureStoreOwner sees the restored session.
                // (Landing-unknown returns earlier: the guard
                // stays and nothing re-arms.)
                runCatching {
                    AnnouncementScheduledDispatcher
                        .reschedulePendingAnnouncements(appContext)
                }
                reloadUserGroupsAndCelebrations()
                // Failure message first: restarted jobs below
                // may post their own status and must not bury it
                // before it is ever shown (re-set at the end).
                statusMessageFlow.value = message
                // Round 8 Area A P2 (delete failure restart):
                // re-attach the open-group listener and restart
                // the jobs the delete cancelled. Runs only on
                // the known-failure path (guard released above);
                // landing-unknown returns earlier and restarts
                // nothing under a possibly-deleted account.
                val groupIdToRestore = openGroupIdAtDelete
                    ?.takeIf { it == openGroupIdFlow.value }
                if (groupIdToRestore != null) {
                    val stillMember = GroupRepository
                        .getGroupsForUser(appContext, currentUserId)
                        .any { it.id == groupIdToRestore }
                    if (stillMember) {
                        attachOpenGroupSingleDocListener(groupIdToRestore)
                        refreshOpenGroupDetailNow(groupIdToRestore)
                        loadGroupPeriodHistories(groupIdToRestore)
                    } else {
                        // Leaves landed before the failure — the
                        // open detail is for a group this user
                        // no longer belongs to; close it instead
                        // of re-attaching to it.
                        openGroupIdFlow.value = null
                        isGroupRefreshingFlow.value = false
                    }
                } else if (openGroupFlushWasActive) {
                    // Debounced flush for a group whose detail
                    // was already closed: push dirty groups.
                    launchTracked {
                        runCatching {
                            GroupRepository.flushDirtyGroupsToCloud(
                                appContext, currentUserId
                            )
                        }
                        reloadUserGroupsAndCelebrations()
                    }
                }
                if (announcementJobWasActive) {
                    if (directAnnouncementWasActive) {
                        // The direct-tap fetch died with the
                        // delete; its unconfirmed popup must not
                        // block the normal refresh forever.
                        isDirectAnnouncementFlow.value = false
                        isCurrentAnnouncementShownRecorded = false
                    }
                    lastAnnouncementRefreshMillis = 0L
                    refreshAnnouncements()
                }
                if (globalStatsJobWasActive ||
                    globalStatsListenerWasAttached
                ) {
                    lastGlobalStatsRefreshMillis = 0L
                    refreshGlobalStats()
                }
                if (syncWasActive) {
                    triggerSync(silent = true)
                }
                if (remindersCancelled) {
                    try {
                        // Round 14 Area A P2-2: generation-
                        // guarded latest-profile arm, like
                        // every other re-arm path.
                        scheduleRemindersFromLatestProfile()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Reminder restore is best-effort.
                    }
                }
                // Round 9 Area A P2: member/period history loads
                // the delete cancelled re-run here (their states
                // settled isLoading=false on cancellation, but
                // nothing ever refilled them).
                val memberToRestore = memberHistoryAtDelete
                if (memberToRestore != null &&
                    memberHistoryStateFlow.value?.groupId ==
                        memberToRestore.groupId &&
                    memberHistoryStateFlow.value?.memberId ==
                        memberToRestore.memberId
                ) {
                    openMemberHistory(
                        memberToRestore.groupId, memberToRestore.memberId
                    )
                }
                val periodToRestore = periodHistoriesAtDelete
                if (periodToRestore != null &&
                    periodToRestore.groupId != groupIdToRestore &&
                    groupPeriodHistoriesFlow.value.groupId ==
                        periodToRestore.groupId
                ) {
                    loadGroupPeriodHistories(periodToRestore.groupId)
                }
                restartInitialLoadIfNeeded()
                statusMessageFlow.value = message
            }
            try {
                // Wait (bounded) for the cancelled mutations/sync
                // to actually finish — cancel alone is async, and
                // a Room write already past its suspension point
                // could still land during the group-leave loop.
                // Round 7 Area A P1: a wait timeout means a
                // cancelled mutation may STILL land — abort
                // before any destructive step instead of
                // proceeding past it. Re-snapshot tracked jobs
                // too: a job tracked after the first snapshot
                // (nested launch) is cancelled and waited here.
                val extraJobs = mutationJobs.filter { it !in jobsToCancel }
                extraJobs.forEach { it.cancel() }
                val mutationsSettled = withTimeoutOrNull(
                    deleteRemainingMillis(DELETE_MUTATION_WAIT_TIMEOUT_MS)
                ) {
                    (jobsToCancel + extraJobs).forEach { it.join() }
                    true
                } ?: false
                if (!mutationsSettled) {
                    restoreAfterDeleteFailure(
                        "Delete could not start — please try again."
                    )
                    return@launch
                }
                if (!NetworkMonitor.isCurrentlyOnline(appContext)) {
                    restoreAfterDeleteFailure(
                        "Connect to the internet to delete your account"
                    )
                    return@launch
                }
                pillStopped = true
                runCatching {
                    com.example.floating.FloatingCounterManager
                        .stopFloatingButton(appContext)
                }
                runCatching { WidgetAndFloatingBridge.setActiveUserId(appContext, null) }
                // Fix 322 Step 2 (9 Dec 2026, full A–Z audit): the leave
                // loop below only covered the LOCAL registry — a group
                // joined on another device, or after local data was
                // cleared, was never left in the cloud. Pull cloud
                // membership first so the loop covers it too. A refresh
                // failure does not block deleting the local groups.
                // Round 6 Area A P2: timeout-bounded.
                val refreshSettled = try {
                    withTimeoutOrNull(deleteRemainingMillis(DELETE_PHASE_TIMEOUT_MS)) {
                        GroupRepository.refreshGroupsFromServer(
                            appContext, currentUserId,
                            allowDuringDeletion = true
                        )
                        true
                    } ?: false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A refresh failure does not block deleting local groups.
                    true
                }
                if (!refreshSettled) {
                    // The refresh may still land its merge
                    // after the snapshot below — abort and retry
                    // rather than leave from a stale registry.
                    restoreAfterDeleteFailure(
                        "Delete could not start — please try again."
                    )
                    return@launch
                }
                // P3-22: snapshot the WHOLE group store (registry + ledger +
                // baselines + pending/dirty + deleted markers), not just
                // the registry — a failed delete must restore all of it.
                groupsSnapshot = GroupRepository.snapshotGroupStore(appContext)
                // Round 15 Area A P2-5: from here a
                // cancellation is landing-unknown.
                destructiveDeleteStarted = true
                val currentGroups = GroupRepository.getGroupsForUser(
                    appContext, currentUserId
                )
                for (group in currentGroups) {
                    if (deleteRemainingMillis(DELETE_PHASE_TIMEOUT_MS) <= 0L) {
                        restoreAfterDeleteFailure(
                            "Delete timed out — please retry delete to finish."
                        )
                        return@launch
                    }
                    // Fix 320: account deletion removes the user from every
                    // group even as an owner — this is deleting the whole
                    // account, not "leaving" a group.
                    // Fix 322 Step 2: requireCloudLeave — a leave whose
                    // cloud removal fails aborts the whole delete, so the
                    // deleted user is never orphaned in the cloud.
                    // No outer cancelling timeout here: the group
                    // layer bounds each Firestore op itself, and
                    // cancelling mid-leave (cloud removal landed,
                    // local completion not yet) then restoring the
                    // pre-leave snapshot below would resurrect a
                    // membership the cloud no longer has.
                    val leaveResult = GroupRepository.leaveGroup(
                        appContext, currentUserId, group.id,
                        allowOwnerLeave = true, requireCloudLeave = true
                    )
                    if (leaveResult.isFailure) {
                        restoreAfterDeleteFailure(
                            leaveResult.exceptionOrNull()?.localizedMessage
                                ?: "Delete failed. Please try again."
                        )
                        return@launch
                    }
                    leavesCompleted++
                }
                remindersCancelled = true
                ReminderScheduler.cancelAll(appContext)
                // No outer cancelling timeout: every repository
                // delete phase is timeout-bounded inside, and
                // cancelling mid-delete could skip the tombstone
                // rollback / repush marking that a failed Auth
                // delete depends on.
                val result = repository.deleteAllUserData(
                    currentUserId, deleteDeadlineMillis
                )
                if (result.isFailure) {
                    val error = result.exceptionOrNull()
                    restoreAfterDeleteFailure(
                        error?.localizedMessage
                            ?: "Delete failed. Please try again.",
                        landingUnknown =
                            error is DuroodRepository.Companion.DeleteLandingUnknownException
                    )
                    return@launch
                }
                deleteSucceeded = true
                runCatching { AuthFlowStore.clearUser(appContext, currentUserId) }
                runCatching { MilestoneBadgeManager.clearUser(appContext, currentUserId) }
                runCatching { GroupCelebrationStore.clearUser(appContext, currentUserId) }
                awaitingSignOutAfterDelete = true
                // Fix R5-S-P1-1 (Round 5): NO global groups wipe here. The
                // leave loop above already removed this user from every
                // group and deleted groups left empty, so nothing of this
                // user's remains in the registry. The registry is SHARED
                // across all accounts on the phone and groups are
                // local-only (no cloud copy), so the old
                // clearLocalGroupsStore call destroyed OTHER accounts'
                // groups with no way back. The surviving groups — and
                // their pending-leave flags — belong to those accounts
                // and must stay.
                val signOutHandoff = runCatching {
                    onSuccess { releaseDeleteGuard() }
                }
                if (signOutHandoff.isFailure) {
                    // No sign-out was started — release here rather
                    // than wedging the guard on a callback that
                    // will never fire.
                    awaitingSignOutAfterDelete = false
                    releaseDeleteGuard()
                } else {
                    // Safety bound: if the callback never fires
                    // (sign-out path broken), release after a
                    // generous window instead of fencing the phone
                    // until process death. releaseDeleteGuard is
                    // idempotent, and the persisted guard has its
                    // own expiry besides.
                    accountDeleteScope.launch {
                        delay(DELETE_SIGN_OUT_HANDOFF_TIMEOUT_MS)
                        releaseDeleteGuard()
                    }
                }
            } catch (e: CancellationException) {
                // Round 15 Area A P2-5: cancelled after
                // destructive steps started = landing
                // unknown; keep the persisted guard.
                if (deleteCancelKeepsPersistedGuard(
                        destructiveDeleteStarted,
                        deleteSucceeded,
                        knownDeleteFailureRestored
                    )
                ) {
                    keepPersistedGuard = true
                }
                throw e
            } catch (e: Exception) {
                // Round 6 Area A P2: an unexpected throw must not
                // wedge the guard or leave the pill/widget dead.
                Log.w("MainViewModel", "Account deletion failed", e)
                if (!deleteSucceeded) {
                    restoreAfterDeleteFailure(
                        e.localizedMessage ?: "Delete failed. Please try again.",
                        landingUnknown =
                            e is DuroodRepository.Companion.DeleteLandingUnknownException
                    )
                }
            } finally {
                // Round 10 Area A P2-1: on success the guard stays
                // held until sign-out lands (callback above).
                if (!awaitingSignOutAfterDelete) {
                    if (deleteCancelKeepsPersistedGuard(
                            destructiveDeleteStarted,
                            deleteSucceeded,
                            knownDeleteFailureRestored
                        )
                    ) {
                        keepPersistedGuard = true
                    }
                    releaseDeleteGuard()
                }
            }
        }
        // A delete cancelled before it starts must not wedge the
        // guard forever (finally above covers every other path).
        // Round 15 Area A P2-5: but a cancellation after
        // destructive steps started keeps the persisted
        // guard (landing unknown) — only the VM flags
        // release, so retry-delete stays possible.
        deleteJob.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                if (deleteCancelKeepsPersistedGuard(
                        destructiveDeleteStarted,
                        deleteSucceeded,
                        knownDeleteFailureRestored
                    )
                ) {
                    keepPersistedGuard = true
                }
                releaseDeleteGuard()
            }
        }
    }

    private data class UpdateUiState(
        val availableUpdate: AppUpdateInfo? = null,
        val showDialog: Boolean = false,
        val isCheckSettled: Boolean = false,
        val isPreparingUpdate: Boolean = false,
        val isDownloading: Boolean = false,
        val downloadProgress: Float? = null,
        val downloadStatusText: String? = null,
        val needsInstallPermission: Boolean = false,
        val pendingInstallReady: Boolean = false,
        val errorMessage: String? = null,
        val forcedEscapeAvailable: Boolean = false,
        // Round 32 Area A F4: tray-tap truth, separate
        // from the isCheckSettled announcement watchdog
        // (which settles after 2s regardless of network).
        // True only when an online check actually
        // completed and found no update — the only state
        // in which a stale tray tap may claim "latest".
        val checkCompletedNoUpdate: Boolean = false
    )

    private data class CountMetrics(
        val profile: UserProfileEntity?,
        val days: List<DailyCountEntity>,
        val total: Long,
        val today: Long,
        val pending: Boolean,
        val pendingDaysCount: Int,
        val pendingDuroodTotal: Long,
        val currentDate: LocalDate
    )

    private data class GroupUiTuple(
        val userGroups: List<GroupItem>,
        val userGroupsLoaded: Boolean,
        val userGroupSlotCount: Int = 0,
        val pendingGroupCelebration: GroupCelebrationNotice?,
        val isGroupRefreshing: Boolean,
        val isJoiningGroup: Boolean,
        val groupOwnerActionUserId: String? = null
    )

    private data class BadgeAndGroupUiState(
        val badgeProgress: MilestoneBadgeProgress,
        val pendingMilestoneBadge: MilestoneBadge?,
        val userGroups: List<GroupItem>,
        val userGroupsLoaded: Boolean = false,
        val userGroupSlotCount: Int = 0,
        val pendingGroupCelebration: GroupCelebrationNotice?,
        val isGroupRefreshing: Boolean = false,
        val isJoiningGroup: Boolean = false,
        val groupOwnerActionUserId: String? = null
    )

    private data class ExtraUiState(
        val updateState: UpdateUiState,
        val globalStats: GlobalCounterStats?,
        val activeAnnouncement: AnnouncementItem?,
        val isDirectAnnouncement: Boolean,
        val announcementHistory: List<AnnouncementHistoryEntry>,
        val announcementHistoryLoaded: Boolean = false
    )

    private data class StatusAndThemeUi(
        val isSyncing: Boolean,
        val isDeletingAccount: Boolean,
        val isRestoringBackup: Boolean = false,
        val isExportingBackup: Boolean = false,
        val isSigningOut: Boolean = false,
        val statusMessage: String?,
        val statusMessageGeneration: Long = 0L,
        val lastSyncErrorMessage: String?,
        val initialized: Boolean,
        val themeMode: AppThemeMode
    )

    private data class BaseData(
        val profile: UserProfileEntity?,
        val days: List<DailyCountEntity>,
        val customCounters: List<CustomCounterEntity>,
        val total: Long,
        val today: Long,
        val pending: Boolean,
        val pendingDaysCount: Int,
        val pendingDuroodTotal: Long,
        val currentDate: LocalDate,
        val updateState: UpdateUiState,
        val initialLoadOfflineError: Boolean,
        val globalStats: GlobalCounterStats?,
        val activeAnnouncement: AnnouncementItem?,
        val isDirectAnnouncement: Boolean,
        val announcementHistory: List<AnnouncementHistoryEntry>,
        val announcementHistoryLoaded: Boolean = false,
        val badgeProgress: MilestoneBadgeProgress,
        val pendingMilestoneBadge: MilestoneBadge?,
        val userGroups: List<GroupItem>,
        val userGroupsLoaded: Boolean = false,
        val userGroupSlotCount: Int = 0,
        val pendingGroupCelebration: GroupCelebrationNotice?,
        val isGroupRefreshing: Boolean = false,
        val isJoiningGroup: Boolean = false,
        val groupOwnerActionUserId: String? = null
    )

    companion object {
        const val BATCH_SYNC_TAP_THRESHOLD = 100

        /**
         * Round 16 Area A P1-1: process-lifetime scope for
         * account deletion + its sign-out handoff. NOT
         * viewModelScope: the Auth delete triggers the
         * auth listener's ViewModel-store clear, which
         * cancelled the delete coroutine mid-wipe.
         */
        // Lazy: companion init must not touch
        // Dispatchers.Main (pure unit tests load the
        // companion without an Android main looper).
        internal val accountDeleteScope: CoroutineScope by lazy {
            CoroutineScope(
                SupervisorJob() + Dispatchers.Main.immediate
            )
        }

        /**
         * Round 16 Area A P3-1: tokenized account-operation
         * claim (delete / restore / export). Release only
         * succeeds for the owning token, so a stale
         * abort/finally can never clear a newer
         * operation's claim.
         */
        internal class AccountOperationClaim {
            private val owner =
                java.util.concurrent.atomic
                    .AtomicReference<Long?>(null)
            private val nextToken = AtomicLong(0L)

            fun tryClaim(): Long? {
                val token = nextToken.incrementAndGet()
                return if (owner.compareAndSet(null, token)) {
                    token
                } else {
                    null
                }
            }

            fun release(token: Long): Boolean =
                owner.compareAndSet(token, null)

            fun isClaimed(): Boolean = owner.get() != null
        }

        /** Round 16 Area A P2-3: database error flag
         *  derived from the failing-flow count. */
        internal fun databaseErrorFlagForCount(
            failingFlowCount: Long
        ): Boolean = failingFlowCount > 0L

        /**
         * Round 14 Area A P3-2: database-flow retry backoff
         * (1s doubling, capped at 30s) — a permanently
         * broken database retries gently instead of
         * spinning, and a transient failure recovers fast.
         */
        internal fun databaseRetryDelayMillis(attempt: Long): Long =
            (1_000L shl attempt.coerceIn(0L, 5L).toInt())
                .coerceAtMost(30_000L)

        /**
         * Round 15 Area A P2-5: a cancelled delete keeps
         * the persisted guard only when destructive steps
         * had started and the outcome is unknown — not
         * before anything destructive, not after success
         * (sign-out handoff owns it), and not after a
         * known failure was restored (account alive).
         */
        internal fun deleteCancelKeepsPersistedGuard(
            destructiveStarted: Boolean,
            deleteSucceeded: Boolean,
            knownFailureRestored: Boolean
        ): Boolean = destructiveStarted && !deleteSucceeded &&
            !knownFailureRestored
        const val AUTO_SYNC_INTERVAL_MILLIS = 5L * 60L * 1000L
        const val GROUP_FLUSH_DEBOUNCE_MILLIS = 1_500L
        // 27 Dec 2026: reuse window for a just-loaded
        // group period-histories state (see
        // loadGroupPeriodHistories).
        const val GROUP_PERIOD_HISTORIES_REUSE_MS = 120_000L
        // Round 6 Area A P2: delete bounds (well under the
        // persisted guard's 10-minute expiry).
        const val DELETE_MUTATION_WAIT_TIMEOUT_MS = 10_000L
        // Round 9 Area A P3: export snapshot consistency retries.
        const val EXPORT_SNAPSHOT_ATTEMPTS = 3
        const val DELETE_PHASE_TIMEOUT_MS = 20_000L
        // Round 10 Area A P2-1: bound on holding the delete guard
        // for the post-delete sign-out (credential clear is itself
        // bounded at 5s; this is only a never-fires backstop).
        const val DELETE_SIGN_OUT_HANDOFF_TIMEOUT_MS = 30_000L
        // Fix 118 (Round 6 S6-P3-4): the last sync error is persisted so
        // Settings still shows it after a restart.
        private const val SYNC_ERROR_PREFS_NAME = "one_crore_sync_prefs"
        // Legacy unkeyed key (pre-Round 17): removed on init,
        // never read — see P3-3 at the init read.
        private const val KEY_LAST_SYNC_ERROR = "last_sync_error"

        /** Round 17 Area A P3-3: per-account sync-error key. */
        internal fun lastSyncErrorKey(userId: String): String =
            "last_sync_error|" + userId.trim()
        // Fix 163 (Round 10 L3-P3-3) + Round 13 Area A P3-2:
        // app taps and widget/floating taps share one
        // persisted 100-tap countdown, owned by
        // WidgetAndFloatingBridge (recordUnsyncedTap /
        // subtractUnsyncedTaps) — no mirrored prefs keys here.
    }
}
