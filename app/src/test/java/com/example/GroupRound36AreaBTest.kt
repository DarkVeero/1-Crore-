package com.example

import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.groups.ShareInviteOutcome
import com.example.notifications.GroupWeeklyTop3Worker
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
 * Round 36 Area B regression tests.
 * F1) Rename reconstruct loop never cleared (61..80
 *     char / ISO-control local name re-marked verbatim,
 *     cloud written every refresh, clear never fired).
 * F2) Corrupt pending target/period replayed as intent
 *     / rules-denied forever instead of reconstructing.
 * F3) PendingInviteStore.clear treated a corrupt
 *     binding as unbound (another account's manual join
 *     cleared account A's slot).
 * F4) Top 3 corrupt-typed mapping missed by cancel
 *     paths + collision scan (Float/Double).
 * F5) Ledger day values truncated-invented (Float 1.9)
 *     or dropped-then-erased (String count).
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound36AreaBTest {

    private lateinit var context: Context

    private val groupPrefs: SharedPreferences
        get() = context.getSharedPreferences(
            "one_crore_groups_store_prefs", Context.MODE_PRIVATE
        )
    private val invitePrefs: SharedPreferences
        get() = context.getSharedPreferences(
            "pending_invite", Context.MODE_PRIVATE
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
        invitePrefs.edit().clear().commit()
        top3Prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
        invitePrefs.edit().clear().commit()
        top3Prefs.edit().clear().commit()
    }

    // F1) Replay cap aligned to canonical/rules (80);
    // reconstruction sanitizes into replay shape.
    @Test
    fun pendingRename_replayCap80_reconstructSanitizes() {
        assertEquals(
            "x".repeat(80),
            GroupRepository.pendingRenameReplayName(
                "x".repeat(80)
            )
        )
        assertNull(
            GroupRepository.pendingRenameReplayName(
                "x".repeat(81)
            )
        )
        assertNull(
            GroupRepository.pendingRenameReplayName("a\u0001b")
        )
        // A valid 70-char local name reconstructs
        // unmangled (the old loop re-marked it under a
        // 60 cap and never cleared).
        val seventy = "Halqa ".repeat(10) + "1234567890"
        assertEquals(70, seventy.length)
        assertEquals(
            seventy,
            GroupRepository
                .reconstructedPendingRenameName(seventy)
        )
        // ISO controls strip instead of looping.
        assertEquals(
            "Halqa",
            GroupRepository
                .reconstructedPendingRenameName("Ha\u0001lqa\u0002")
        )
        // Nothing sane remains: null, the retry clears
        // the owed flag instead of re-marking.
        assertNull(
            GroupRepository
                .reconstructedPendingRenameName("\u0001\u0002")
        )
        assertNull(
            GroupRepository
                .reconstructedPendingRenameName("   ")
        )
        // Over-long local truncates to the canonical
        // shape, which replay accepts (clear can fire).
        val truncated = GroupRepository
            .reconstructedPendingRenameName("y".repeat(120))
        assertEquals(80, truncated?.length)
        assertEquals(
            truncated,
            GroupRepository.pendingRenameReplayName(truncated)
        )
    }

    // F2) Stored target shape-validated; corrupt
    // reconstructs from the optimistic local target.
    @Test
    fun pendingTarget_corruptShapeReconstructs() {
        // Rules-denying corrupt value no longer replays.
        assertEquals(
            500L to true,
            GroupRepository.pendingWeeklyTargetIntent(
                "200000000", 500L
            )
        )
        assertEquals(
            500L to true,
            GroupRepository.pendingWeeklyTargetIntent(
                "-5", 500L
            )
        )
        assertEquals(
            500L to true,
            GroupRepository.pendingWeeklyTargetIntent(
                "garbage", 500L
            )
        )
        assertEquals(
            null to true,
            GroupRepository.pendingWeeklyTargetIntent(
                null, null
            )
        )
        // Valid shapes replay as stored, removal incl.
        assertEquals(
            100_000_000L to false,
            GroupRepository.pendingWeeklyTargetIntent(
                "100000000", 500L
            )
        )
        assertEquals(
            null to false,
            GroupRepository.pendingWeeklyTargetIntent(
                "0", 500L
            )
        )
        assertEquals(
            42L to false,
            GroupRepository.pendingWeeklyTargetIntent(
                "42", 500L
            )
        )
        // A corrupt local target clamps the way decode
        // clamps it, never replays out of shape.
        assertEquals(
            100_000_000L to true,
            GroupRepository.pendingWeeklyTargetIntent(
                "garbage", 200_000_000L
            )
        )
    }

    // F2) Stored period shape-validated; corrupt
    // reconstructs sanitized from the local period.
    @Test
    fun pendingPeriod_corruptShapeReconstructs() {
        assertEquals(
            Triple(GroupPeriodKind.WEEK, "", ""),
            GroupRepository.pendingTargetPeriodIntent(
                "weekly||"
            )
        )
        assertEquals(
            Triple(
                GroupPeriodKind.CUSTOM,
                "2026-01-01", "2026-01-31"
            ),
            GroupRepository.pendingTargetPeriodIntent(
                "custom|2026-01-01|2026-01-31"
            )
        )
        // Garbage kind no longer defaults to WEEK with
        // stale dates riding along.
        assertNull(
            GroupRepository.pendingTargetPeriodIntent(
                "garbage|2026-01-01|2026-01-31"
            )
        )
        assertNull(
            GroupRepository.pendingTargetPeriodIntent(
                "Weekly||"
            )
        )
        // Non-CUSTOM with stale keys is corrupt.
        assertNull(
            GroupRepository.pendingTargetPeriodIntent(
                "weekly|2026-01-01|2026-01-31"
            )
        )
        // CUSTOM reversed / invalid / blank range.
        assertNull(
            GroupRepository.pendingTargetPeriodIntent(
                "custom|2026-01-31|2026-01-01"
            )
        )
        assertNull(
            GroupRepository.pendingTargetPeriodIntent(
                "custom|2026-13-01|2026-13-31"
            )
        )
        assertNull(
            GroupRepository.pendingTargetPeriodIntent(
                "custom||"
            )
        )
        assertNull(
            GroupRepository.pendingTargetPeriodIntent(null)
        )
        // Reconstruction sanitizes the local triple:
        // stale non-CUSTOM keys drop, a valid CUSTOM
        // range survives, an invalid CUSTOM range has
        // no sane reconstruction (never invent WEEK).
        assertEquals(
            Triple(GroupPeriodKind.WEEK, "", ""),
            GroupRepository.reconstructedPendingTargetPeriod(
                GroupPeriodKind.WEEK,
                "2026-01-01", "2026-01-31"
            )
        )
        assertEquals(
            Triple(GroupPeriodKind.MONTH, "", ""),
            GroupRepository.reconstructedPendingTargetPeriod(
                GroupPeriodKind.MONTH, "junk", "junk"
            )
        )
        assertEquals(
            Triple(
                GroupPeriodKind.CUSTOM,
                "2026-01-01", "2026-01-31"
            ),
            GroupRepository.reconstructedPendingTargetPeriod(
                GroupPeriodKind.CUSTOM,
                "2026-01-01", "2026-01-31"
            )
        )
        assertNull(
            GroupRepository.reconstructedPendingTargetPeriod(
                GroupPeriodKind.CUSTOM,
                "2026-01-31", "2026-01-01"
            )
        )
    }

    // F3) A corrupt binding is not unbound for clear.
    @Test
    fun pendingInviteClear_corruptBindingProtected() {
        val now = 1_700_000_000_000L
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "ABC234", "userA", now
            )
        )
        // Binding corrupts to a Boolean.
        invitePrefs.edit()
            .putBoolean("pending_bound_user_id", true)
            .commit()
        // Another account's manual join of the same
        // code must not clear account A's slot.
        PendingInviteStore.clear(context, "ABC234", "userB")
        assertEquals(
            "ABC234",
            invitePrefs.getString("pending_code", null)
        )
        // Even the owner cannot clear on a guess while
        // the binding is unreadable (peek/save treat
        // it the same way); it survives to expiry/reap.
        PendingInviteStore.clear(context, "ABC234", "userA")
        assertEquals(
            "ABC234",
            invitePrefs.getString("pending_code", null)
        )
        // Binding readable again: only its account
        // clears.
        invitePrefs.edit()
            .putString("pending_bound_user_id", "userA")
            .commit()
        PendingInviteStore.clear(context, "ABC234", "userB")
        assertEquals(
            "ABC234",
            invitePrefs.getString("pending_code", null)
        )
        PendingInviteStore.clear(context, "ABC234", "userA")
        assertNull(invitePrefs.getString("pending_code", null))
        // A genuinely unbound code still clears for
        // whoever joined.
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "XYZ789", "", now
            )
        )
        PendingInviteStore.clear(context, "XYZ789", "userB")
        assertNull(invitePrefs.getString("pending_code", null))
    }

    // F4) Mapping recovery is the lossless path,
    // integral Float/Double included.
    @Test
    fun top3MappingId_losslessRecovery() {
        val base = GroupWeeklyTop3Worker.TOP3_ID_BASE
        assertEquals(
            base + 128,
            GroupWeeklyTop3Worker.recoveredTop3MappingId(
                (base + 128).toFloat()
            )
        )
        assertEquals(
            base + 7,
            GroupWeeklyTop3Worker.recoveredTop3MappingId(
                (base + 7).toDouble()
            )
        )
        assertEquals(
            base + 7,
            GroupWeeklyTop3Worker.recoveredTop3MappingId(
                (base + 7).toLong()
            )
        )
        assertEquals(
            base + 7,
            GroupWeeklyTop3Worker.recoveredTop3MappingId(
                " ${base + 7} "
            )
        )
        // Non-integral never truncates into an id.
        assertNull(
            GroupWeeklyTop3Worker.recoveredTop3MappingId(1.9f)
        )
        assertNull(
            GroupWeeklyTop3Worker.recoveredTop3MappingId(1.9)
        )
        assertNull(
            GroupWeeklyTop3Worker.recoveredTop3MappingId(true)
        )
        assertNull(
            GroupWeeklyTop3Worker.recoveredTop3MappingId(null)
        )
    }

    // F4) A Float-mapped live id is seen by the
    // collision scan and never re-allocated.
    @Test
    fun top3Allocation_floatMappingNotReallocated() {
        val base = GroupWeeklyTop3Worker.TOP3_ID_BASE
        top3Prefs.edit()
            .putFloat(
                "group_top3_notification_id_a_grpOld_2026-W49",
                (base + 128).toFloat()
            )
            .putInt("group_top3_notification_counter", 127)
            .commit()
        val allocated = GroupWeeklyTop3Worker
            .top3NotificationIdFor(
                context, "grp1", "2026-W50", "a"
            )
        assertTrue(allocated > base)
        assertFalse(allocated == base + 128)
    }

    private fun notificationManager(): NotificationManager =
        context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager

    private fun post(id: Int, text: String) {
        // Foreign channel: only the persisted mapping
        // identity can retract these, never the channel
        // sweep.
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

    // F4) Cancel paths retract corrupt-typed mappings;
    // preserved corrupt copies never cancel (their id
    // may have been reallocated).
    @Test
    fun top3Cancel_corruptTypedMappingsRetracted() {
        val base = GroupWeeklyTop3Worker.TOP3_ID_BASE
        top3Prefs.edit()
            .putString(
                "group_top3_notification_id_u1_g1_2026-W50",
                (base + 7).toString()
            )
            .putLong(
                "group_top3_notification_id_u1_g1_2026-W49",
                (base + 8).toLong()
            )
            .putFloat(
                "group_top3_notification_id_u1_g2_2026-W50",
                (base + 128).toFloat()
            )
            .putString(
                "group_top3_notification_id_u1_g3_2026-W50" +
                    "#corrupt_raw",
                (base + 9).toString()
            )
            .commit()
        post(base + 7, "string mapping")
        post(base + 8, "long mapping")
        post(base + 128, "float mapping")
        post(base + 9, "preserved copy id")

        // Per-group cancel retracts g1's String + Long
        // mappings only.
        GroupWeeklyTop3Worker.cancelTrayNotificationsForGroup(
            context, "g1", "u1"
        )
        assertEquals(
            setOf("float mapping", "preserved copy id"),
            remainingTexts().toSet()
        )

        // Sign-out sweep retracts the Float mapping;
        // the preserved-copy id stays.
        GroupWeeklyTop3Worker.cancelAllTrayNotifications(context)
        assertEquals(
            listOf("preserved copy id"),
            remainingTexts()
        )
    }

    // F5) Ledger days: integral only, unrecoverable
    // preserved aside, never invented or erased.
    @Test
    fun ledgerDays_corruptValuesPreservedNotInvented() {
        groupPrefs.edit().putString(
            "group_daily_ledger_json",
            """{"x":{"grp1":{""" +
                """"2025-01-01":5,""" +
                """"2025-01-02":1.9,""" +
                """"2025-01-03":"123",""" +
                """"2025-01-04":0,""" +
                """"2025-01-05":-3,""" +
                """"2025-01-06":200000000,""" +
                """"bad-date":7}}}"""
        ).commit()
        val days = GroupRepository
            .readGroupDailyLedgerForGroup(context, "grp1", "x")
        // 1.9 is NOT truncated to an invented 1; the
        // String day is not counted either.
        assertEquals(mapOf("2025-01-01" to 5L), days)
        val preserved = groupPrefs.getString(
            "group_daily_ledger_json#corrupt_raw", null
        ).orEmpty()
        assertTrue(preserved.contains("x|grp1|2025-01-02=1.9"))
        assertTrue(preserved.contains("x|grp1|2025-01-03=123"))
        assertTrue(preserved.contains("x|grp1|2025-01-05=-3"))
        assertTrue(
            preserved.contains("x|grp1|2025-01-06=200000000")
        )
        assertTrue(preserved.contains("x|grp1|bad-date=7"))
        // A stored 0 is legitimate absence, not
        // preserved as corruption.
        assertFalse(preserved.contains("2025-01-04"))
        // Repeat read does not grow the preserved copy.
        GroupRepository
            .readGroupDailyLedgerForGroup(context, "grp1", "x")
        assertEquals(
            preserved,
            groupPrefs.getString(
                "group_daily_ledger_json#corrupt_raw", null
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
        assertNull(extractCopyableInviteLink("ABC234 "))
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
            CopyInviteLinkOutcome.BlockedInvalidCode,
            GroupRepository.copyInviteLinkDecision(
                exactCode = false,
                publishOwed = false,
                publishOutcome = null
            )
        )
        // Clipboard-moment recheck: rotation/removal
        // since prepare copies nothing.
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "ABC234",
                preparedCode = "ABC234"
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
