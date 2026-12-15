package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.noPeriodTargetLabel
import com.example.groups.periodTargetFailureMessage
import com.example.groups.periodTargetKindLabel
import com.example.groups.periodTargetStatusMessage
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 32 Area B regression tests.
 * F1) Future-clock stamps beyond the create path:
 *     a join preserving a future joinedAt (and the
 *     pending-join retry handing the local row to
 *     the transaction verbatim) denied PERMANENTLY
 *     ("invite code cannot be used", pending intent
 *     cleared); tap resolvedNow = group stamp + 1
 *     perpetuated a future stamp after correction;
 *     the stats transaction max+1 did the same.
 *     Beyond-window stamps now re-stamp to the
 *     retry/tap/push now (rules judge stamps only
 *     against server time + 600s, never against the
 *     stored stamp — verified in firestore.rules
 *     isValidGroup / isValidMemberRow /
 *     groupMemberRowsGuard), and a future-stamp join
 *     denial classifies transient, never permanent.
 * F2) Pending-leave "gid|" / "gid| " never resolved
 *     (leave arm split saw a blank uid matching no
 *     account) and its owner-null Top 3 exclusion
 *     had no expiry — ranking blocked forever. It
 *     is malformed for the leave set (prune + wake
 *     gate), the leave arm reads parsePendingEntry
 *     (blank uid = legacy bare drop), and Top 3
 *     resolves it instead of excluding.
 * F3) No-target / status labels always said
 *     "weekly" for Monthly/Custom groups. One
 *     period-kind label source now feeds the
 *     detail line, the VM status/failure messages
 *     and the repository target messages.
 * F4) Backoff-before-fetch twins: demoted-owner
 *     rename / weekly-target / period fetches and
 *     the legacy owner-remove cloud-ownership fetch
 *     ran before isPendingOpDue, so a backed-off op
 *     cost a cloud read every refresh. The due
 *     check now runs first in all four arms (arm
 *     wiring trace-reviewed — the fetches need a
 *     signed-in Firestore session the harness
 *     cannot seed; the due gate itself is pinned
 *     below). Demoted classification semantics are
 *     unchanged when due.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound32AreaBTest {

    private lateinit var context: Context
    private val todayKey: String = LocalDate.now().toString()
    private val weekKey: String =
        GroupLogic.currentIsoWeekKey(LocalDate.now())

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        GroupRepository.resetForTest(context)
        context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
    }

    private fun member(
        userId: String,
        updatedAtMillis: Long = 100L,
        joinedAtMillis: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = 0L,
        todayDateKey = todayKey,
        lifetimeTotalCount = 0L,
        weeklyCount = 0L,
        weeklyDateKey = weekKey,
        updatedAtMillis = updatedAtMillis,
        joinedAtMillis = joinedAtMillis
    )

    private fun group(
        id: String = "grp_r32b",
        type: GroupType = GroupType.MAIN_DUROOD,
        members: List<GroupMemberProgress> =
            listOf(member("x"), member("y")),
        updatedAtMillis: Long = 1_700_000_100_000L
    ) = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = "ABC234",
        type = type,
        creatorUserId = "x",
        ownerUserIds = listOf("x"),
        members = members,
        serverTotalCount = 0L,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis,
        weeklyTargetCount = 115_000L
    )

    // F1) A future joinedAt preserved by the join
    // payload re-stamps to now; inside the rules
    // window it stands; a fresh member joins at now.
    @Test
    fun futureJoin_restampsJoinedAt() {
        val now = 1_700_000_000_000L
        val future = now + 86_400_000L // clock a day ahead
        val payload = GroupRepository.joinMemberPayload(
            existingMember = member(
                "x",
                updatedAtMillis = future,
                joinedAtMillis = future
            ),
            userId = "x",
            displayName = "x",
            todayDateKey = todayKey,
            currentWeekKey = weekKey,
            nowMillis = now
        )
        assertEquals(now, payload.updatedAtMillis)
        assertEquals(now, payload.joinedAtMillis)

        // Inside the 10-minute window: preserved.
        val nearFuture = now + 300_000L
        val nearPayload = GroupRepository.joinMemberPayload(
            existingMember = member(
                "x", joinedAtMillis = nearFuture
            ),
            userId = "x",
            displayName = "x",
            todayDateKey = todayKey,
            currentWeekKey = weekKey,
            nowMillis = now
        )
        assertEquals(nearFuture, nearPayload.joinedAtMillis)

        val fresh = GroupRepository.joinMemberPayload(
            existingMember = null,
            userId = "x",
            displayName = "x",
            todayDateKey = todayKey,
            currentWeekKey = weekKey,
            nowMillis = now
        )
        assertEquals(now, fresh.joinedAtMillis)
    }

    // F1) The pending-join retry row re-stamps both
    // stamps; a normal row is untouched.
    @Test
    fun futureMemberRow_restampsOnRetry() {
        val now = 1_700_000_000_000L
        val future = now + 86_400_000L
        val restamped = GroupRepository.restampedFutureMember(
            member(
                "x",
                updatedAtMillis = future,
                joinedAtMillis = future
            ),
            now
        )
        assertEquals(now, restamped.updatedAtMillis)
        assertEquals(now, restamped.joinedAtMillis)

        val normal = member(
            "x",
            updatedAtMillis = now - 1_000L,
            joinedAtMillis = now - 2_000L
        )
        assertEquals(
            normal,
            GroupRepository.restampedFutureMember(normal, now)
        )
        assertTrue(
            GroupRepository.memberHasFutureStamp(
                member("x", joinedAtMillis = future), now
            )
        )
        assertFalse(
            GroupRepository.memberHasFutureStamp(normal, now)
        )
    }

    // F1) A future-stamp join denial is transient
    // (re-stampable), never permanent; a genuine
    // denial of a normal row stays permanent.
    @Test
    fun futureJoinDenial_classifiesTransient() {
        val now = 1_700_000_000_000L
        val future = now + 86_400_000L
        assertFalse(
            GroupRepository.joinDenialIsPermanent(
                member = member(
                    "x",
                    updatedAtMillis = future,
                    joinedAtMillis = future
                ),
                nowMillis = now,
                permissionDenied = true,
                stillSignedIn = true
            )
        )
        assertTrue(
            GroupRepository.joinDenialIsPermanent(
                member = member("x", updatedAtMillis = now),
                nowMillis = now,
                permissionDenied = true,
                stillSignedIn = true
            )
        )
        // Not a denial / signed out: never permanent.
        assertFalse(
            GroupRepository.joinDenialIsPermanent(
                member = member("x", updatedAtMillis = now),
                nowMillis = now,
                permissionDenied = false,
                stillSignedIn = true
            )
        )
        assertFalse(
            GroupRepository.joinDenialIsPermanent(
                member = member("x", updatedAtMillis = now),
                nowMillis = now,
                permissionDenied = true,
                stillSignedIn = false
            )
        )
    }

    // F1) Tap stamp resolution: beyond-window future
    // stamps now; the monotonic +1 survives inside
    // the window and never exceeds now + window.
    @Test
    fun tapResolvedNow_clampsFutureStamp() {
        val now = 1_700_000_000_000L
        val window =
            GroupRepository.GROUP_STAMP_FUTURE_WINDOW_MILLIS
        assertEquals(
            now,
            GroupRepository.tapResolvedNowMillis(
                now + 86_400_000L, now
            )
        )
        // At the window edge: capped, never +1 past it.
        assertEquals(
            now + window,
            GroupRepository.tapResolvedNowMillis(
                now + window, now
            )
        )
        // Small skew inside the window: monotonic +1.
        assertEquals(
            now + 300_001L,
            GroupRepository.tapResolvedNowMillis(
                now + 300_000L, now
            )
        )
        // Normal past / current stamps.
        assertEquals(
            now,
            GroupRepository.tapResolvedNowMillis(
                now - 60_000L, now
            )
        )
        assertEquals(
            now + 1L,
            GroupRepository.tapResolvedNowMillis(now, now)
        )
    }

    // F1) A tap after clock correction stamps the
    // member and group at now (<= now + window),
    // main and custom-zikr twins alike.
    @Test
    fun tapAfterCorrection_stampsWithinWindow() = runBlocking {
        val now = 1_700_000_000_000L
        val future = now + 86_400_000L
        val window =
            GroupRepository.GROUP_STAMP_FUTURE_WINDOW_MILLIS
        GroupRepository.upsertGroupLocally(
            context,
            group(
                members = listOf(
                    member(
                        "x",
                        updatedAtMillis = future,
                        joinedAtMillis = future
                    ),
                    member("y")
                ),
                updatedAtMillis = future
            )
        )
        val adjusted = GroupRepository.adjustMainGroupCount(
            context, "x", "x", "grp_r32b", 1L,
            todayDateKey = todayKey, nowMillis = now
        ).getOrThrow()
        assertEquals(now, adjusted.updatedAtMillis)
        assertTrue(adjusted.updatedAtMillis <= now + window)
        assertEquals(
            now,
            adjusted.members.first { it.userId == "x" }
                .updatedAtMillis
        )
        // The future joinedAt heals on the local row.
        assertEquals(
            now,
            adjusted.members.first { it.userId == "x" }
                .joinedAtMillis
        )

        GroupRepository.upsertGroupLocally(
            context,
            group(
                id = "grp_r32b_zikr",
                type = GroupType.CUSTOM_ZIKR,
                members = listOf(
                    member("x", updatedAtMillis = future),
                    member("y")
                ),
                updatedAtMillis = future
            )
        )
        val custom = GroupRepository.incrementCustomZikrGroup(
            context, "x", "x", "grp_r32b_zikr", 1L,
            todayDateKey = todayKey, nowMillis = now
        ).getOrThrow()
        assertEquals(now, custom.updatedAtMillis)
        assertTrue(custom.updatedAtMillis <= now + window)
        assertEquals(
            now,
            custom.members.first { it.userId == "x" }
                .updatedAtMillis
        )
    }

    // F2) "gid|" / "gid| " pending leaves resolve:
    // malformed for the leave set, pruned by the
    // refresh prune, no SyncWorker wake, and Top 3
    // unblocked (entry dropped, not excluded).
    // Pure bare and keyed leaves keep their meaning.
    @Test
    fun blankOwnerPendingLeave_resolves() {
        val leave = "pending_leave_sync_ids"
        assertTrue(
            GroupRepository.isMalformedPendingEntry(
                leave, "grp_r32b|"
            )
        )
        assertTrue(
            GroupRepository.isMalformedPendingEntry(
                leave, "grp_r32b| "
            )
        )
        assertFalse(
            GroupRepository.isMalformedPendingEntry(
                leave, "grp_r32b"
            )
        )
        assertFalse(
            GroupRepository.isMalformedPendingEntry(
                leave, "grp_r32b|x"
            )
        )
        // Other sets keep "groupId|" as legacy bare.
        assertFalse(
            GroupRepository.isMalformedPendingEntry(
                "pending_join_sync_ids", "grp_r32b|"
            )
        )

        GroupRepository.upsertGroupLocally(context, group())
        GroupRepository.restoreGroupStoreSnapshot(
            context,
            GroupRepository.snapshotGroupStore(context) + mapOf(
                leave to setOf("grp_r32b|", "grp_r32b| ")
            )
        )
        // Neither wake gate counts them.
        assertFalse(
            GroupRepository.hasPendingGroupOps(context, "x")
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context))

        // Top 3: resolved and unblocked, entries gone.
        val excluded =
            GroupRepository.top3ExcludedPendingGroupIds(
                context, "x", System.currentTimeMillis()
            )
        assertFalse("grp_r32b" in excluded)
        @Suppress("UNCHECKED_CAST")
        val remaining = GroupRepository
            .snapshotGroupStore(context)[leave] as Set<String>
        assertTrue(remaining.isEmpty())

        // The refresh prune drops them too.
        GroupRepository.restoreGroupStoreSnapshot(
            context,
            GroupRepository.snapshotGroupStore(context) + mapOf(
                leave to setOf("grp_r32b|", "grp_r32b|x")
            )
        )
        GroupRepository.pruneMalformedPendingEntries(context)
        @Suppress("UNCHECKED_CAST")
        val afterPrune = GroupRepository
            .snapshotGroupStore(context)[leave] as Set<String>
        assertEquals(setOf("grp_r32b|x"), afterPrune)

        // A keyed leave still excludes Top 3; a pure
        // bare leave keeps its legacy exclusion.
        assertTrue(
            "grp_r32b" in
                GroupRepository.top3ExcludedPendingGroupIds(
                    context, "x", System.currentTimeMillis()
                )
        )
        GroupRepository.restoreGroupStoreSnapshot(
            context,
            GroupRepository.snapshotGroupStore(context) + mapOf(
                leave to setOf("grp_r32b")
            )
        )
        assertTrue(
            "grp_r32b" in
                GroupRepository.top3ExcludedPendingGroupIds(
                    context, "x", System.currentTimeMillis()
                )
        )
    }

    // F3) Period-kind labels everywhere: detail
    // no-target line, status and failure messages.
    @Test
    fun periodTargetLabels_followKind() {
        assertEquals(
            "Weekly",
            periodTargetKindLabel(GroupPeriodKind.WEEK)
        )
        assertEquals(
            "Monthly",
            periodTargetKindLabel(GroupPeriodKind.MONTH)
        )
        assertEquals(
            "Custom",
            periodTargetKindLabel(GroupPeriodKind.CUSTOM)
        )
        assertEquals(
            "Set weekly target",
            noPeriodTargetLabel(GroupPeriodKind.WEEK, true)
        )
        assertEquals(
            "Set monthly target",
            noPeriodTargetLabel(GroupPeriodKind.MONTH, true)
        )
        assertEquals(
            "Set custom target",
            noPeriodTargetLabel(GroupPeriodKind.CUSTOM, true)
        )
        assertEquals(
            "No weekly target set yet.",
            noPeriodTargetLabel(GroupPeriodKind.WEEK, false)
        )
        assertEquals(
            "No monthly target set yet.",
            noPeriodTargetLabel(GroupPeriodKind.MONTH, false)
        )
        assertEquals(
            "No custom target set yet.",
            noPeriodTargetLabel(GroupPeriodKind.CUSTOM, false)
        )
        assertEquals(
            "Weekly target set",
            periodTargetStatusMessage(
                GroupPeriodKind.WEEK, removed = false
            )
        )
        assertEquals(
            "Monthly target removed",
            periodTargetStatusMessage(
                GroupPeriodKind.MONTH, removed = true
            )
        )
        assertEquals(
            "Custom target set",
            periodTargetStatusMessage(
                GroupPeriodKind.CUSTOM, removed = false
            )
        )
        assertEquals(
            "Could not set weekly target.",
            periodTargetFailureMessage(GroupPeriodKind.WEEK)
        )
        assertEquals(
            "Could not set monthly target.",
            periodTargetFailureMessage(GroupPeriodKind.MONTH)
        )
        assertEquals(
            "Could not set custom target.",
            periodTargetFailureMessage(GroupPeriodKind.CUSTOM)
        )
    }

    // F4) The due gate the four arms now consult
    // before any cloud fetch: a future next-attempt
    // stamp is not due, a past/absent one is.
    @Test
    fun pendingOpDue_gate() {
        val prefs = context.getSharedPreferences(
            "one_crore_groups_store_prefs", Context.MODE_PRIVATE
        )
        val now = System.currentTimeMillis()
        for (op in listOf(
            "rename", "target", "period", "remove"
        )) {
            val opKey = "$op|grp_r32b|x"
            prefs.edit().remove(
                "pending_op_next_attempt_$opKey"
            ).commit()
            assertTrue(
                op,
                GroupRepository.isPendingOpDue(context, opKey)
            )
            prefs.edit().putLong(
                "pending_op_next_attempt_$opKey",
                now + 3_600_000L
            ).commit()
            assertFalse(
                op,
                GroupRepository.isPendingOpDue(context, opKey)
            )
            prefs.edit().putLong(
                "pending_op_next_attempt_$opKey",
                now - 1_000L
            ).commit()
            assertTrue(
                op,
                GroupRepository.isPendingOpDue(context, opKey)
            )
        }
    }
}
