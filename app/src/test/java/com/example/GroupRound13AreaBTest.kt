package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.groups.ShareInviteOutcome
import com.example.groups.mergeMemberHistoryDaysForPush
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 13 Area B regression tests. Transaction/network
 * paths (refresh actor fence end-to-end, invite publish
 * transaction, landing page) are trace-reviewed; the pure
 * classifiers, merges, parsers and prefs-level fixes are
 * pinned here. Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound13AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.now()
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
        context.getSharedPreferences("pending_invite", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() {
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
        context.getSharedPreferences("pending_invite", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun member(
        userId: String = "a",
        todayCount: Long = 0L,
        lifetime: Long = 0L,
        weekly: Long = 0L,
        joinedAtMillis: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weekKey,
        updatedAtMillis = 100L,
        joinedAtMillis = joinedAtMillis
    )

    private fun group(
        id: String = "grp_r13b",
        inviteCode: String = "ABC234",
        members: List<GroupMemberProgress> = listOf(member()),
        creator: String = "a",
        owners: List<String> = listOf("a"),
        updatedAtMillis: Long = 100L
    ) = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = inviteCode,
        type = GroupType.MAIN_DUROOD,
        creatorUserId = creator,
        ownerUserIds = owners,
        members = members,
        serverTotalCount = members.sumOf { it.lifetimeTotalCount },
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis
    )

    private fun prefs() = context.getSharedPreferences(
        "one_crore_groups_store_prefs", Context.MODE_PRIVATE
    )

    // P1: reduction / foreign delta are not proof; stamp
    // and exact match are.
    @Test
    fun statsProof_reductionAndForeignDeltaNotProof() {
        val attempted = member(
            todayCount = 400L, lifetime = 900L, weekly = 400L
        ).copy(statsPushStamps = listOf("push-1"))
        // Server unchanged at the pre-reduction 1000.
        assertFalse(
            GroupRepository.statsPushDeltaAlreadyIncluded(
                attempted.copy(
                    todayCount = 500L, lifetimeTotalCount = 1000L,
                    weeklyCount = 500L, statsPushStamps = emptyList()
                ),
                attempted
            )
        )
        // Foreign push beyond a positive attempted value.
        val positive = member(
            todayCount = 600L, lifetime = 1100L, weekly = 600L
        ).copy(statsPushStamps = listOf("push-2"))
        assertFalse(
            GroupRepository.statsPushDeltaAlreadyIncluded(
                positive.copy(
                    todayCount = 700L, lifetimeTotalCount = 1200L,
                    weeklyCount = 700L,
                    statsPushStamps = listOf("foreign")
                ),
                positive
            )
        )
        // Beyond with OUR stamp retained: landed, then moved.
        assertTrue(
            GroupRepository.statsPushDeltaAlreadyIncluded(
                positive.copy(
                    todayCount = 700L, lifetimeTotalCount = 1200L,
                    weeklyCount = 700L,
                    statsPushStamps = listOf("push-2", "foreign")
                ),
                positive
            )
        )
        // Exact counted-field match (zero-delta / legacy).
        assertTrue(
            GroupRepository.statsPushDeltaAlreadyIncluded(
                positive.copy(statsPushStamps = emptyList()),
                positive.copy(statsPushStamps = emptyList())
            )
        )
    }

    // P1: stamps survive the Firestore parse, bounded.
    @Test
    fun statsStamps_parseBounded() {
        val stamps = (1..20).map { "stamp-$it" } + listOf("", "  ")
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r13b",
            mapOf(
                "name" to "Halqa",
                "inviteCode" to "ABC234",
                "type" to "main_durood",
                "creatorUserId" to "a",
                "ownerUserIds" to listOf("a"),
                "memberIds" to listOf("a"),
                "members" to listOf(
                    mapOf(
                        "userId" to "a",
                        "displayName" to "a",
                        "todayCount" to 1L,
                        "todayDateKey" to todayKey,
                        "lifetimeTotalCount" to 1L,
                        "weeklyCount" to 1L,
                        "weeklyDateKey" to weekKey,
                        "updatedAtMillis" to 100L,
                        "statsPushStamps" to stamps
                    )
                ),
                "serverTotalCount" to 1L,
                "createdAtMillis" to 1_700_000_000_000L,
                "updatedAtMillis" to 100L
            )
        )
        val row = parsed!!.members.single()
        assertEquals(
            GroupRepository.MAX_STATS_PUSH_STAMPS,
            row.statsPushStamps.size
        )
        assertEquals("stamp-20", row.statsPushStamps.last())
    }

    // P2: mirror merges max per day; explicit reduce wins
    // exactly, including removal at zero.
    @Test
    fun mirrorMerge_maxPerDay_explicitReduceExact() {
        val self = member(lifetime = 1000L, todayCount = 150L, weekly = 150L)
        val merged = mergeMemberHistoryDaysForPush(
            existingDocDays = mapOf(todayKey to 150L),
            ledgerDays = mapOf(todayKey to 100L),
            groupCreatedAtMillis = 0L,
            member = self,
            today = today
        )
        assertEquals(150L, merged[todayKey])

        val reduced = mergeMemberHistoryDaysForPush(
            existingDocDays = mapOf(todayKey to 150L),
            ledgerDays = mapOf(todayKey to 90L),
            groupCreatedAtMillis = 0L,
            member = self,
            today = today,
            explicitReduceDays = mapOf(todayKey to 90L)
        )
        assertEquals(90L, reduced[todayKey])

        val removed = mergeMemberHistoryDaysForPush(
            existingDocDays = mapOf(todayKey to 150L),
            ledgerDays = emptyMap(),
            groupCreatedAtMillis = 0L,
            member = self,
            today = today,
            explicitReduceDays = mapOf(todayKey to 0L)
        )
        assertNull(removed[todayKey])
    }

    // P2: seed never raises the ledger over an owed
    // explicit-reduce target.
    @Test
    fun seedGuard_reduceTargetCapsSeed() {
        val g = group(
            members = listOf(
                member(todayCount = 500L, lifetime = 500L, weekly = 500L)
            )
        )
        GroupRepository.markPendingHistoryReduce(
            context, g.id, "a", todayKey, 90L
        )
        GroupRepository.seedGroupDailyLedgerTodayIfMissing(
            context, g.id, g, "a", todayKey
        )
        val days = GroupRepository
            .getGroupDailyLedgerSnapshot(context, "a")[g.id].orEmpty()
        assertEquals(90L, days[todayKey])
        assertEquals(
            mapOf(todayKey to 90L),
            GroupRepository.readPendingHistoryReduceDays(context, g.id, "a")
        )
    }

    // P2: actor fence — only the exact signed-in actor.
    @Test
    fun actorFence_exactActorOnly() {
        assertTrue(GroupRepository.actorFenceAllows("a", "a"))
        assertFalse(GroupRepository.actorFenceAllows("b", "a"))
        assertFalse(GroupRepository.actorFenceAllows(null, "a"))
        assertFalse(GroupRepository.actorFenceAllows("", "a"))
        assertFalse(GroupRepository.actorFenceAllows("a", ""))
    }

    // P2: local-absent merge filters pending-removed and
    // heals owners/creator against the remaining members.
    @Test
    fun mergeLocalNull_filtersPendingRemoved() {
        val remote = group(
            members = listOf(
                member("a", lifetime = 10L),
                member("b", lifetime = 20L)
            ),
            creator = "b",
            owners = listOf("b")
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(
            local = null,
            remote = remote,
            pendingRemovedUserIds = setOf("b")
        )
        assertEquals(listOf("a"), merged.members.map { it.userId })
        assertEquals(listOf("a"), merged.effectiveOwnerUserIds())
        assertEquals("a", merged.creatorUserId)
        assertEquals(10L, merged.serverTotalCount)

        val empty = GroupRepository.mergeRemoteAndLocalGroup(
            local = null,
            remote = remote,
            pendingRemovedUserIds = setOf("a", "b")
        )
        assertTrue(empty.members.isEmpty())
        assertTrue(empty.effectiveOwnerUserIds().isEmpty())
        assertEquals(0L, empty.serverTotalCount)
    }

    // P3: future-only mirror neither excludes Top 3 nor
    // counts as pending work; an ordinary mirror does both.
    @Test
    fun futureOnlyMirror_top3AndPendingGate() {
        val g = group()
        GroupRepository.upsertGroupLocally(context, g)
        val futureKey = today.plusDays(3).toString()
        // Seed the future ledger day with a future-dated tap.
        // (restoreGroupDailyLedgerFromBackup now refuses
        // signed-out at the Round 29 actor fence, and this
        // Robolectric session has no signed-in Firebase user;
        // the restore path itself is not under test here.)
        runBlocking {
            GroupRepository.adjustMainGroupCount(
                context, "a", "a", g.id, 50L,
                todayDateKey = futureKey
            ).getOrThrow()
        }
        prefs().edit()
            // The seeding tap also marked the group dirty; that
            // is not the pending state under test.
            .remove("dirty_group_sync_ids")
            .putStringSet(
                "pending_mirror_sync_ids", setOf("${g.id}|a")
            )
            .putStringSet(
                "pending_mirror_future_only_ids", setOf("${g.id}|a")
            )
            .commit()
        assertFalse(
            g.id in GroupRepository
                .top3ExcludedPendingGroupIds(context, "a")
        )
        assertFalse(
            g.id in GroupRepository
                .top3ImmediateRetryExcludedGroupIds(context, "a")
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context, "a"))

        // Same entry without the future-only marker: real
        // owed mirror — excluded and pending.
        prefs().edit()
            .putStringSet("pending_mirror_future_only_ids", emptySet())
            .commit()
        assertTrue(
            g.id in GroupRepository
                .top3ExcludedPendingGroupIds(context, "a")
        )
        assertTrue(GroupRepository.hasPendingGroupOps(context, "a"))
    }

    // P3: legacy invalid invite code blocks sharing.
    @Test
    fun share_invalidLegacyCodeBlocked() = runBlocking {
        // Signed-in member + local copy: membership verifies
        // first (Round 18/26), then the invalid code blocks.
        TestAuthSeed.signIn()
        for (bad in listOf("ABC2", "ABC2345", "ABC-23", "ABC23/")) {
            GroupRepository.upsertGroupLocally(
                context, group(inviteCode = bad)
            )
            val outcome = GroupRepository.launchMergedWhatsAppInvite(
                context, group(inviteCode = bad)
            )
            assertEquals(
                "code $bad blocked",
                ShareInviteOutcome.BlockedInvalidCode, outcome
            )
        }
        assertNull(GroupRepository.getLastSharedInviteMessageForTest())
    }

    // P3: parser parity — percent-encoding, label /extra,
    // semicolon query all reject; valid forms still parse.
    @Test
    fun parserParity_percentLabelSemicolon() {
        val host = "https://gen-lang-client-0318050933.firebaseapp.com"
        // App URI parser.
        assertEquals(
            "ABC234", InviteLink.extractCodeFromUri("$host/join/ABC234")
        )
        assertNull(
            InviteLink.extractCodeFromUri("$host/join/ABC%32%33%34")
        )
        assertNull(
            InviteLink.extractCodeFromUri("$host/join?code=ABC%32%33%34")
        )
        assertNull(
            InviteLink.extractCodeFromUri("$host/join?code=ABC234;foo=1")
        )
        assertNull(
            InviteLink.extractCodeFromUri("$host/join?code=ABC234&code=XYZ789")
        )
        // Manual input extraction.
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput("Invite Code: ABC234")
        )
        assertFalse(
            GroupLogic.extractInviteCodeInput(
                "Invite Code: ABC234/extra"
            ) == "ABC234"
        )
        assertFalse(
            GroupLogic.extractInviteCodeInput(
                "$host/join?code=ABC234;foo=1"
            ) == "ABC234"
        )
        assertFalse(
            GroupLogic.extractInviteCodeInput(
                "$host/join/ABC%32%33%34"
            ) == "ABC234"
        )
        assertFalse(
            GroupLogic.extractInviteCodeInput(
                "$host/join?co%64e=ABC234"
            ) == "ABC234"
        )
    }

    // P3: other-account pending invite — bound invite
    // kept, tapped code surfaces as a one-shot notice.
    @Test
    fun pendingInvite_otherAccountKeptWithNotice() {
        val now = 1_700_000_000_000L
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(context, "ABC234", "userA", now)
        )
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(context, "XYZ789", "userB", now + 1)
        )
        // Bound invite unchanged, still userA's.
        assertEquals(
            "ABC234", PendingInviteStore.peek(context, "userA", now + 2)
        )
        // Notice hidden from the bound account, shown once
        // to the tapping account.
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now + 2
            )
        )
        assertEquals(
            "XYZ789",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now + 2
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now + 3
            )
        )
        // Expired notice drops.
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(context, "XYZ789", "userB", now + 4)
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB",
                now + 4 + PendingInviteStore.PENDING_INVITE_TTL_MILLIS + 1
            )
        )
        assertEquals(
            PendingInviteSaveResult.INVALID,
            PendingInviteStore.save(context, "ABC2", "userB", now)
        )
    }

    // P3: backup restore — dirty + mirror owed for the
    // restoring user, every member's baseline cleared;
    // an older backup restores nothing and dirties nothing.
    @Test
    fun backupRestore_dirtyMirrorBaselines() {
        TestAuthSeed.signIn()
        val backup = group(
            members = listOf(
                member("a", lifetime = 10L),
                member("b", lifetime = 20L)
            ),
            updatedAtMillis = 200L
        )
        prefs().edit()
            .putString(
                "last_synced_member_${backup.id}|a",
                "1|1|$todayKey|1|$weekKey|50"
            )
            .putString(
                "last_synced_member_${backup.id}|b",
                "2|2|$todayKey|2|$weekKey|50"
            )
            .commit()
        assertEquals(
            1,
            GroupRepository.restoreGroupsFromBackup(
                context, "a", listOf(backup)
            )
        )
        assertTrue(
            backup.id in GroupRepository
                .getDirtyGroupSyncIds(context, "a")
        )
        assertTrue(
            "${backup.id}|a" in GroupRepository
                .getPendingMirrorSyncIdsForTest(context)
        )
        assertNull(
            GroupRepository.readLastSyncedMemberForTest(
                context, backup.id, "a"
            )
        )
        assertNull(
            GroupRepository.readLastSyncedMemberForTest(
                context, backup.id, "b"
            )
        )

        // Older backup: no restore, no new dirty/mirror.
        GroupRepository.resetForTest(context)
        GroupRepository.upsertGroupLocally(
            context, backup.copy(updatedAtMillis = 300L)
        )
        assertEquals(
            0,
            GroupRepository.restoreGroupsFromBackup(
                context, "a", listOf(backup)
            )
        )
        assertFalse(
            backup.id in GroupRepository
                .getDirtyGroupSyncIds(context, "a")
        )
        assertTrue(
            GroupRepository.getPendingMirrorSyncIdsForTest(context)
                .isEmpty()
        )
    }

    // P3: malformed group ids are rejected by the guard
    // every document(groupId) path now checks.
    @Test
    fun malformedGroupId_guard() {
        assertTrue(GroupRepository.isValidFirestoreId("grp_1-a"))
        for (bad in listOf("", "a/b", "a b", "a.b", "x".repeat(129))) {
            assertFalse(
                "id '$bad' rejected",
                GroupRepository.isValidFirestoreId(bad)
            )
        }
    }
}
