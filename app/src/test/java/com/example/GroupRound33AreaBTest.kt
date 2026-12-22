package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupCelebrationStore
import com.example.groups.GroupFieldStamps
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupServerConfirmation
import com.example.groups.GroupType
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import java.time.ZoneId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 33 Area B regression tests.
 * F1) An owner write (rename / target / add-owner /
 *     remove-owner) made while the clock ran ahead
 *     stamped the local registry max(now, stamp + 1).
 *     After correction the pending write landed in
 *     the cloud at a real stamp, but merges kept the
 *     future local group/field stamps (max), the next
 *     owner write perpetuated future + 1, and
 *     celebration freshness (group stamp <= the
 *     server confirmation's group version) failed
 *     week after week on an untapped group — the
 *     weekly MISSED notice never fired. Beyond-window
 *     local group/field stamps now clamp on merge
 *     (to the cloud stamp) and the owner-write stamp
 *     is tapResolvedNowMillis-bounded with the field
 *     stamps healed first (withFieldStamps max-wins
 *     would otherwise keep the future mark).
 *     Within-window stamps stand: monotonicity and
 *     the unconfirmed-version freshness block are
 *     unchanged. Owner-write wiring itself needs a
 *     signed-in session the harness cannot seed; the
 *     stamp/heal/merge behaviour it composes is
 *     pinned here.
 * F2) The pending-join transaction re-stamps its
 *     payload before writing (Round 32), so a
 *     post-correction denial cannot be stamp-caused
 *     — yet joinDenialIsPermanent judged the
 *     never-healed local row, so a permanent denial
 *     behind a future local row classified transient
 *     forever (retry every refresh, worker wake,
 *     Top 3 exclusion). retryPendingJoin now heals
 *     and persists the local row before the
 *     transaction; the denial classification judges
 *     the healed row, classifies permanent, and the
 *     refresh loop clears the pending flag on
 *     outcome.permanent (existing wiring). Manual
 *     join is untouched. The transaction itself
 *     needs a signed-in Firestore session; the heal,
 *     its persistence and the classification are
 *     pinned here.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound33AreaBTest {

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
        GroupCelebrationStore.resetForTest(context)
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
        GroupCelebrationStore.resetForTest(context)
    }

    private fun member(
        userId: String,
        updatedAtMillis: Long = 100L,
        joinedAtMillis: Long = 0L,
        weeklyCount: Long = 0L,
        weeklyDateKey: String = weekKey,
        todayDateKey: String = todayKey
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = 0L,
        todayDateKey = todayDateKey,
        lifetimeTotalCount = 0L,
        weeklyCount = weeklyCount,
        weeklyDateKey = weeklyDateKey,
        updatedAtMillis = updatedAtMillis,
        joinedAtMillis = joinedAtMillis
    )

    private fun group(
        id: String = "grp_r33b",
        name: String = "Halqa",
        members: List<GroupMemberProgress> =
            listOf(member("x"), member("y")),
        updatedAtMillis: Long = 1_700_000_100_000L,
        fieldUpdatedAtMillis: Map<String, Long> = emptyMap()
    ) = GroupItem(
        id = id,
        name = name,
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "x",
        ownerUserIds = listOf("x"),
        members = members,
        serverTotalCount = 0L,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis,
        weeklyTargetCount = 100L,
        fieldUpdatedAtMillis = fieldUpdatedAtMillis
    )

    // F1) The heal itself: beyond-window group/field
    // stamps clamp to the ceiling (never above now);
    // within-window stamps return the group as-is.
    @Test
    fun healedFutureGroupStamps_clampsBeyondWindowOnly() {
        val now = 1_700_000_000_000L
        val future = now + 7L * 86_400_000L
        val window =
            GroupRepository.GROUP_STAMP_FUTURE_WINDOW_MILLIS
        val poisoned = group(
            updatedAtMillis = future,
            fieldUpdatedAtMillis = mapOf(
                GroupFieldStamps.NAME to future,
                GroupFieldStamps.OWNERS to now - 1_000L
            )
        )
        // Merge ceiling = the cloud stamp.
        val cloudStamp = now - 60_000L
        val healed = GroupRepository.healedFutureGroupStamps(
            poisoned, now, ceilingMillis = cloudStamp
        )
        assertEquals(cloudStamp, healed.updatedAtMillis)
        assertEquals(
            cloudStamp, healed.fieldStamp(GroupFieldStamps.NAME)
        )
        // A stamp inside the window stands.
        assertEquals(
            now - 1_000L,
            healed.fieldStamp(GroupFieldStamps.OWNERS)
        )
        // Local owner-write ceiling defaults to now,
        // and a ceiling above now never heals above now.
        assertEquals(
            now,
            GroupRepository.healedFutureGroupStamps(
                poisoned, now
            ).updatedAtMillis
        )
        assertEquals(
            now,
            GroupRepository.healedFutureGroupStamps(
                poisoned, now, ceilingMillis = now + window
            ).updatedAtMillis
        )
        // Within-window skew is untouched (same copy).
        val skewed = group(
            updatedAtMillis = now + window,
            fieldUpdatedAtMillis = mapOf(
                GroupFieldStamps.NAME to now + 300_000L
            )
        )
        assertSame(
            skewed,
            GroupRepository.healedFutureGroupStamps(skewed, now)
        )
        // The owner-write stamp composed from it:
        // future stamps now, window-edge caps, small
        // skew keeps its monotonic +1.
        assertEquals(
            now,
            GroupRepository.tapResolvedNowMillis(future, now)
        )
        assertEquals(
            now + window,
            GroupRepository.tapResolvedNowMillis(
                now + window, now
            )
        )
        assertEquals(
            now + 300_001L,
            GroupRepository.tapResolvedNowMillis(
                now + 300_000L, now
            )
        )
    }

    // F1) Remote merge: the future local stamp no
    // longer survives the max, and the future NAME
    // field stamp no longer wins its field over the
    // legit cloud rename. Preserved intent still
    // keeps its value, with the stamp healed.
    @Test
    fun remoteMerge_clampsFutureLocalStamps() {
        val now = 1_700_000_000_000L
        val future = now + 7L * 86_400_000L
        val cloudStamp = now - 60_000L
        val local = group(
            name = "Stale Local Name",
            updatedAtMillis = future,
            fieldUpdatedAtMillis = mapOf(
                GroupFieldStamps.NAME to future
            )
        )
        val remote = group(
            name = "Cloud Name",
            updatedAtMillis = cloudStamp
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote, nowMillis = now
        )
        assertEquals(cloudStamp, merged.updatedAtMillis)
        assertEquals("Cloud Name", merged.name)
        assertTrue(
            merged.fieldStamp(GroupFieldStamps.NAME) <= cloudStamp
        )

        val preserved = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote,
            preserveLocalName = true,
            nowMillis = now
        )
        assertEquals("Stale Local Name", preserved.name)
        assertEquals(cloudStamp, preserved.updatedAtMillis)
        assertEquals(
            cloudStamp,
            preserved.fieldStamp(GroupFieldStamps.NAME)
        )
    }

    // F1) Outcome merge (a pending owner write just
    // landed at a real cloud stamp): the future local
    // stamp does not ride over the outcome.
    @Test
    fun outcomeMerge_clampsFutureLocalStamps() {
        val now = 1_700_000_000_000L
        val future = now + 7L * 86_400_000L
        val cloudStamp = now - 5_000L
        val local = group(
            name = "Renamed",
            updatedAtMillis = future,
            fieldUpdatedAtMillis = mapOf(
                GroupFieldStamps.NAME to future,
                GroupFieldStamps.WEEKLY_TARGET to future
            )
        )
        val outcome = group(
            name = "Renamed",
            updatedAtMillis = cloudStamp
        )
        val merged = GroupRepository.mergeOutcomeGroup(
            local, outcome,
            preserveWeeklyTarget = true,
            nowMillis = now
        )
        assertEquals(cloudStamp, merged.updatedAtMillis)
        assertEquals(
            cloudStamp, merged.fieldStamp(GroupFieldStamps.NAME)
        )
        // Preserved target intent keeps its value; its
        // bogus stamp heals to the outcome stamp.
        assertEquals(
            cloudStamp,
            merged.fieldStamp(GroupFieldStamps.WEEKLY_TARGET)
        )
    }

    // F1) Within-window monotonicity preserved: a
    // local stamp a few minutes ahead (small skew /
    // unconfirmed local version) still wins its field
    // and the merged stamp, exactly as before.
    @Test
    fun merge_withinWindowLocalStampStillWins() {
        val now = 1_700_000_000_000L
        val skewedStamp = now + 300_000L
        val local = group(
            name = "Local Name",
            updatedAtMillis = skewedStamp,
            fieldUpdatedAtMillis = mapOf(
                GroupFieldStamps.NAME to skewedStamp
            )
        )
        val remote = group(
            name = "Cloud Name",
            updatedAtMillis = now - 60_000L
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote, nowMillis = now
        )
        assertEquals(skewedStamp, merged.updatedAtMillis)
        assertEquals("Local Name", merged.name)
    }

    // F1) Celebration freshness passes after the
    // clamp: a server-confirmed Sunday look advances
    // the week snapshot's last-seen (the MISSED
    // freshness input) for the clamped merge, never
    // for the unclamped future-stamped copy; the
    // closed week's MISSED then fires on Wednesday.
    @Test
    fun celebrationFreshness_passesAfterClamp() {
        val zone = ZoneId.systemDefault()
        fun millisOn(day: LocalDate, hour: Int): Long =
            day.atStartOfDay(zone).toInstant().toEpochMilli() +
                hour * 3_600_000L
        // 2026-W49 = Mon 30 Nov – Sun 6 Dec; Wed 9 Dec
        // is W50 (same fixture as the rollover tests).
        val monday = LocalDate.of(2026, 11, 30)
        val sunday = LocalDate.of(2026, 12, 6)
        val wednesday = LocalDate.of(2026, 12, 9)
        val sundayNoon = millisOn(sunday, 12)
        val cloudStamp = millisOn(sunday, 11)
        val future = sundayNoon + 7L * 86_400_000L
        val members = listOf(
            member(
                "x",
                updatedAtMillis = cloudStamp,
                weeklyCount = 50L,
                weeklyDateKey = "2026-W49",
                todayDateKey = sunday.toString()
            ),
            member(
                "y",
                updatedAtMillis = cloudStamp,
                weeklyDateKey = "2026-W49",
                todayDateKey = sunday.toString()
            )
        )
        val local = group(
            members = members,
            updatedAtMillis = future,
            fieldUpdatedAtMillis = mapOf(
                GroupFieldStamps.NAME to future
            )
        )
        val remote = group(
            members = members,
            updatedAtMillis = cloudStamp
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote, nowMillis = sundayNoon
        )
        assertEquals(cloudStamp, merged.updatedAtMillis)
        val confirmation = mapOf(
            merged.id to GroupServerConfirmation(
                atMillis = sundayNoon,
                groupUpdatedAtMillis = cloudStamp
            )
        )
        GroupCelebrationStore.writeWeekSnapshot(
            context, "x", merged.id, "2026-W49", 50L,
            millisOn(monday, 12)
        )
        GroupCelebrationStore.getNextUnseenCelebration(
            context, "x", listOf(merged),
            today = sunday,
            nowMillis = sundayNoon,
            serverConfirmedAtByGroup = confirmation
        )
        // Freshness passed: the confirmed Sunday look
        // advanced last-seen to Sunday noon.
        assertEquals(
            sundayNoon,
            GroupCelebrationStore.readWeekSnapshot(
                context, "x", merged.id
            )?.third
        )
        // Control: the unclamped future-stamped copy
        // never confirms — last-seen stays Monday.
        val control = local.copy(id = "grp_r33b_control")
        GroupCelebrationStore.writeWeekSnapshot(
            context, "x", control.id, "2026-W49", 50L,
            millisOn(monday, 12)
        )
        GroupCelebrationStore.getNextUnseenCelebration(
            context, "x", listOf(control),
            today = sunday,
            nowMillis = sundayNoon,
            serverConfirmedAtByGroup = mapOf(
                control.id to GroupServerConfirmation(
                    atMillis = sundayNoon,
                    groupUpdatedAtMillis = cloudStamp
                )
            )
        )
        assertEquals(
            millisOn(monday, 12),
            GroupCelebrationStore.readWeekSnapshot(
                context, "x", control.id
            )?.third
        )
        // Wednesday: the closed week (50 of 100, seen
        // fresh on Sunday) judges MISSED.
        val notice = GroupCelebrationStore.getNextUnseenCelebration(
            context, "x", listOf(merged),
            today = wednesday,
            nowMillis = millisOn(wednesday, 12),
            serverConfirmedAtByGroup = confirmation
        )
        assertEquals(
            "${merged.id}_weekly_target_2026-W49_missed",
            notice?.id
        )
    }

    // F2) Before the heal a future-stamp denial is
    // transient (re-stampable); the healed row —
    // persisted to the registry by the pending-join
    // retry — classifies a denial permanent, so the
    // pending flag clears instead of retrying forever.
    @Test
    fun pendingJoinHeal_permanentDenialClassifiesPermanent() {
        val now = System.currentTimeMillis()
        val future = now + 7L * 86_400_000L
        val futureRow = member(
            "x",
            updatedAtMillis = future,
            joinedAtMillis = future
        )
        // Future-stamp-only denial, before any heal:
        // still transient.
        assertFalse(
            GroupRepository.joinDenialIsPermanent(
                member = futureRow,
                nowMillis = now,
                permissionDenied = true,
                stillSignedIn = true
            )
        )
        GroupRepository.upsertGroupLocally(
            context,
            group(members = listOf(futureRow, member("y")))
        )
        val healed = GroupRepository.healPendingJoinMemberRow(
            context, "grp_r33b", futureRow, now
        )
        // The registry parse already clamps a future stamp to
        // its parse-time now+5min ceiling, inside the rules
        // window (server+600s), so the heal leaves that
        // in-window stamp standing instead of re-stamping to
        // exactly now. Judge against the rules window, not
        // captured-now+5min: the parse ceiling is minted
        // after `now` was captured, so it drifts past
        // now+300_000 by the elapsed milliseconds
        // (round-3 triage). What matters: the beyond-window
        // future stamp is gone.
        assertTrue(healed.updatedAtMillis in now..now + 600_000L)
        assertTrue(healed.joinedAtMillis in now..now + 600_000L)
        // The healed row is what the registry holds now
        // (the next refresh cannot resurrect the future
        // row and re-mask a permanent denial).
        val persisted = GroupRepository.getGroupById(
            context, "grp_r33b"
        )?.members?.first { it.userId == "x" }
        assertEquals(healed.updatedAtMillis, persisted?.updatedAtMillis)
        assertEquals(healed.joinedAtMillis, persisted?.joinedAtMillis)
        // A denial of the healed row (the row the
        // transaction actually writes) is permanent.
        assertTrue(
            GroupRepository.joinDenialIsPermanent(
                member = healed,
                nowMillis = now,
                permissionDenied = true,
                stillSignedIn = true
            )
        )
        // A normal row heals to itself, untouched. Use a
        // uid with no registry row: heal judges the
        // CURRENT registry row when one exists (the "y"
        // row above carries the fixture defaults, not
        // this row), so "y" here would compare against
        // that row instead (round-3 triage, tail behind
        // the first failure).
        val normalRow = member(
            "z",
            updatedAtMillis = now - 1_000L,
            joinedAtMillis = now - 2_000L
        )
        assertEquals(
            normalRow,
            GroupRepository.healPendingJoinMemberRow(
                context, "grp_r33b", normalRow, now
            )
        )
    }
}
