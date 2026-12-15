package com.example.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.MainActivity
import com.example.R
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.filterDaysFromGroupAndJoin
import com.example.groups.mergeSelfGroupDays
import com.example.groups.sanitizeGroupMemberDays
import com.example.groups.isoWeekRangeForKey
import com.example.groups.sumDaysInRange
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import java.time.LocalDate
import java.util.concurrent.TimeUnit

// Fix 323 Item E (9 Dec 2026, owner order): at the end of each week, a
// LOCAL notification lists the week's Top 3 readers — ONLY that, no
// congrats notification (the code-134 on-open congrats already covers
// completing the target). Each member's phone fires it locally from the
// same data as the group history (own ledger + others' member_history
// docs), so every member sees the same Top 3. WorkManager cannot
// promise an exact Monday 00:00 (Doze/battery) — the worker runs every
// 6 hours and fires once per group for the most recently finished ISO
// week (Monday morning-ish, accepted by the owner, Q7).
//
// Ranking data is MAIN_DUROOD only. A member with 0 in the closed week
// never appears; fewer than 3 readers with counts > 0 → only those are
// listed; nobody read → skip silently (and do NOT mark fired, so a late
// sync can still fire it later in the week). A Firestore failure
// retries the whole run (Result.retry) — never notify on partial data.
// Tap opens the app (no group deep-link plumbing exists).

/**
 * Groups this user may be notified about: Durood groups they are
 * actually a member of. The local registry can hold groups from
 * another account on the same phone (or a group they left/were
 * removed from whose local copy lingers) — notifying for those
 * leaks another group's readers and reads member_history docs the
 * rules will deny.
 */
fun top3EligibleGroups(groups: List<GroupItem>, currentUserId: String): List<GroupItem> =
    groups.filter { group ->
        group.type == GroupType.MAIN_DUROOD &&
            group.members.any { it.userId == currentUserId }
    }

/** Top 3 by closed-week total, count > 0 only, most-read first. */
fun rankClosedWeekTopThree(totals: List<Pair<String, Long>>): List<Pair<String, Long>> =
    totals.filter { it.second > 0 }.sortedByDescending { it.second }.take(3)

/**
 * Exact owner-approved wording (proper English; only non-English is
 * مَاشَاءَ اللّٰهُ with airaab). Ranked entries are "1. Name (count)"
 * joined by spaces; counts are raw (no comma formatting).
 */
fun formatTopThreeMessage(topThree: List<Pair<String, Long>>): String {
    val ranked = topThree.mapIndexed { index, (name, count) -> "${index + 1}. $name ($count)" }
        .joinToString(" ")
    return "Top 3 readers of the week: $ranked — مَاشَاءَ اللّٰهُ, they read the most Durood Pak!"
}

class GroupWeeklyTop3Worker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        // Round 1 Area C: gate on Top 3's OWN channel (created
        // first), not the reminder channel — and return without
        // marking fired, so re-enabling the channel lets a later
        // run still post this week's Top 3.
        ensureNotificationChannel(context)
        if (!ReminderScheduler.areNotificationsAllowed(context, CHANNEL_ID)) {
            return Result.success()
        }
        val currentUser = Firebase.auth.currentUser ?: return Result.success()
        val today = LocalDate.now()
        val closedWeekKey = GroupLogic.currentIsoWeekKey(today.minusDays(7))
        val (weekStart, weekEnd) = isoWeekRangeForKey(closedWeekKey) ?: return Result.success()
        val groups = top3EligibleGroups(
            GroupRepository.getAllGroups(context),
            currentUser.uid
        )
        var anyRetry = false
        for (group in groups) {
            // P3: fired key is PER USER — two accounts on one phone
            // each get their own Top 3 (the old key let the first
            // account's notification suppress the second's).
            val firedKey = "group_top3_notified_${currentUser.uid}_${group.id}_$closedWeekKey"
            if (isFired(context, firedKey)) continue
            val outcome = runCatching {
                notifyTopThreeForGroup(context, group, weekStart, weekEnd, currentUser.uid)
            }
            outcome.onFailure { err ->
                // P2-9: worker cancellation is not a retryable
                // partial failure — let it cancel the run.
                if (err is kotlinx.coroutines.CancellationException) throw err
                Log.w(TAG, "Group ${group.id} Top 3 deferred (${err.message})")
                anyRetry = true
            }
            if (outcome.getOrNull() == true) {
                markFired(context, firedKey)
            }
        }
        return if (anyRetry) Result.retry() else Result.success()
    }

    /**
     * Returns true if the notification posted, false if nobody read in
     * the closed week (skip silently, NOT marked fired). Throws on a
     * Firestore failure so the caller retries instead of ranking on
     * partial data.
     */
    private suspend fun notifyTopThreeForGroup(
        context: Context,
        group: GroupItem,
        weekStart: LocalDate,
        weekEnd: LocalDate,
        currentUserId: String
    ): Boolean {
        val totals = ArrayList<Pair<String, Long>>(group.members.size)
        for (member in group.members) {
            val days = if (member.userId == currentUserId) {
                // P3 doc fallback: after sign-out / on a second device
                // the local ledger is empty and the member's own days
                // live only in their member_history doc — merge both
                // (ledger wins) like the group screens do.
                // P2-16: a failed self-doc fetch RETRIES the whole
                // run (getOrThrow, like other members) — ranking on
                // the ledger alone posts a partial Top 3 and marks
                // the week fired.
                val ledgerDays = GroupRepository
                    .readGroupDailyLedgerForGroup(context, group.id, currentUserId)
                val docDays = GroupRepository
                    .fetchMemberHistory(context, group.id, currentUserId)
                    .getOrThrow().days
                filterDaysFromGroupAndJoin(
                    mergeSelfGroupDays(ledgerDays, docDays),
                    group.createdAtMillis, member.joinedAtMillis
                )
            } else {
                // A missing doc is SUCCESS with empty days (the
                // empty-success contract), so that member is 0. A real
                // failure throws (getOrThrow) and the caller retries.
                val doc = GroupRepository.fetchMemberHistory(context, group.id, member.userId).getOrThrow()
                filterDaysFromGroupAndJoin(doc.days, group.createdAtMillis, member.joinedAtMillis)
            }
            totals += member.displayName to sumDaysInRange(sanitizeGroupMemberDays(days, member), weekStart, weekEnd)
        }
        val topThree = rankClosedWeekTopThree(totals)
        if (topThree.isEmpty()) return false
        // Only a notification that actually posted counts as fired.
        return postNotification(context, group, formatTopThreeMessage(topThree))
    }

    private fun postNotification(context: Context, group: GroupItem, message: String): Boolean {
        val appContext = context.applicationContext
        // Round 2 Area C: recheck the channel AT POST TIME. The
        // doWork gate ran before the (slow) member-history fetches;
        // disabling the channel / revoking permission in between
        // still posted — and marked the week fired. Returning false
        // leaves it unfired for a later run.
        if (!canPostTop3(appContext)) return false
        val openAppIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            appContext,
            NOTIFICATION_REQUEST_CODE,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_one_crore)
            .setContentTitle(group.name)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        return try {
            NotificationManagerCompat.from(appContext).notify(notificationIdFor(group), notification)
            true
        } catch (_: SecurityException) {
            // Permission revoked between the check and the post — not
            // fired; a later run can still post it.
            false
        }
    }

    private fun isFired(context: Context, key: String): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(key, false)

    private fun markFired(context: Context, key: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(key, true).commit()
    }

    companion object {
        private const val TAG = "GroupWeeklyTop3Worker"
        const val CHANNEL_ID = "one_crore_group_weekly_top3"
        private const val UNIQUE_PERIODIC_TOP3_WORK = "one_crore_group_weekly_top3"
        private const val PREFS_NAME = "one_crore_group_top3_prefs"
        private const val NOTIFICATION_REQUEST_CODE = 0

        // One notification per group (a new week's Top 3 replaces the old one).
        private fun notificationIdFor(group: GroupItem): Int =
            "group_top3_${group.id}".hashCode()

        // Round 2 Area C: the post-time channel check (see
        // postNotification) — own channel, rechecked right before
        // posting, not only at the start of the run.
        internal fun canPostTop3(context: Context): Boolean {
            ensureNotificationChannel(context)
            return ReminderScheduler.areNotificationsAllowed(context, CHANNEL_ID)
        }

        fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.group_top3_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = context.getString(R.string.group_top3_channel_desc)
                }
                manager.createNotificationChannel(channel)
            }
        }

        // 6-hour periodic check (same pattern as SyncWorker.enqueuePeriodicSync).
        // KEEP makes repeat calls a no-op; called once at app start.
        fun enqueuePeriodic(context: Context) {
            val appContext = context.applicationContext
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<GroupWeeklyTop3Worker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            try {
                WorkManager.getInstance(appContext)
                    .enqueueUniquePeriodicWork(
                        UNIQUE_PERIODIC_TOP3_WORK,
                        ExistingPeriodicWorkPolicy.KEEP,
                        request
                    )
            } catch (_: IllegalStateException) {
                // Ignored in test environments where WorkManager is intentionally uninitialized
            }
        }
    }
}
