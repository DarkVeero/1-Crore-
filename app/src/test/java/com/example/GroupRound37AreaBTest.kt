package com.example

import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupRepository
import com.example.groups.ShareInviteOutcome
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.ui.screens.MAX_NUMERIC_INPUT_RAW_CHARS
import com.example.ui.screens.acceptCappedInput
import com.example.ui.screens.extractCopyableInviteLink
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

/**
 * Round 37 Area B regression tests.
 * F1) Non-canonical pending weekly target ("05"/"+5"/
 *     "000") looped forever, fighting another owner;
 *     history-reduce marker sibling.
 * F2) Cloud member_history parse truncated/invented
 *     corrupt day/target/stamp values; unrecoverable
 *     days erased by the push full-set write.
 * F3) Top 3 cancel of an out-of-range corrupt mapping
 *     id retracted other notifications (2001/7001).
 * F4) Future stamps unbounded: pending-op backoff and
 *     Top 3 other-pending first-seen.
 * F5) Ledger corrupt bucket shapes silently erased.
 * Plus the GroupsScreens numeric raw-paste cap
 * (Area A F2 residual) and the khas copy-link pin.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound37AreaBTest {

    private lateinit var context: Context

    private val groupPrefs: SharedPreferences
        get() = context.getSharedPreferences(
            "one_crore_groups_store_prefs", Context.MODE_PRIVATE
        )
    private val top3Prefs: SharedPreferences
        get() = context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        GroupRepository.resetForTest(context)
        top3Prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
        top3Prefs.edit().clear().commit()
    }

    // F1) Non-canonical stored target: parsed intent is
    // kept, reported missing so the caller re-marks it
    // canonical; canonical forms are not missing.
    @Test
    fun pendingWeeklyTarget_nonCanonicalReMarksCanonical() {
        assertEquals(
            5L to true,
            GroupRepository.pendingWeeklyTargetIntent("05", 9L)
        )
        assertEquals(
            5L to true,
            GroupRepository.pendingWeeklyTargetIntent("+5", 9L)
        )
        assertEquals(
            null to true,
            GroupRepository.pendingWeeklyTargetIntent("000", 9L)
        )
        assertEquals(
            5L to false,
            GroupRepository.pendingWeeklyTargetIntent("5", 9L)
        )
        assertEquals(
            null to false,
            GroupRepository.pendingWeeklyTargetIntent("0", 9L)
        )
        // Out-of-shape still reconstructs from local.
        assertEquals(
            9L to true,
            GroupRepository.pendingWeeklyTargetIntent(
                "200000000", 9L
            )
        )
        assertEquals(
            null to true,
            GroupRepository.pendingWeeklyTargetIntent(null, null)
        )
    }

    // F1) The value-checked clear compares parsed
    // values: the same intent in non-canonical form
    // clears, a different (newer) intent stays owed.
    @Test
    fun pendingWeeklyTarget_clearMatchesParsed() {
        assertTrue(
            GroupRepository.pendingWeeklyTargetClearMatches(
                "05", 5L
            )
        )
        assertTrue(
            GroupRepository.pendingWeeklyTargetClearMatches(
                "+5", 5L
            )
        )
        assertTrue(
            GroupRepository.pendingWeeklyTargetClearMatches(
                "000", null
            )
        )
        assertFalse(
            GroupRepository.pendingWeeklyTargetClearMatches(
                "6", 5L
            )
        )
        assertFalse(
            GroupRepository.pendingWeeklyTargetClearMatches(
                null, 5L
            )
        )
        assertFalse(
            GroupRepository.pendingWeeklyTargetClearMatches(
                "abc", null
            )
        )
    }

    // F1 sibling) A non-canonical history-reduce marker
    // matches the reduction that landed (parsed), so
    // the mirror clear removes it instead of
    // re-applying the reduction forever.
    @Test
    fun pendingHistoryReduce_nonCanonicalMarkerMatches() {
        assertTrue(
            GroupRepository.pendingHistoryReduceEntryMatches(
                "g1|u1|2025-01-01|05", "g1", "u1",
                "2025-01-01", 5L
            )
        )
        assertTrue(
            GroupRepository.pendingHistoryReduceEntryMatches(
                "g1|u1|2025-01-01|-5", "g1", "u1",
                "2025-01-01", 0L
            )
        )
        // Retargeted mid-push: stays owed.
        assertFalse(
            GroupRepository.pendingHistoryReduceEntryMatches(
                "g1|u1|2025-01-01|06", "g1", "u1",
                "2025-01-01", 5L
            )
        )
        assertFalse(
            GroupRepository.pendingHistoryReduceEntryMatches(
                "g1|u1|2025-01-02|05", "g1", "u1",
                "2025-01-01", 5L
            )
        )
        // The reader parses the same marker to 5.
        groupPrefs.edit().putStringSet(
            "pending_history_reduce_ids",
            setOf("g1|u1|2025-01-01|05")
        ).commit()
        assertEquals(
            mapOf("2025-01-01" to 5L),
            GroupRepository.readPendingHistoryReduceDays(
                context, "g1", "u1"
            )
        )
    }

    // F2) Integral-only parse: 1.9 / "5" never invent.
    @Test
    fun memberHistory_integralOnlyParse() {
        assertNull(GroupRepository.integralLongOrNull(1.9))
        assertNull(GroupRepository.integralLongOrNull("5"))
        assertNull(GroupRepository.integralLongOrNull(true))
        assertEquals(5L, GroupRepository.integralLongOrNull(5L))
        assertEquals(5L, GroupRepository.integralLongOrNull(5))
    }

    // F2) Unrecoverable existing days are preserved
    // verbatim into the merge write, bounded, unless a
    // computed count or an explicit reduction
    // supersedes that date.
    @Test
    fun memberHistory_corruptDaysPreservedOnPush() {
        val raw = mapOf<String, Any>(
            "2025-01-01" to 1.9,
            "2025-01-02" to "5",
            "2025-01-03" to 7L,
            "2025-01-04" to true,
            "2025-01-05" to 2.5,
            "bad-date" to "9"
        )
        val preserved =
            GroupRepository.preservedCorruptHistoryDays(
                existingRawDays = raw,
                computedDateKeys = setOf("2025-01-05"),
                excludedDateKeys = setOf("2025-01-04"),
                maxPreserved = 10
            )
        assertEquals(
            mapOf<String, Any>(
                "2025-01-02" to "5",
                "2025-01-01" to 1.9
            ),
            preserved
        )
        // Cap keeps the newest corrupt day, never over the
        // bound (nothing computed here, so 2025-01-05 is the
        // newest corrupt entry).
        assertEquals(
            mapOf<String, Any>("2025-01-05" to 2.5),
            GroupRepository.preservedCorruptHistoryDays(
                existingRawDays = raw,
                computedDateKeys = emptySet(),
                excludedDateKeys = setOf("2025-01-04"),
                maxPreserved = 1
            )
        )
        assertTrue(
            GroupRepository.preservedCorruptHistoryDays(
                existingRawDays = null,
                computedDateKeys = emptySet(),
                excludedDateKeys = emptySet(),
                maxPreserved = 10
            ).isEmpty()
        )
        assertTrue(
            GroupRepository.preservedCorruptHistoryDays(
                existingRawDays = raw,
                computedDateKeys = emptySet(),
                excludedDateKeys = emptySet(),
                maxPreserved = 0
            ).isEmpty()
        )
    }

    private fun notificationManager(): NotificationManager =
        context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager

    private fun post(id: Int, text: String) {
        notificationManager().notify(
            id,
            NotificationCompat.Builder(context, "test")
                .setContentTitle("1 Crore")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build()
        )
    }

    private fun remainingTexts(): List<String> =
        Shadows.shadowOf(notificationManager())
            .allNotifications.mapNotNull {
                it.extras
                    ?.getCharSequence(
                        android.app.Notification.EXTRA_TEXT
                    )?.toString()
            }

    // F3) Only allocated-range mapping ids may cancel.
    @Test
    fun top3Cancel_outOfRangeMappingNeverCancels() {
        val base = GroupWeeklyTop3Worker.TOP3_ID_BASE
        assertFalse(
            GroupWeeklyTop3Worker
                .isCancellableTop3MappingId(2001)
        )
        assertFalse(
            GroupWeeklyTop3Worker
                .isCancellableTop3MappingId(7001)
        )
        assertFalse(
            GroupWeeklyTop3Worker
                .isCancellableTop3MappingId(base)
        )
        assertFalse(
            GroupWeeklyTop3Worker
                .isCancellableTop3MappingId(0)
        )
        assertFalse(
            GroupWeeklyTop3Worker
                .isCancellableTop3MappingId(null)
        )
        assertTrue(
            GroupWeeklyTop3Worker
                .isCancellableTop3MappingId(base + 1)
        )

        top3Prefs.edit()
            .putInt(
                "group_top3_notification_id_u1_g1_2026-W50",
                2001
            )
            .putInt(
                "group_top3_notification_id_u1_g1_2026-W49",
                base + 7
            )
            .putInt(
                "group_top3_notification_id_u1_g2_2026-W50",
                7001
            )
            .commit()
        post(2001, "reminder")
        post(7001, "update")
        post(base + 7, "top3")

        // Per-group cancel: the corrupt 2001 mapping
        // retracts nothing; the allocated id retracts.
        GroupWeeklyTop3Worker.cancelTrayNotificationsForGroup(
            context, "g1", "u1"
        )
        assertEquals(
            setOf("reminder", "update"),
            remainingTexts().toSet()
        )

        // Sign-out sweep: the corrupt 7001 mapping
        // retracts nothing either.
        GroupWeeklyTop3Worker.cancelAllTrayNotifications(context)
        assertEquals(
            setOf("reminder", "update"),
            remainingTexts().toSet()
        )
    }

    // F4) A next-attempt stamp beyond one backoff
    // window is due now; inside the window it backs
    // off exactly as before.
    @Test
    fun pendingOpDue_futureStampBounded() {
        val now = 1_700_000_000_000L
        val hour = 60L * 60L * 1000L
        assertTrue(GroupRepository.pendingOpDueAt(now - 1, now))
        assertTrue(GroupRepository.pendingOpDueAt(now, now))
        assertFalse(
            GroupRepository.pendingOpDueAt(now + hour / 2, now)
        )
        assertFalse(
            GroupRepository.pendingOpDueAt(now + hour, now)
        )
        assertTrue(
            GroupRepository.pendingOpDueAt(now + hour + 1, now)
        )
        assertTrue(
            GroupRepository.pendingOpDueAt(Long.MAX_VALUE, now)
        )
        // Wired: a years-future stamp no longer parks
        // the retry; a sane backoff still does.
        groupPrefs.edit()
            .putLong(
                "pending_op_next_attempt_rename|g1|u1",
                System.currentTimeMillis() +
                    365L * 24L * hour
            )
            .putLong(
                "pending_op_next_attempt_target|g1|u1",
                System.currentTimeMillis() + hour / 2
            )
            .commit()
        assertTrue(
            GroupRepository.isPendingOpDue(
                context, "rename|g1|u1"
            )
        )
        assertFalse(
            GroupRepository.isPendingOpDue(
                context, "target|g1|u1"
            )
        )
    }

    // F4) A future Top 3 first-seen stamp expires /
    // re-stamps to now instead of excluding forever.
    @Test
    fun top3OtherPending_futureFirstSeenReStamps() {
        val now = 1_700_000_000_000L
        val day = 24L * 60L * 60L * 1000L
        assertTrue(
            GroupRepository.top3OtherPendingExpired(
                now + 365L * day, now
            )
        )
        assertTrue(
            GroupRepository.top3OtherPendingExpired(
                now - 8L * day, now
            )
        )
        assertFalse(
            GroupRepository.top3OtherPendingExpired(
                now - day, now
            )
        )
        assertFalse(
            GroupRepository.top3OtherPendingExpired(0L, now)
        )

        // Wired: another account's pending create with a
        // future first-seen stamp excludes this run, the
        // stamp re-writes to now, and 8 days later the
        // exclusion has expired.
        val stampKey = "top3_other_pending_seen_" +
            "pending_create_sync_ids|grp1|other"
        groupPrefs.edit()
            .putStringSet(
                "pending_create_sync_ids",
                setOf("grp1|other")
            )
            .putLong(stampKey, now + 365L * day)
            .commit()
        assertEquals(
            setOf("grp1"),
            GroupRepository.top3ExcludedPendingGroupIds(
                context, "u1", now
            )
        )
        assertEquals(now, groupPrefs.getLong(stampKey, 0L))
        assertTrue(
            GroupRepository.top3ExcludedPendingGroupIds(
                context, "u1", now + 8L * day
            ).isEmpty()
        )
    }

    // F5) Non-object user/group buckets are preserved
    // aside; the legacy numeric-day child stays dropped.
    @Test
    fun ledgerBuckets_corruptShapesPreserved() {
        assertTrue(
            GroupRepository.isLegacyLedgerNumericDayChild(
                "2025-01-02", 7
            )
        )
        assertFalse(
            GroupRepository.isLegacyLedgerNumericDayChild(
                "gid", 7
            )
        )
        assertFalse(
            GroupRepository.isLegacyLedgerNumericDayChild(
                "2025-01-02", "7"
            )
        )

        groupPrefs.edit().putString(
            "group_daily_ledger_json",
            """{"uid":5,""" +
                """"x":{"gid":"corrupt",""" +
                """"grp1":{"2025-01-01":5},""" +
                """"2025-01-02":7},""" +
                """"legacyGrp":{"2025-01-03":9}}"""
        ).commit()
        assertEquals(
            mapOf("2025-01-01" to 5L),
            GroupRepository.readGroupDailyLedgerForGroup(
                context, "grp1", "x"
            )
        )
        val preserved = groupPrefs.getString(
            "group_daily_ledger_json#corrupt_raw", null
        ).orEmpty()
        assertTrue(preserved.contains("uid=5"))
        assertTrue(preserved.contains("x|gid=corrupt"))
        // Legacy numeric-day children: unattributable,
        // intentionally dropped, never preserved.
        assertFalse(preserved.contains("2025-01-02"))
        assertFalse(preserved.contains("legacyGrp"))
        // Repeat read does not grow the preserved copy.
        GroupRepository.readGroupDailyLedgerForGroup(
            context, "grp1", "x"
        )
        assertEquals(
            preserved,
            groupPrefs.getString(
                "group_daily_ledger_json#corrupt_raw", null
            )
        )
    }

    // GroupsScreens numeric fields: the raw paste is
    // judged against the growth cap before normalize.
    @Test
    fun groupsNumericFields_rawPasteCappedBeforeNormalize() {
        assertFalse(
            acceptCappedInput(
                "9".repeat(100_000), "",
                MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
        assertTrue(
            acceptCappedInput(
                "123456789", "",
                MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
        // Shortening is always allowed.
        assertTrue(
            acceptCappedInput(
                "9".repeat(40), "9".repeat(41),
                MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
    }

    // Khas owner rule pin: copy tap copies the FULL
    // invite link, proven-published only, exact code
    // only; nothing copies otherwise.
    @Test
    fun copyInviteLink_fullLinkProvenPublishedExactOnly() {
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            extractCopyableInviteLink("ABC234")
        )
        assertNull(extractCopyableInviteLink("abc234"))
        assertNull(extractCopyableInviteLink(" ABC234"))
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = false,
                publishOutcome = ShareInviteOutcome.Published
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome = ShareInviteOutcome.Unpublished
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "XYZ789",
                preparedCode = "ABC234"
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedNotMember,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = false,
                currentCode = "ABC234",
                preparedCode = "ABC234"
            )
        )
    }
}
