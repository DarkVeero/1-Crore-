package com.example.notifications

import com.example.safeGetBoolean
import com.example.safeGetInt
import com.example.safeGetLong
import com.example.boundedDisplayCount
import com.example.boundedDisplayDailyTarget
import com.example.safeGetString

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.MainActivity
import com.example.R
import com.example.data.local.AppDatabase
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.NumberFormat
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.concurrent.TimeUnit

val Context.reminderPrefs by preferencesDataStore(name = "reminder_prefs")

data class SavedReminderSchedule(
    val userId: String?,
    val enabled: Boolean,
    val r1Hour: Int,
    val r1Minute: Int,
    val r2Hour: Int,
    val r2Minute: Int
)

object ReminderScheduler {
    const val CHANNEL_ID = "one_crore_daily_reminders"
    const val EXTRA_SLOT = "extra_slot"
    // Round 1 Area C: the intended trigger instant rides with the
    // alarm/work so a delivery delayed past midnight is recognised
    // as yesterday's slot, not today's.
    const val EXTRA_TRIGGER_MILLIS = "extra_trigger_millis"
    private const val REQUEST_CODE_SLOT_1 = 1001
    private const val REQUEST_CODE_SLOT_2 = 1002
    // Round 29 Area A F1: the tray ids the two reminder
    // slots post under (2000 + slot). Named so cancelAll
    // retracts exactly what evaluateAndSendReminder posts.
    // Announcement tray items (id 4000, tagged) belong to
    // AnnouncementNotificationHelper, not this scheduler.
    internal const val NOTIFICATION_ID_SLOT_1 = 2001
    internal const val NOTIFICATION_ID_SLOT_2 = 2002
    private const val MAX_NOTIFICATIONS_PER_DAY = 2

    private const val SCHEDULE_PREFS_NAME = "one_crore_reminder_schedule_prefs"
    private const val KEY_CFG_USER_ID = "cfg_user_id"
    private const val KEY_CFG_ENABLED = "cfg_enabled"
    private const val KEY_CFG_R1_HOUR = "cfg_r1_hour"
    private const val KEY_CFG_R1_MIN = "cfg_r1_min"
    private const val KEY_CFG_R2_HOUR = "cfg_r2_hour"
    private const val KEY_CFG_R2_MIN = "cfg_r2_min"
    private const val KEY_HAS_CFG = "has_cfg"
    private const val KEY_DUE_SLOT_1_MILLIS = "due_slot_1_millis"
    private const val KEY_DUE_SLOT_2_MILLIS = "due_slot_2_millis"

    private const val WORK_SLOT_1 = "one_crore_reminder_slot_1"
    private const val WORK_SLOT_2 = "one_crore_reminder_slot_2"
    private const val WORK_PERIODIC_SAFEGUARD = "one_crore_reminder_periodic_safeguard"

    private val KEY_SENT_DATE = stringPreferencesKey("reminder_sent_date")
    private val KEY_SENT_COUNT = intPreferencesKey("reminder_sent_count")
    private val KEY_LAST_SENT_SLOT_1_DATE = stringPreferencesKey("reminder_slot_1_sent_date")
    private val KEY_LAST_SENT_SLOT_2_DATE = stringPreferencesKey("reminder_slot_2_sent_date")

    private val evalMutex = Mutex()

    // Round 3 Area A P3: only slots 1 and 2 exist. An invalid slot
    // (crafted intent/work data) used to fall through to slot-2
    // handling in the quota helpers and fire as slot 2.
    internal fun isValidSlot(slot: Int?): Boolean = slot == 1 || slot == 2

    /**
     * Round 9 Area A P2: may reminders arm for [targetUid]?
     * The deletion guard alone let a stale schedule re-arm
     * after sign-out (cancelAll, then a late profile/sync path
     * armed again for the signed-out account). Rules:
     * - explicit signed-out marker: never;
     * - a signed-in Firebase user: only that uid;
     * - no Firebase user and no signed-out marker: the boot
     *   window (auth not restored yet) — arming is safe
     *   because evaluateAndSendReminder re-checks the uid
     *   before it notifies or re-arms.
     */
    internal fun reminderUidAllowed(
        signedOut: Boolean,
        authAvailable: Boolean,
        firebaseUid: String?,
        targetUid: String?
    ): Boolean {
        // Round 41 Area A F3: bounded uid judge —
        // a mega stored config uid was trim-copied
        // and trusted as the reminder identity.
        val target = WidgetAndFloatingBridge
            .boundedUidOrNull(targetUid) ?: return false
        if (signedOut) return false
        val firebase = WidgetAndFloatingBridge
            .boundedUidOrNull(firebaseUid)
        if (authAvailable && firebase != null) {
            return firebase == target
        }
        return true
    }

    private fun reminderUidAllowedNow(
        context: Context,
        targetUid: String?
    ): Boolean {
        val identity = WidgetAndFloatingBridge.firebaseIdentity()
        return reminderUidAllowed(
            signedOut = WidgetAndFloatingBridge.isSignedOut(context),
            authAvailable = identity.authAvailable,
            firebaseUid = identity.uid,
            targetUid = targetUid
        )
    }

    /**
     * Round 6 Area C (P3): setup-completed resolution. The Room
     * profile is the truth when it exists — a profile that says
     * setup is NOT completed must never be overridden by the saved
     * schedule config. The old `profile?.setupCompleted == true ||
     * savedCfg belongs to uid` fallback was self-fulfilling:
     * evaluateAndSendReminder itself saved a config carrying the
     * uid (scheduleReminders always persists one), so the NEXT
     * evaluation read its own config back as proof of setup and
     * reminders fired for a user who never completed it. The
     * saved-config fallback now applies only when there is no
     * profile row at all (the case it was written for).
     */
    internal fun resolveSetupCompleted(
        profileSetupCompleted: Boolean?,
        savedConfigUserId: String?,
        uid: String
    ): Boolean = profileSetupCompleted
        ?: (savedConfigUserId != null && savedConfigUserId == uid)

    fun isTargetIncomplete(todayCount: Long, dailyTarget: Long): Boolean {
        // Round 41 Area A F4: corrupt target (Int.MAX)
        // / negative today judged clamped, matching
        // the tray text — raw row untouched.
        return boundedDisplayCount(todayCount) <
            boundedDisplayDailyTarget(
                dailyTarget.coerceIn(
                    1L, Int.MAX_VALUE.toLong()
                ).toInt()
            ).toLong()
    }

    /**
     * Round 31 Area A F4: retract the posted reminder
     * tray items (both slots). A reminder says
     * "Today's target ... is not complete yet
     * (today / target, remaining)" — once today
     * reaches the target that item is stale, but
     * nothing retracted it (autoCancel on tap only),
     * so it sat in the shade contradicting the
     * completed count. Only this scheduler's two
     * slot ids; never throws.
     */
    fun cancelPostedReminders(context: Context) {
        try {
            val nm = NotificationManagerCompat.from(
                context.applicationContext
            )
            nm.cancel(NOTIFICATION_ID_SLOT_1)
            nm.cancel(NOTIFICATION_ID_SLOT_2)
        } catch (_: Exception) {
        }
    }

    /**
     * Round 32 Area A F3: retract posted reminders if
     * today has reached the target, judged from Room.
     * The VM's count hook only runs while the VM lives
     * — completion through the floating pill / widget
     * (WidgetAndFloatingBridge) or a SyncWorker pull
     * left "target not complete yet" in the tray. Those
     * paths call this after their write/sync. Returns
     * true when it cancelled. Never throws.
     */
    suspend fun cancelPostedRemindersIfTargetComplete(
        context: Context,
        userId: String,
        dbOverride: AppDatabase? = null,
        todayKey: String = LocalDate.now().toString()
    ): Boolean {
        val cleanUserId = WidgetAndFloatingBridge
            .boundedUidOrNull(userId) ?: return false
        // Only today's completion retracts today's
        // reminder; a backdated write must not.
        if (todayKey != LocalDate.now().toString()) {
            return false
        }
        return try {
            val db = dbOverride
                ?: AppDatabase.getInstance(
                    context.applicationContext
                )
            val profile = db.userProfileDao()
                .getProfile(cleanUserId) ?: return false
            if (!profile.setupCompleted) return false
            val todayCount = db.dailyCountDao()
                .getDay(cleanUserId, todayKey)?.count ?: 0L
            if (isTargetIncomplete(
                    todayCount,
                    profile.dailyTarget.toLong()
                )
            ) {
                false
            } else {
                cancelPostedReminders(context)
                true
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Round 31 Area A F4: how long a reminder posted
     * at [now] may stay in the tray — until local
     * midnight, when its "Today's target" counts
     * become yesterday's. Always positive (a post in
     * the last millisecond of the day still gets
     * that millisecond). Pure for tests.
     */
    internal fun millisUntilMidnight(now: ZonedDateTime): Long {
        val midnight = now.toLocalDate().plusDays(1)
            .atStartOfDay(now.zone)
        return Duration.between(now, midnight)
            .toMillis().coerceAtLeast(1L)
    }

    /**
     * Round 31 Area A F4: build the reminder
     * notification. setTimeoutAfter(midnight) so an
     * untouched item cannot greet the user next
     * morning with yesterday's counts (API 26+;
     * pre-26 the completion cancel and the sign-out
     * cancel cover it). Extracted for tests.
     */
    internal fun buildReminderNotification(
        context: Context,
        message: String,
        contentIntent: PendingIntent,
        now: ZonedDateTime
    ): Notification =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_one_crore)
            .setContentTitle("1 Crore — Daily Target")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setTimeoutAfter(millisUntilMidnight(now))
            .build()

    /**
     * Round 42 Area A F2: one coercion for a raw
     * profile/saved reminder time. computeNextTrigger
     * and the saved config already clamped 99:99 to
     * 23:59 at fire/store time, but the duplicate
     * guards compared the RAW pair — r1 99:99 + r2
     * 23:59 both fired 23:59 (two tray items, quota
     * spent twice) where Settings promises one.
     * Pure for tests.
     */
    internal fun coercedReminderTime(
        hour: Int,
        minute: Int
    ): Pair<Int, Int> =
        hour.coerceIn(0, 23) to minute.coerceIn(0, 59)

    fun computeNextTrigger(
        now: ZonedDateTime,
        hour: Int,
        minute: Int,
        minAdvanceSeconds: Long = 0L
    ): ZonedDateTime {
        val threshold = now.plusSeconds(minAdvanceSeconds.coerceAtLeast(0L))
        var trigger = now.withHour(hour.coerceIn(0, 23))
            .withMinute(minute.coerceIn(0, 59))
            .withSecond(0)
            .withNano(0)
        if (!trigger.isAfter(threshold)) {
            trigger = trigger.plusDays(1)
        }
        return trigger
    }

    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.reminder_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.reminder_channel_desc)
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            manager.createNotificationChannel(channel)
        }
    }

    fun areNotificationsAllowed(
        context: Context,
        channelId: String = CHANNEL_ID
    ): Boolean {
        val nmCompat = NotificationManagerCompat.from(context)
        if (!nmCompat.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val sysManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            // Round 1 Area C: check the CALLER's channel — Top 3 was
            // gated on the reminder channel, so disabling reminders
            // silenced Top 3 and disabling Top 3 did not stop it
            // marking itself fired.
            val channel = sysManager?.getNotificationChannel(channelId)
            if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
                return false
            }
        }
        return true
    }

    fun getSavedScheduleConfig(context: Context): SavedReminderSchedule? {
        val prefs = context.applicationContext.getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.safeGetBoolean(KEY_HAS_CFG, false)) return null
        return SavedReminderSchedule(
            userId = WidgetAndFloatingBridge.boundedUidOrNull(
                prefs.safeGetString(KEY_CFG_USER_ID, null)
            ),
            enabled = prefs.safeGetBoolean(KEY_CFG_ENABLED, true),
            r1Hour = prefs.safeGetInt(KEY_CFG_R1_HOUR, 18).coerceIn(0, 23),
            r1Minute = prefs.safeGetInt(KEY_CFG_R1_MIN, 0).coerceIn(0, 59),
            r2Hour = prefs.safeGetInt(KEY_CFG_R2_HOUR, 21).coerceIn(0, 23),
            r2Minute = prefs.safeGetInt(KEY_CFG_R2_MIN, 0).coerceIn(0, 59)
        )
    }

    private fun saveScheduleConfig(
        context: Context,
        userId: String?,
        enabled: Boolean,
        r1Hour: Int,
        r1Minute: Int,
        r2Hour: Int,
        r2Minute: Int
    ) {
        val existingUid = getSavedScheduleConfig(context)?.userId
        val resolvedUid = WidgetAndFloatingBridge
            .boundedUidOrNull(userId) ?: existingUid
        context.applicationContext
            .getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HAS_CFG, true)
            .putString(KEY_CFG_USER_ID, resolvedUid)
            .putBoolean(KEY_CFG_ENABLED, enabled)
            .putInt(KEY_CFG_R1_HOUR, r1Hour.coerceIn(0, 23))
            .putInt(KEY_CFG_R1_MIN, r1Minute.coerceIn(0, 59))
            .putInt(KEY_CFG_R2_HOUR, r2Hour.coerceIn(0, 23))
            .putInt(KEY_CFG_R2_MIN, r2Minute.coerceIn(0, 59))
            .apply()
    }

    suspend fun scheduleReminders(
        context: Context,
        enabled: Boolean,
        r1Hour: Int,
        r1Minute: Int,
        r2Hour: Int,
        r2Minute: Int,
        userId: String? = null,
        minAdvanceSecondsSlot1: Long = 0L,
        minAdvanceSecondsSlot2: Long = 0L,
        now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault())
    ) = WidgetAndFloatingBridge.withDeletionGuardLock {
        scheduleRemindersLocked(
            context, enabled, r1Hour, r1Minute, r2Hour, r2Minute,
            userId, minAdvanceSecondsSlot1, minAdvanceSecondsSlot2, now
        )
    }

    // Round 7 Area A P2: check+arm runs under the deletion
    // guard lock (this body never suspends), so begin/delete
    // cancelAll cannot interleave between the guard check and
    // the alarm/work arming.
    private fun scheduleRemindersLocked(
        context: Context,
        enabled: Boolean,
        r1Hour: Int,
        r1Minute: Int,
        r2Hour: Int,
        r2Minute: Int,
        userId: String? = null,
        minAdvanceSecondsSlot1: Long = 0L,
        minAdvanceSecondsSlot2: Long = 0L,
        now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault())
    ) {
        // Round 42 Area A F2: coerce at this choke —
        // save, arming, sameSlotTime and due-marker
        // keeping all judge the clamped pair, so a
        // raw 99:99 slot duplicates a real 23:59 slot
        // no longer (slot 2 stands down / never arms).
        val (safeR1Hour, safeR1Minute) =
            coercedReminderTime(r1Hour, r1Minute)
        val (safeR2Hour, safeR2Minute) =
            coercedReminderTime(r2Hour, r2Minute)
        val appContext = context.applicationContext
        // Round 6 Area A P1: scheduling refuses during account
        // deletion — a sync/profile path landing mid-delete used
        // to re-arm reminders after the delete's cancelAll, and
        // they then fired for the deleted account. The failed-
        // delete restore reschedules after the guard clears.
        if (WidgetAndFloatingBridge.isDeletionInProgress(appContext, userId)) return
        // Round 9 Area A P2: uid check at schedule time (see
        // reminderUidAllowed). A blank uid may only DISARM
        // (the not-setup evaluate path) and never while signed
        // out — saving a config then would resurrect one that
        // cancelAll just wiped.
        if (WidgetAndFloatingBridge.isSignedOut(appContext)) return
        if (WidgetAndFloatingBridge
                .boundedUidOrNull(userId) == null
        ) {
            if (enabled) return
        } else if (!reminderUidAllowedNow(appContext, userId)) {
            return
        }
        saveScheduleConfig(
            context = appContext,
            userId = userId,
            enabled = enabled,
            r1Hour = safeR1Hour,
            r1Minute = safeR1Minute,
            r2Hour = safeR2Hour,
            r2Minute = safeR2Minute
        )

        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (!enabled) {
            // Round 2 Area C: disabling reminders cancels alarms/work
            // ONLY. cancelAll also wiped the saved config (times,
            // enabled flag just saved above) and the sent-quota, so
            // re-enabling the same day reset the 2-per-day quota and
            // lost the chosen times. cancelAll stays for logout /
            // delete-account, where the wipe is the point. Due
            // markers clear so no catch-up fires while disabled.
            if (alarmManager != null) cancelAlarmsOnly(appContext, alarmManager)
            cancelReminderWork(appContext)
            // Round 32 Area A F3: disabling reminders
            // also retracts the already-posted tray
            // items — cancelling alarms alone left
            // "target not complete yet" sitting in the
            // shade after the user turned reminders off.
            cancelPostedReminders(appContext)
            appContext.getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_DUE_SLOT_1_MILLIS)
                .remove(KEY_DUE_SLOT_2_MILLIS)
                .apply()
            return
        }

        if (alarmManager != null) {
            cancelAlarmsOnly(appContext, alarmManager)
        }

        val trigger1Millis = scheduleSlot(
            context = appContext,
            alarmManager = alarmManager,
            slot = 1,
            hour = safeR1Hour,
            minute = safeR1Minute,
            requestCode = REQUEST_CODE_SLOT_1,
            minAdvanceSeconds = minAdvanceSecondsSlot1,
            now = now
        )
        // Fix R5-U-P3-6 (Round 5): when both slots share a time, arming
        // slot 2 as well only wastes an alarm + a WorkManager backup —
        // slot 1 already rings at that time (and the evaluate-time
        // stand-down used to be the only guard). Skip it entirely.
        val sameSlotTime = safeR1Hour == safeR2Hour &&
            safeR1Minute == safeR2Minute
        val trigger2Millis = if (sameSlotTime) 0L else scheduleSlot(
            context = appContext,
            alarmManager = alarmManager,
            slot = 2,
            hour = safeR2Hour,
            minute = safeR2Minute,
            requestCode = REQUEST_CODE_SLOT_2,
            minAdvanceSeconds = minAdvanceSecondsSlot2,
            now = now
        )

        // Store the scheduled trigger times (preserve an earlier today trigger only if it hasn't fired yet)
        val schedPrefs = appContext.getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
        val nowMillis = now.toInstant().toEpochMilli()
        val prevDue1 = schedPrefs.safeGetLong(KEY_DUE_SLOT_1_MILLIS, 0L)
        val prevDue2 = schedPrefs.safeGetLong(KEY_DUE_SLOT_2_MILLIS, 0L)
        // Round 2 Area C: keep a past due marker only when it still
        // matches the slot's configured time AND the next trigger is
        // tomorrow (today's slot already passed). If the user moved
        // the slot LATER today, the new trigger is still today and
        // the stale earlier marker made catch-up fire at once for a
        // time the user had just moved away from.
        val keepPrev1 = shouldKeepDueMarker(prevDue1, trigger1Millis, safeR1Hour, safeR1Minute, now)
        val keepPrev2 = shouldKeepDueMarker(prevDue2, trigger2Millis, safeR2Hour, safeR2Minute, now)

        schedPrefs.edit()
            .putLong(KEY_DUE_SLOT_1_MILLIS, if (keepPrev1 && minAdvanceSecondsSlot1 == 0L) prevDue1 else trigger1Millis)
            .putLong(KEY_DUE_SLOT_2_MILLIS, if (sameSlotTime) 0L else if (keepPrev2 && minAdvanceSecondsSlot2 == 0L) prevDue2 else trigger2Millis)
            .apply()

        scheduleWorkManagerBackup(appContext, slot = 1, triggerMillis = trigger1Millis, nowMillis = nowMillis)
        if (!sameSlotTime) {
            scheduleWorkManagerBackup(appContext, slot = 2, triggerMillis = trigger2Millis, nowMillis = nowMillis)
        } else {
            // Round 3 Area C: same-time slot 2 — cancel a backup
            // armed by an earlier (different-times) schedule, not
            // just skip arming a new one. The stale backup fired
            // slot 2 at the old time; the evaluate stand-down was
            // the only guard.
            runCatching {
                WorkManager.getInstance(appContext).cancelUniqueWork(WORK_SLOT_2)
            }
        }
        ensurePeriodicSafeguardWork(appContext)
    }

    // Round 2 Area C: a past due marker survives a reschedule only
    // if it is today's occurrence of the CURRENT slot time and the
    // next trigger is not later today (slot moved later / not yet
    // due today both mean the new trigger owns the marker).
    internal fun shouldKeepDueMarker(
        prevDueMillis: Long,
        nextTriggerMillis: Long,
        slotHour: Int,
        slotMinute: Int,
        now: ZonedDateTime
    ): Boolean {
        val nowMillis = now.toInstant().toEpochMilli()
        if (prevDueMillis !in 1L..nowMillis) return false
        if (!isSameLocalDate(prevDueMillis, now)) return false
        // Next trigger still today -> the slot was moved later (or
        // re-armed for later today); the stale marker must not fire.
        if (nextTriggerMillis > nowMillis && isSameLocalDate(nextTriggerMillis, now)) {
            return false
        }
        val prev = java.time.Instant.ofEpochMilli(prevDueMillis).atZone(now.zone)
        return prev.hour == slotHour.coerceIn(0, 23) &&
            prev.minute == slotMinute.coerceIn(0, 59)
    }

    // Round 2 Area C: early-fire / clock-back guard. An alarm whose
    // intended trigger is still in the future (clock moved back, or
    // a delivery hours early) must not fire now; a small tolerance
    // covers RTC wakeups just before the slot.
    internal const val EARLY_FIRE_TOLERANCE_MILLIS = 5L * 60L * 1000L

    internal fun isTriggerDue(
        nowMillis: Long,
        expectedTriggerMillis: Long,
        toleranceMillis: Long = EARLY_FIRE_TOLERANCE_MILLIS
    ): Boolean = nowMillis >= expectedTriggerMillis - toleranceMillis

    private fun isSameLocalDate(epochMillis: Long, reference: ZonedDateTime): Boolean {
        val date = java.time.Instant.ofEpochMilli(epochMillis)
            .atZone(reference.zone)
            .toLocalDate()
        return date == reference.toLocalDate()
    }

    @SuppressLint("MissingPermission")
    private fun scheduleSlot(
        context: Context,
        alarmManager: AlarmManager?,
        slot: Int,
        hour: Int,
        minute: Int,
        requestCode: Int,
        minAdvanceSeconds: Long,
        now: ZonedDateTime
    ): Long {
        val trigger = computeNextTrigger(
            now = now,
            hour = hour,
            minute = minute,
            minAdvanceSeconds = minAdvanceSeconds
        )
        val triggerMillis = trigger.toInstant().toEpochMilli()

        if (alarmManager != null) {
            val intent = Intent(context, ReminderReceiver::class.java).apply {
                putExtra(EXTRA_SLOT, slot)
                putExtra(EXTRA_TRIGGER_MILLIS, triggerMillis)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
            if (canExact) {
                try {
                    // minSdk 23: setExactAndAllowWhileIdle exists on every
                    // device the app can install on; no pre-M path (the old
                    // API 21-22 setExact branch was dead code — R4-U-P3-2).
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerMillis,
                        pendingIntent
                    )
                } catch (_: SecurityException) {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerMillis,
                        pendingIntent
                    )
                }
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerMillis,
                    pendingIntent
                )
            }
        }
        return triggerMillis
    }

    private fun scheduleWorkManagerBackup(
        context: Context,
        slot: Int,
        triggerMillis: Long,
        nowMillis: Long
    ) {
        if (!isValidSlot(slot)) return
        try {
            val delayMillis = (triggerMillis - nowMillis).coerceAtLeast(1_000L)
            val workName = if (slot == 1) WORK_SLOT_1 else WORK_SLOT_2
            val request = OneTimeWorkRequestBuilder<ReminderCheckWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(EXTRA_SLOT to slot, EXTRA_TRIGGER_MILLIS to triggerMillis))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                workName,
                ExistingWorkPolicy.REPLACE,
                request
            )
        } catch (_: Exception) {
            // Safe no-op in tests where WorkManager is not initialized
        }
    }

    private fun ensurePeriodicSafeguardWork(context: Context) {
        try {
            val request = PeriodicWorkRequestBuilder<ReminderCheckWorker>(
                30,
                TimeUnit.MINUTES
            ).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_PERIODIC_SAFEGUARD,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        } catch (_: Exception) {
        }
    }

    private fun cancelAlarmsOnly(context: Context, alarmManager: AlarmManager) {
        listOf(1 to REQUEST_CODE_SLOT_1, 2 to REQUEST_CODE_SLOT_2).forEach { (slot, code) ->
            // PendingIntent identity ignores extras, so the trigger
            // extra is not needed to match/cancel the armed alarm.
            val intent = Intent(context, ReminderReceiver::class.java).apply {
                putExtra(EXTRA_SLOT, slot)
            }
            val pi = PendingIntent.getBroadcast(
                context,
                code,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                alarmManager.cancel(pi)
            }
        }
    }

    // Round 1 S-P2-6 (SM-D1): was a plain fun that runBlocking-blocked the
    // calling thread (the main thread on sign-out / delete-account) to clear
    // DataStore. Now suspend — every call site already runs in a coroutine.
    suspend fun cancelAll(context: Context, alarmManager: AlarmManager? = null) {
        // Wipe the saved schedule config and the reminder quota (last-sent) state so
        // reminders cannot resurrect from stale persisted state after logout / delete account.
        // Round 8 Area A P2 (cancelAll lock): scheduleReminders
        // arms under the deletion guard lock, but cancelAll ran
        // unlocked — a schedule landing between the prefs clear
        // and the alarm/work cancel re-armed alarms + backup
        // work after cancelAll, resurrecting reminders for the
        // signed-out/deleted account. The DataStore quota clear
        // suspends, so it runs first (outside the lock); the
        // synchronous prefs/alarm/work teardown then runs in
        // ONE guard-lock section, atomic against arming: a
        // schedule before it is torn down here, a schedule
        // after it is a fresh arm (and still refuses for the
        // deleting uid via the guard check).
        // Round 14 Area A P3-6: CancellationException was
        // swallowed by the bare catch — a cancelled
        // sign-out/delete kept tearing down (and reported
        // success to a caller that had already been
        // cancelled). The synchronous teardown still runs
        // (alarms must not resurrect for a signed-out /
        // deleted account), then cancellation propagates.
        var cancellation: kotlinx.coroutines.CancellationException? =
            null
        try {
            context.applicationContext.reminderPrefs.edit { it.clear() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancellation = e
        } catch (_: Exception) {
        }
        WidgetAndFloatingBridge.withDeletionGuardLock {
            try {
                context.applicationContext
                    .getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply()
            } catch (_: Exception) {
            }
            val am = alarmManager ?: (context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)
            if (am != null) {
                cancelAlarmsOnly(context, am)
            }
            cancelReminderWork(context)
            // Round 29 Area A F1: also retract any reminder
            // already POSTED to the tray — cancelling
            // alarms/work/prefs left "Today's target of X
            // is not complete yet (today / target,
            // remaining)" sitting in the shade after
            // sign-out / account deletion, naming the
            // previous account's counts. Only this
            // scheduler's two slot ids; announcement tray
            // items are AnnouncementNotificationHelper's.
            cancelPostedReminders(context)
        }
        cancellation?.let { throw it }
    }

    private fun cancelReminderWork(context: Context) {
        try {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(WORK_SLOT_1)
            wm.cancelUniqueWork(WORK_SLOT_2)
            wm.cancelUniqueWork(WORK_PERIODIC_SAFEGUARD)
        } catch (_: Exception) {
        }
    }

    suspend fun rescheduleFromSavedStateIfPossible(
        context: Context,
        dbOverride: AppDatabase? = null
    ) {
        val appContext = context.applicationContext
        // Round 9 Area A P2: signed out means signed out — the
        // Room profile of the last account must not re-arm its
        // reminders at startup/boot. (The boot window with
        // auth not yet restored has no signed-out marker and
        // still arms; evaluate re-checks before notifying.)
        if (WidgetAndFloatingBridge.isSignedOut(appContext)) return
        val db = dbOverride ?: AppDatabase.getInstance(appContext)
        val uid = resolveReminderUserId(appContext, db)
        if (uid != null && !reminderUidAllowedNow(appContext, uid)) return
        val profile = uid?.let { db.userProfileDao().getProfile(it) }

        // Fix (Round 11 C-NEW-8): at BOOT_COMPLETED Firebase auth is often
        // not restored yet, so currentUser is null and the old guard
        // silently no-op'd — reminders stayed unarmed until the next app
        // open (OneCroreApp.kt:49 is the only recovery). Fall back to the
        // resolved uid (saved schedule config / stored active user / latest
        // Room profile — resolveReminderUserId above); when signed in, uid
        // IS the current user's uid, so the signed-in path is unchanged.
        // Arming early is safe: evaluateAndSendReminder still requires
        // Firebase.auth.currentUser?.uid == uid before any reminder fires,
        // so a signed-out/deleted user never gets reminded from a stale
        // boot-time arming.
        if (uid != null && profile != null && profile.setupCompleted) {
            scheduleReminders(
                context = appContext,
                enabled = profile.remindersEnabled,
                r1Hour = profile.reminder1Hour,
                r1Minute = profile.reminder1Minute,
                r2Hour = profile.reminder2Hour,
                r2Minute = profile.reminder2Minute,
                userId = profile.userId
            )
        }
    }

    private suspend fun resolveReminderUserId(context: Context, db: AppDatabase): String? {
        // Round 41 Area A F3: every stored source is
        // bounded-judged; a mega config/DB uid reads
        // as absent instead of becoming the identity.
        WidgetAndFloatingBridge.boundedUidOrNull(
            runCatching { Firebase.auth.currentUser?.uid }
                .getOrNull()
        )?.let { return it }
        getSavedScheduleConfig(context)?.userId?.let {
            return it
        }
        WidgetAndFloatingBridge
            .getStoredActiveUserId(context)?.let {
                return it
            }
        return WidgetAndFloatingBridge.boundedUidOrNull(
            db.userProfileDao().getLatestUserId()
        )
    }

    /**
     * Round 12 Area A P3-6: which slots a catch-up evaluation
     * must fire, in order. Both slots due today (phone off /
     * app closed past both times) used to fire only slot 1 —
     * slot 2 waited for a later safeguard run that might land
     * after midnight, when its due marker no longer counted
     * as today and the reminder was simply lost.
     */
    internal fun dueCatchUpSlots(
        due1Millis: Long,
        due2Millis: Long,
        now: ZonedDateTime,
        lastSentSlot1Date: String?,
        lastSentSlot2Date: String?
    ): List<Int> {
        val nowMillis = now.toInstant().toEpochMilli()
        val todayKey = now.toLocalDate().toString()
        val slots = mutableListOf<Int>()
        if (due1Millis in 1L..nowMillis &&
            isSameLocalDate(due1Millis, now) &&
            lastSentSlot1Date != todayKey
        ) {
            slots.add(1)
        }
        if (due2Millis in 1L..nowMillis &&
            isSameLocalDate(due2Millis, now) &&
            lastSentSlot2Date != todayKey
        ) {
            slots.add(2)
        }
        return slots
    }

    suspend fun evaluateAndSendReminder(
        context: Context,
        slotOverride: Int?,
        allowCatchUp: Boolean = true,
        dbOverride: AppDatabase? = null,
        now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault()),
        expectedTriggerMillis: Long? = null
    ): Boolean = evalMutex.withLock {
        // P3-6: a catch-up run fires/advances EACH due slot
        // in this same evaluation (per-slot schedule advance
        // + quota mark inside the locked body), instead of
        // slot 1 only. An explicit slot (alarm/work delivery)
        // and a non-catch-up run keep the single-slot path.
        if (slotOverride == null && allowCatchUp) {
            val dueSlots = findDueCatchUpSlots(
                context.applicationContext, now
            )
            if (dueSlots.size > 1) {
                var anyFired = false
                for (dueSlot in dueSlots) {
                    val fired = evaluateAndSendReminderLocked(
                        context = context,
                        slotOverride = dueSlot,
                        allowCatchUp = true,
                        dbOverride = dbOverride,
                        now = now,
                        expectedTriggerMillis = null
                    )
                    anyFired = anyFired || fired
                }
                return@withLock anyFired
            }
        }
        evaluateAndSendReminderLocked(
            context = context,
            slotOverride = slotOverride,
            allowCatchUp = allowCatchUp,
            dbOverride = dbOverride,
            now = now,
            expectedTriggerMillis = expectedTriggerMillis
        )
    }

    private suspend fun evaluateAndSendReminderLocked(
        context: Context,
        slotOverride: Int?,
        allowCatchUp: Boolean = true,
        dbOverride: AppDatabase? = null,
        now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault()),
        expectedTriggerMillis: Long? = null
    ): Boolean {
        if (slotOverride != null && !isValidSlot(slotOverride)) return false
        val appContext = context.applicationContext
        val db = dbOverride ?: AppDatabase.getInstance(appContext)
        val uid = resolveReminderUserId(appContext, db) ?: return false
        // Round 6 Area A P1: an alarm/work run already in flight
        // when deletion starts must not send or re-arm.
        if (WidgetAndFloatingBridge.isDeletionInProgress(appContext, uid)) {
            return false
        }
        // R3-P2-39: a surviving alarm/WorkManager run must not remind a
        // logged-out or deleted user. cancelAll is the only defence today,
        // and it can fail part-way (or a run can already be in flight), so
        // the reminder itself checks the signed-in account matches the
        // resolved uid before doing anything.
        // Round 14 Area A P3-6: auth guard — direct
        // Firebase.auth throws when auth is not initialized
        // yet (boot/worker window); every other check in
        // this file already reads it guarded. Unavailable
        // auth means do not notify.
        if (runCatching { Firebase.auth.currentUser?.uid }
                .getOrNull() != uid
        ) {
            return false
        }
        val profile = db.userProfileDao().getProfile(uid)
        val savedCfg = getSavedScheduleConfig(appContext)

        val enabled = profile?.remindersEnabled ?: savedCfg?.enabled ?: false
        // Fix 178 (Round 10 L5-P3-8): the saved-config fallback
        // counts only when the config belongs to the current user.
        // Round 6 Area C (P3): and only when no profile row exists
        // (see resolveSetupCompleted — the fallback was
        // self-fulfilling via this function's own config save).
        val setupCompleted = resolveSetupCompleted(
            profileSetupCompleted = profile?.setupCompleted,
            savedConfigUserId = savedCfg?.userId,
            uid = uid
        )
        // Round 42 Area A F2: coerce the raw profile
        // pair BEFORE the reschedule and the slot-2
        // stand-down below — 99:99 vs 23:59 is the
        // same 23:59 slot, one tray item / quota.
        val (r1H, r1M) = coercedReminderTime(
            profile?.reminder1Hour ?: savedCfg?.r1Hour ?: 18,
            profile?.reminder1Minute ?: savedCfg?.r1Minute ?: 0
        )
        val (r2H, r2M) = coercedReminderTime(
            profile?.reminder2Hour ?: savedCfg?.r2Hour ?: 21,
            profile?.reminder2Minute ?: savedCfg?.r2Minute ?: 0
        )
        // Round 41 Area A F4: tray target clamped
        // to 1..ONE_CRORE (was Int.MAX/day raw).
        val dailyTarget = boundedDisplayDailyTarget(
            profile?.dailyTarget ?: 2600
        ).toLong()

        val activeSlot = slotOverride
            ?: findDueCatchUpSlots(appContext, now).firstOrNull()

        // Round 3 Area C (P2): capture today's due marker before
        // scheduleReminders advances it to tomorrow. If this
        // evaluation is BLOCKED (notifications off, target
        // complete, quota, catch-up not allowed, notify threw),
        // the marker is restored below — before, the advance
        // consumed it, so enabling notifications / editing the
        // count down later that day never caught up.
        val schedPrefsBefore = appContext
            .getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
        val prevDueMarker = when (activeSlot) {
            1 -> schedPrefsBefore.safeGetLong(KEY_DUE_SLOT_1_MILLIS, 0L)
            2 -> schedPrefsBefore.safeGetLong(KEY_DUE_SLOT_2_MILLIS, 0L)
            else -> 0L
        }
        fun restoreDueMarkerIfBlocked() {
            val slot = activeSlot ?: return
            if (!enabled || !setupCompleted) return
            // Round 9 Area A P2: a sign-out/delete landing
            // mid-evaluation must not resurrect the due marker
            // cancelAll just cleared.
            if (WidgetAndFloatingBridge.isSignedOut(appContext) ||
                WidgetAndFloatingBridge.isDeletionInProgress(appContext, uid) ||
                runCatching { Firebase.auth.currentUser?.uid }.getOrNull() != uid
            ) return
            val nowMillis = now.toInstant().toEpochMilli()
            if (prevDueMarker !in 1L..nowMillis) return
            if (!isSameLocalDate(prevDueMarker, now)) return
            appContext.getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(
                    if (slot == 1) KEY_DUE_SLOT_1_MILLIS else KEY_DUE_SLOT_2_MILLIS,
                    prevDueMarker
                )
                .apply()
        }

        // Round 9 Area A P2: re-check the uid immediately
        // before re-arming — the entry check ran before the
        // profile/config reads, and a sign-out in between
        // (cancelAll included) was undone by this reschedule.
        if (WidgetAndFloatingBridge.isSignedOut(appContext) ||
            WidgetAndFloatingBridge.isDeletionInProgress(appContext, uid) ||
            runCatching { Firebase.auth.currentUser?.uid }.getOrNull() != uid
        ) {
            return false
        }
        // Reschedule upcoming reminders; advance past today's window for the slot that just fired
        // so minor RTC wakeups (e.g. 17:59:59) don't re-trigger the same slot a second later.
        scheduleReminders(
            context = appContext,
            enabled = enabled && setupCompleted,
            r1Hour = r1H,
            r1Minute = r1M,
            r2Hour = r2H,
            r2Minute = r2M,
            // Round 6 Area C (P3): never stamp the uid into the
            // saved config before setup completes — that stamp is
            // exactly what the no-profile fallback reads as proof
            // of setup on a later evaluation.
            userId = if (setupCompleted) uid else null,
            minAdvanceSecondsSlot1 = if (activeSlot == 1) 120L else 0L,
            minAdvanceSecondsSlot2 = if (activeSlot == 2) 120L else 0L,
            now = now
        )

        if (!enabled || !setupCompleted) return false
        val slot = activeSlot ?: return false
        if (slotOverride == null && !allowCatchUp) {
            restoreDueMarkerIfBlocked()
            return false
        }

        // C-P3-5: both slots set to the same time used to fire two identical
        // notifications at once. Slot 1 owns that time; slot 2 stands down.
        // The guard lives here, not only in Settings, so equal times arriving
        // via backup restore or cloud sync are covered too.
        if (slot == 2 && r1H == r2H && r1M == r2M) {
            return false
        }

        // Round 1 Area C (delayed slot): an alarm/work delivery for
        // YESTERDAY's slot that only runs after midnight must not
        // fire as today's reminder (wrong day's count, eats today's
        // quota). With the trigger instant present, its local date
        // must be today. Legacy deliveries without it fall back to:
        // today's slot time must already have arrived (5-min early
        // tolerance for RTC wakeups) — a yesterday-evening slot
        // delivered at 00:30 fails that, a same-day late delivery
        // passes.
        if (slotOverride != null) {
            val slotHour = if (slot == 1) r1H else r2H
            val slotMinute = if (slot == 1) r1M else r2M
            val slotToday = now.withHour(slotHour.coerceIn(0, 23))
                .withMinute(slotMinute.coerceIn(0, 59)).withSecond(0).withNano(0)
            val stale = if (expectedTriggerMillis != null && expectedTriggerMillis > 0L) {
                // Round 2 Area C: same-date is not enough — a clock
                // moved back (or an hours-early delivery) fired the
                // reminder long before its slot. Require
                // now >= expected - tolerance as well.
                !isSameLocalDate(expectedTriggerMillis, now) ||
                    !isTriggerDue(now.toInstant().toEpochMilli(), expectedTriggerMillis)
            } else {
                now.isBefore(slotToday.minusMinutes(5))
            }
            if (stale) return false
        }

        val todayKey = now.toLocalDate().toString()
        val todayCount = db.dailyCountDao().getDay(uid, todayKey)?.count ?: 0L

        // Correct condition: NO reminder if today's daily target is already complete
        if (!isTargetIncomplete(todayCount, dailyTarget)) {
            // Round 32 Area A F3: an earlier slot's
            // posted item is stale the moment this
            // evaluation sees the target complete —
            // retract it instead of only standing down.
            cancelPostedReminders(appContext)
            restoreDueMarkerIfBlocked()
            return false
        }

        ensureNotificationChannel(appContext)
        if (!areNotificationsAllowed(appContext)) {
            restoreDueMarkerIfBlocked()
            return false
        }

        // Round 15 Area A P3-8: quota is CLAIMED atomically
        // immediately before notify (below), not checked
        // here and marked after. Mark-after swallowed a
        // DataStore failure, so the shown reminder never
        // spent quota and the next trigger duplicated it.
        // Claim-first with rollback on a notify failure
        // keeps the C-P3-4 property (a SecurityException
        // does not eat the reminder) without the duplicate.

        val formatter = NumberFormat.getNumberInstance(Locale.US)
        val targetStr = formatter.format(dailyTarget)
        // F4: negative / over-cap today never renders raw.
        val displayToday = boundedDisplayCount(todayCount)
        val todayStr = formatter.format(displayToday)
        val remainingStr = formatter.format(
            (dailyTarget - displayToday).coerceAtLeast(0L)
        )

        val openAppIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            appContext,
            slot,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val message = "Today's target of $targetStr is not complete yet ($todayStr / $targetStr, $remainingStr remaining)."
        val notification = buildReminderNotification(
            appContext, message, contentIntent, now
        )

        // Round 7 Area A P2: re-check immediately before
        // notifying — the entry check was before profile/day
        // reads and the reschedule, so a delete starting in
        // between still got its reminder shown (and quota
        // spent). The reschedule above already refused under
        // the guard lock; this closes the notify side.
        if (WidgetAndFloatingBridge.isDeletionInProgress(appContext, uid) ||
            WidgetAndFloatingBridge.isSignedOut(appContext) ||
            runCatching { Firebase.auth.currentUser?.uid }.getOrNull() != uid
        ) {
            return false
        }
        // Round 15 Area A P3-8: atomic claim BEFORE notify.
        // A claim failure means no notification and a
        // restored due marker, so a later trigger retries
        // instead of duplicating a shown reminder.
        val claimed = try {
            claimSlotToday(appContext, todayKey, slot)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            restoreDueMarkerIfBlocked()
            return false
        }
        if (!claimed) {
            restoreDueMarkerIfBlocked()
            return false
        }
        return try {
            NotificationManagerCompat.from(appContext).notify(
                if (slot == 1) NOTIFICATION_ID_SLOT_1
                else NOTIFICATION_ID_SLOT_2,
                notification
            )
            if (WidgetAndFloatingBridge.isDeletionInProgress(appContext, uid) ||
                WidgetAndFloatingBridge.isSignedOut(appContext) ||
                runCatching { Firebase.auth.currentUser?.uid }.getOrNull() != uid
            ) {
                runCatching {
                    NotificationManagerCompat.from(appContext).cancel(
                        if (slot == 1) NOTIFICATION_ID_SLOT_1
                        else NOTIFICATION_ID_SLOT_2
                    )
                }
                // Not delivered — give the claim back.
                try {
                    releaseSlotClaim(appContext, todayKey, slot)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Claim stands; no duplicate either way.
                }
                return false
            }
            true
        } catch (_: SecurityException) {
            // C-P3-4 preserved: nothing was shown, so the
            // claim is rolled back and the slot may retry.
            try {
                releaseSlotClaim(appContext, todayKey, slot)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Claim stands; no duplicate either way.
            }
            restoreDueMarkerIfBlocked()
            false
        }
    }

    private suspend fun findDueCatchUpSlots(
        context: Context,
        now: ZonedDateTime
    ): List<Int> {
        val prefs = context.getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
        val dataPrefs = context.reminderPrefs.data.first()
        return dueCatchUpSlots(
            due1Millis = prefs.safeGetLong(KEY_DUE_SLOT_1_MILLIS, 0L),
            due2Millis = prefs.safeGetLong(KEY_DUE_SLOT_2_MILLIS, 0L),
            now = now,
            lastSentSlot1Date = dataPrefs[KEY_LAST_SENT_SLOT_1_DATE],
            lastSentSlot2Date = dataPrefs[KEY_LAST_SENT_SLOT_2_DATE]
        )
    }

    // C-P3-3: the old markDueSlotConsumedForToday wrote now.plusDays(1) into
    // the due marker — the firing moment + 24h, NOT tomorrow's scheduled slot
    // time. A slot that fired late (catch-up at 22:30) pushed next day's
    // catch-up to 22:30, and the lateness perpetuated day after day. It is
    // deleted: scheduleReminders already runs first in every evaluate path
    // and writes tomorrow's scheduled trigger into the marker, and the
    // same-day re-fire guard is markSlotSentToday's per-slot last-sent date
    // (checked by canSendSlotToday), not the due marker.
    // C-P3-4 + Round 15 Area A P3-8: quota is claimed
    // atomically before notify (claimSlotToday) and
    // rolled back if notify fails (releaseSlotClaim) —
    // neither eaten by a SecurityException nor left
    // unmarked by a failed post-notify mark.
    // canSendSlotToday/markSlotSentToday remain as the
    // read/mark primitives tests and diagnostics use.
    suspend fun canSendSlotToday(
        context: Context,
        todayKey: String = LocalDate.now().toString(),
        slot: Int
    ): Boolean {
        if (!isValidSlot(slot)) return false
        val prefs = context.reminderPrefs.data.first()
        val slotKey = if (slot == 1) KEY_LAST_SENT_SLOT_1_DATE else KEY_LAST_SENT_SLOT_2_DATE
        if (prefs[slotKey] == todayKey) {
            return false
        }
        val storedDate = prefs[KEY_SENT_DATE] ?: ""
        val currentCount = if (storedDate == todayKey) prefs[KEY_SENT_COUNT] ?: 0 else 0
        return currentCount < MAX_NOTIFICATIONS_PER_DAY
    }

    suspend fun markSlotSentToday(
        context: Context,
        todayKey: String = LocalDate.now().toString(),
        slot: Int
    ) {
        if (!isValidSlot(slot)) return
        val slotKey = if (slot == 1) KEY_LAST_SENT_SLOT_1_DATE else KEY_LAST_SENT_SLOT_2_DATE
        // Round 7 Area A P2: read-modify-write inside the
        // DataStore edit — the old read-then-edit lost a
        // concurrent mark (quota under-counted, extra reminder).
        context.reminderPrefs.edit { mutable ->
            val storedDate = mutable[KEY_SENT_DATE] ?: ""
            val currentCount =
                if (storedDate == todayKey) mutable[KEY_SENT_COUNT] ?: 0 else 0
            mutable[KEY_SENT_DATE] = todayKey
            mutable[KEY_SENT_COUNT] = currentCount + 1
            mutable[slotKey] = todayKey
        }
    }

    /**
     * Round 15 Area A P3-8: check + spend the slot quota
     * in ONE DataStore edit, before notify. Returns
     * false when the slot/day quota is already spent.
     * Throws when the write itself fails — the caller
     * then does not notify, so a shown reminder can
     * never go unmarked and duplicate on the next
     * trigger.
     */
    internal suspend fun claimSlotToday(
        context: Context,
        todayKey: String = LocalDate.now().toString(),
        slot: Int
    ): Boolean {
        if (!isValidSlot(slot)) return false
        val slotKey = if (slot == 1) {
            KEY_LAST_SENT_SLOT_1_DATE
        } else {
            KEY_LAST_SENT_SLOT_2_DATE
        }
        var claimed = false
        context.reminderPrefs.edit { mutable ->
            val storedDate = mutable[KEY_SENT_DATE] ?: ""
            val currentCount =
                if (storedDate == todayKey) {
                    mutable[KEY_SENT_COUNT] ?: 0
                } else {
                    0
                }
            claimed = mutable[slotKey] != todayKey &&
                currentCount < MAX_NOTIFICATIONS_PER_DAY
            if (claimed) {
                mutable[KEY_SENT_DATE] = todayKey
                mutable[KEY_SENT_COUNT] = currentCount + 1
                mutable[slotKey] = todayKey
            }
        }
        return claimed
    }

    /**
     * Round 15 Area A P3-8: roll a claim back when the
     * notification was not delivered (SecurityException,
     * identity changed mid-notify). Only undoes a claim
     * still recorded for [todayKey]/[slot].
     */
    internal suspend fun releaseSlotClaim(
        context: Context,
        todayKey: String = LocalDate.now().toString(),
        slot: Int
    ) {
        if (!isValidSlot(slot)) return
        val slotKey = if (slot == 1) {
            KEY_LAST_SENT_SLOT_1_DATE
        } else {
            KEY_LAST_SENT_SLOT_2_DATE
        }
        context.reminderPrefs.edit { mutable ->
            if (mutable[slotKey] == todayKey &&
                mutable[KEY_SENT_DATE] == todayKey
            ) {
                mutable.remove(slotKey)
                mutable[KEY_SENT_COUNT] =
                    ((mutable[KEY_SENT_COUNT] ?: 0) - 1)
                        .coerceAtLeast(0)
            }
        }
    }

    suspend fun resetForTest(context: Context) {
        context.applicationContext
            .getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.applicationContext.reminderPrefs.edit { it.clear() }
    }
}

class ReminderCheckWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val slotRaw = inputData.getInt(ReminderScheduler.EXTRA_SLOT, -1)
        val slotOverride = slotRaw.takeIf { it == 1 || it == 2 }
        ReminderScheduler.evaluateAndSendReminder(
            context = applicationContext,
            slotOverride = slotOverride,
            allowCatchUp = true,
            expectedTriggerMillis = inputData
                .getLong(ReminderScheduler.EXTRA_TRIGGER_MILLIS, 0L)
                .takeIf { it > 0L }
        )
        return Result.success()
    }
}
