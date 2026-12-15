package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupJoinException
import com.example.groups.GroupJoinFailureKind
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 27 Area B regression tests.
 * F1) Join fences used authUidMismatch, which passes
 *     signed-out: a sign-out during the lookup / max-5
 *     fetch ran the join signed-out (tx auth-null ->
 *     local fallback member append + pending-join +
 *     clearRejoinState ledger/baseline/dirty wipe; the
 *     already-member arm cleared the pending join), and
 *     denial classification treated signed-out as
 *     PERMANENT. The join fence is now the strict
 *     !actorStillSignedIn at entry + every recheck, and
 *     a denial is permanent only while the actor is
 *     still signed in. Signed-out is the Robolectric
 *     default here, so the real join entry is exercised
 *     end to end: TRANSIENT failure, whole group store
 *     byte-identical (no member append, no pending-join
 *     change, ledger/baseline/dirty intact).
 * F2) Create had the same hole: a sign-out during the
 *     cloud code-check registered the group +
 *     pending-create signed-out. Strict fence now;
 *     signed-out create fails with no registry /
 *     pending-create residue.
 * F3) The share message was built at publish time and
 *     the launch recheck judged membership + code only,
 *     so a rename between publish and launch shared
 *     the old name with the live link. The text is now
 *     rebuilt at each launch from the freshest copy
 *     with the bound code forced; the pure builder is
 *     pinned here, the Main-thread refresh wiring is
 *     trace-reviewed. Copy still copies the FULL link.
 *
 * Signed-in offline join/create: the cached auth uid
 * passes actorStillSignedIn offline (the same fence
 * Round 26 share/copy already rely on), so that path
 * is unchanged by construction — but it cannot be
 * exercised here: the harness has no Firebase auth
 * seed (no mockito/mockk, no auth override seam), and
 * the existing ExampleRobolectricTest join/create
 * calls run signed-out. Those tests will need an auth
 * seed when the suite eventually runs.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound27AreaBTest {

    private lateinit var context: Context
    private val todayKey: String = LocalDate.now().toString()
    private val weekKey: String =
        GroupLogic.currentIsoWeekKey(LocalDate.now())

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // Signed-out is the state under test: make it
        // explicit if a FirebaseApp exists in this sandbox.
        runCatching {
            if (FirebaseApp.getApps(context).isNotEmpty()) {
                FirebaseAuth.getInstance().signOut()
            }
        }
        GroupRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
    }

    private fun member(
        userId: String,
        todayCount: Long = 0L,
        lifetime: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = 0L,
        weeklyDateKey = weekKey,
        updatedAtMillis = 100L,
        joinedAtMillis = 0L
    )

    private fun group(
        name: String = "Halqa",
        inviteCode: String = "ABC234",
        members: List<GroupMemberProgress> = listOf(member("owner"))
    ) = GroupItem(
        id = "grp_r27b",
        name = name,
        inviteCode = inviteCode,
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "owner",
        ownerUserIds = listOf("owner"),
        members = members,
        serverTotalCount = members.sumOf { it.lifetimeTotalCount },
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L,
        weeklyTargetCount = 115_000L
    )

    // F1a) Signed-out join of a local group the joiner is
    // not a member of, with a previous membership's
    // ledger / baseline / dirty / pending-join already
    // on the phone: TRANSIENT (never PERMANENT), no
    // local member append, and the whole store —
    // registry, pending-join, ledger, baseline, dirty —
    // byte-identical afterwards.
    @Test
    fun join_signedOut_noLocalAppendNoWipeTransient() = runBlocking {
        val seeded = group()
        GroupRepository.restoreLocalGroupsSnapshot(
            context, mapOf(seeded.id to seeded)
        )
        val ledgerJson =
            """{"joiner":{"grp_r27b":{"$todayKey":42}}}"""
        GroupRepository.restoreGroupStoreSnapshot(
            context,
            GroupRepository.snapshotGroupStore(context) + mapOf(
                "pending_join_sync_ids" to
                    setOf("grp_r27b|joiner"),
                "dirty_group_sync_ids" to
                    setOf("grp_r27b|joiner"),
                "group_daily_ledger_json" to ledgerJson,
                "last_synced_member_grp_r27b|joiner" to
                    "100|7|$todayKey|50|$weekKey|1000|0||Joiner"
            )
        )
        assertNotNull(
            GroupRepository.readLastSyncedMemberForTest(
                context, "grp_r27b", "joiner"
            )
        )
        val before = GroupRepository.snapshotGroupStore(context)

        val result = GroupRepository.joinGroupByCode(
            context = context,
            userId = "joiner",
            displayName = "Joiner",
            rawInviteCode = "ABC234",
            todayDateKey = todayKey
        )

        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is GroupJoinException)
        assertEquals(
            GroupJoinFailureKind.TRANSIENT,
            (error as GroupJoinException).kind
        )
        // No member append, no pending-join change, no
        // ledger/baseline/dirty wipe: store untouched.
        assertEquals(
            before, GroupRepository.snapshotGroupStore(context)
        )
        assertEquals(
            listOf("owner"),
            GroupRepository.getGroupById(context, "grp_r27b")
                ?.members?.map { it.userId }
        )
        assertEquals(
            mapOf(todayKey to 42L),
            GroupRepository.readGroupDailyLedgerForGroup(
                context, "grp_r27b", "joiner"
            )
        )
        assertNotNull(
            GroupRepository.readLastSyncedMemberForTest(
                context, "grp_r27b", "joiner"
            )
        )
    }

    // F1b) Signed-out join on the already-member arm:
    // the pending join must NOT be cleared signed-out
    // and the member's ledger stays intact.
    @Test
    fun join_signedOutAlreadyMember_pendingAndLedgerKept() =
        runBlocking {
            val seeded = group(
                members = listOf(
                    member("owner"),
                    member("joiner", todayCount = 7L, lifetime = 100L)
                )
            )
            GroupRepository.restoreLocalGroupsSnapshot(
                context, mapOf(seeded.id to seeded)
            )
            GroupRepository.seedGroupDailyLedgerTodayIfMissing(
                context, seeded.id, seeded, "joiner",
                todayDateKey = todayKey
            )
            GroupRepository.restoreGroupStoreSnapshot(
                context,
                GroupRepository.snapshotGroupStore(context) + mapOf(
                    "pending_join_sync_ids" to
                        setOf("grp_r27b|joiner")
                )
            )
            val before =
                GroupRepository.snapshotGroupStore(context)

            val result = GroupRepository.joinGroupByCode(
                context = context,
                userId = "joiner",
                displayName = "Joiner",
                rawInviteCode = "ABC234",
                todayDateKey = todayKey
            )

            assertTrue(result.isFailure)
            assertEquals(
                GroupJoinFailureKind.TRANSIENT,
                (result.exceptionOrNull() as GroupJoinException).kind
            )
            assertEquals(
                before, GroupRepository.snapshotGroupStore(context)
            )
            assertEquals(
                mapOf(todayKey to 7L),
                GroupRepository.readGroupDailyLedgerForGroup(
                    context, "grp_r27b", "joiner"
                )
            )
        }

    // F2) Signed-out create: fails cleanly, nothing
    // registered, no pending-create residue.
    @Test
    fun create_signedOut_noRegistryNoPendingCreate() = runBlocking {
        val before = GroupRepository.snapshotGroupStore(context)

        val result = GroupRepository.createGroup(
            context = context,
            creatorUserId = "creator",
            creatorDisplayName = "Creator",
            name = "Halqa R27",
            type = GroupType.MAIN_DUROOD,
            weeklyTargetCount = 115_000L,
            todayDateKey = todayKey
        )

        assertTrue(result.isFailure)
        assertTrue(
            GroupRepository.snapshotLocalGroups(context).isEmpty()
        )
        val after = GroupRepository.snapshotGroupStore(context)
        assertEquals(before, after)
        assertFalse(after.containsKey("pending_create_sync_ids"))
    }

    // F3) Share text rebuilt at launch: a rename since
    // publish carries the NEW name in message + subject,
    // the link is the FULL invite link for the BOUND
    // code (a fresh copy carrying a different, unproven
    // code never rides along), and the stale publish-time
    // text is not what launches.
    @Test
    fun shareLaunch_renamedGroup_newNameBoundCodeFullLink() {
        val atPublish = group(name = "Old Halqa Name")
        val staleText = GroupRepository.shareInviteTextForLaunch(
            atPublish, boundCode = "ABC234"
        )
        assertTrue(staleText.first.startsWith("Old Halqa Name"))

        // Renamed between publish and launch; the fresh
        // copy even carries a rotated code the verdict
        // never proved (the launch recheck blocks that
        // case as a collision — the builder forcing the
        // bound code is the second line of defence).
        val renamed = group(
            name = "New Halqa Name", inviteCode = "XYZ999"
        )
        val (message, subject) =
            GroupRepository.shareInviteTextForLaunch(
                renamed, boundCode = "ABC234"
            )

        assertTrue(message.startsWith("New Halqa Name"))
        assertFalse(message.contains("Old Halqa Name"))
        assertTrue(
            message.contains(
                "Join: ${InviteLink.buildInviteLink("ABC234")}"
            )
        )
        assertTrue(message.contains("/join/ABC234"))
        assertFalse(message.contains("XYZ999"))
        assertTrue(message.contains("Invite Code: ABC234"))
        assertEquals("Join New Halqa Name on 1 Crore", subject)
    }
}
