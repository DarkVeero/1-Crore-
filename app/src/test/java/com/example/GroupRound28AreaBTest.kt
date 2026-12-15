package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 28 Area B regression tests.
 * F1) Queued group ops (rename, target/period, leave,
 *     remove-member, delete, add/remove owner) checked
 *     the actor only in the ViewModel BEFORE queueing
 *     on groupWriteMutex. A refresh holds that mutex
 *     across network calls; a sign-out / switch
 *     meanwhile ran the queued op signed-out or under
 *     the other session — local registry write +
 *     pending flag + masked success, leave/delete
 *     wiping the actor's ledger/baseline/dirty. Every
 *     Locked entry now re-judges the strict
 *     actorStillSignedIn fence at mutex acquisition.
 *     Signed-out is the Robolectric default here, so
 *     each real entry is exercised end to end:
 *     account-changed failure, whole group store
 *     byte-identical (no pending flags, ledger /
 *     baseline / dirty intact). The delete-account
 *     leave (allowOwnerLeave + requireCloudLeave) is
 *     the one exemption: it proceeds past the fence
 *     to its cloud-first removal (which fails here
 *     with the server-not-confirmed message, never
 *     account-changed) and still leaves no residue.
 *     Adjust-counts stay deliberately unfenced (a made
 *     tap must not be lost); that is trace-reviewed,
 *     not pinned here.
 * F2) Remove-member rollback restored members/owners/
 *     creator/total but not removedUserIds (optimistic
 *     add) nor rawExtraMemberRows (optimistic filter):
 *     a current member stayed on the revocation list.
 *     The pure rolledBackRemovalGroup is pinned here
 *     (rawExtraMemberRows does not ride the registry
 *     JSON, so it is only observable on the object).
 * F3) Landing/app query-parser parity: a bare &code
 *     parameter (no "=") is ignored by the app parser
 *     (only code= pairs count) but counted as a second
 *     empty value by public/join.html, which rejected
 *     ?code=ABC234&code with no auto-open. The landing
 *     parser now ignores bare parameters the same way
 *     (repo fix only — hosting deploy still pending;
 *     no JS harness exists, so the landing side is
 *     static-traced). The app side is pinned here,
 *     including the neighbouring shapes re-verified
 *     for parity (percent-escapes, semicolon,
 *     duplicate code=, /JOIN/CODE, trailing slash,
 *     extra segments, fragment).
 *
 * Signed-in offline ops: the cached auth uid passes
 * actorStillSignedIn offline (the same fence Rounds
 * 26/27 already rely on), so that path is unchanged
 * by construction — but it cannot be exercised here:
 * the harness has no Firebase auth seed. Existing
 * ExampleRobolectricTest rename/target/leave/delete
 * calls run signed-out and will need an auth seed
 * when the suite eventually runs (same note as
 * Round 27 join/create).
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound28AreaBTest {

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
        lifetime: Long = 0L,
        updatedAtMillis: Long = 100L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = 0L,
        weeklyDateKey = weekKey,
        updatedAtMillis = updatedAtMillis,
        joinedAtMillis = 0L
    )

    private fun group(
        members: List<GroupMemberProgress> = listOf(
            member("owner", lifetime = 500L),
            member("owner2", lifetime = 300L),
            member("plain", todayCount = 7L, lifetime = 100L)
        ),
        ownerUserIds: List<String> = listOf("owner", "owner2"),
        removedUserIds: List<String> = emptyList(),
        rawExtraMemberRows: List<Any?> = emptyList()
    ) = GroupItem(
        id = "grp_r28b",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "owner",
        ownerUserIds = ownerUserIds,
        members = members,
        serverTotalCount = members.sumOf { it.lifetimeTotalCount },
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L,
        weeklyTargetCount = 115_000L,
        removedUserIds = removedUserIds,
        rawExtraMemberRows = rawExtraMemberRows
    )

    // Seed the group plus the actor state a signed-out
    // op must never touch: ledger, baseline, dirty.
    private fun seedStore(seeded: GroupItem = group()) {
        GroupRepository.restoreLocalGroupsSnapshot(
            context, mapOf(seeded.id to seeded)
        )
        val ledgerJson =
            """{"plain":{"grp_r28b":{"$todayKey":42}}}"""
        GroupRepository.restoreGroupStoreSnapshot(
            context,
            GroupRepository.snapshotGroupStore(context) + mapOf(
                "dirty_group_sync_ids" to
                    setOf("grp_r28b|plain"),
                "group_daily_ledger_json" to ledgerJson,
                "last_synced_member_grp_r28b|plain" to
                    "100|7|$todayKey|50|$weekKey|1000|0||Plain"
            )
        )
    }

    private fun assertAccountChanged(
        result: Result<*>,
        before: Map<String, Any?>
    ) {
        assertTrue(result.isFailure)
        assertEquals(
            "Account changed — please try again.",
            result.exceptionOrNull()?.message
        )
        // No local residue: registry, pending flags,
        // ledger, baseline and dirty all byte-identical.
        assertEquals(
            before, GroupRepository.snapshotGroupStore(context)
        )
    }

    // F1) Every queued op signed-out: honest
    // account-changed failure, store untouched. Each
    // op is judged against the same seeded store; a
    // single residue from any of them breaks the next
    // byte-identical check too.
    @Test
    fun queuedOps_signedOut_accountChangedNoResidue() =
        runBlocking {
            seedStore()
            val before =
                GroupRepository.snapshotGroupStore(context)

            assertAccountChanged(
                GroupRepository.renameGroup(
                    context, "owner", "grp_r28b", "New Name"
                ),
                before
            )
            assertAccountChanged(
                GroupRepository.setWeeklyTarget(
                    context = context,
                    userId = "owner",
                    groupId = "grp_r28b",
                    targetCount = 200_000L,
                    targetPeriodKind = GroupPeriodKind.MONTH
                ),
                before
            )
            assertAccountChanged(
                GroupRepository.leaveGroup(
                    context, "plain", "grp_r28b"
                ),
                before
            )
            assertAccountChanged(
                GroupRepository.removeGroupMember(
                    context, "owner", "grp_r28b", "plain"
                ),
                before
            )
            assertAccountChanged(
                GroupRepository.deleteGroup(
                    context, "owner", "grp_r28b"
                ),
                before
            )
            assertAccountChanged(
                GroupRepository.addGroupOwner(
                    context, "owner", "grp_r28b", "plain"
                ),
                before
            )
            assertAccountChanged(
                GroupRepository.removeGroupOwner(
                    context, "owner", "grp_r28b", "owner2"
                ),
                before
            )

            // The actor's group history is still there:
            // personal/pre-join counts never entered the
            // group, and the in-group ledger was not
            // wiped by a signed-out leave/delete.
            assertEquals(
                mapOf(todayKey to 42L),
                GroupRepository.readGroupDailyLedgerForGroup(
                    context, "grp_r28b", "plain"
                )
            )
            assertEquals(
                listOf("owner", "owner2", "plain"),
                GroupRepository.getGroupById(context, "grp_r28b")
                    ?.members?.map { it.userId }
            )
        }

    // F1 exemption) Delete-account leave proceeds past
    // the fence: signed-out here it reaches the
    // cloud-first removal and fails server-not-
    // confirmed (never account-changed), with the
    // store byte-identical — signed-in during the
    // real delete flow the same path removes the user
    // from every group, owner or not.
    @Test
    fun deleteAccountLeave_exemptFromFenceCloudFirst() =
        runBlocking {
            seedStore()
            val before =
                GroupRepository.snapshotGroupStore(context)

            val result = GroupRepository.leaveGroup(
                context, "owner", "grp_r28b",
                allowOwnerLeave = true,
                requireCloudLeave = true
            )

            assertTrue(result.isFailure)
            val message = result.exceptionOrNull()?.message
                .orEmpty()
            assertTrue(
                message.contains("server did not confirm")
            )
            assertFalse(message.contains("Account changed"))
            assertEquals(
                before, GroupRepository.snapshotGroupStore(context)
            )

            // Sole-member delete-account leave: same
            // exemption through the cloud-fetch arm.
            GroupRepository.resetForTest(context)
            seedStore(
                group(
                    members = listOf(
                        member("owner", lifetime = 500L)
                    ),
                    ownerUserIds = listOf("owner")
                )
            )
            val soleBefore =
                GroupRepository.snapshotGroupStore(context)
            val soleResult = GroupRepository.leaveGroup(
                context, "owner", "grp_r28b",
                allowOwnerLeave = true,
                requireCloudLeave = true
            )
            assertTrue(soleResult.isFailure)
            assertTrue(
                soleResult.exceptionOrNull()?.message
                    .orEmpty()
                    .contains("server did not confirm")
            )
            assertEquals(
                soleBefore,
                GroupRepository.snapshotGroupStore(context)
            )
        }

    // F2) Rollback restores removedUserIds and
    // rawExtraMemberRows from the cloud snapshot, not
    // just members/owners/creator/total. The local
    // copy is the optimistic removal: target gone from
    // members, added to the revocation list, their
    // extra row filtered out.
    @Test
    fun rollback_restoresRemovedIdsAndExtraRows() {
        val targetExtraRow = mapOf<String, Any?>(
            "userId" to "plain",
            "displayName" to "Plain"
        )
        val cloudGroup = group(
            removedUserIds = listOf("gone"),
            rawExtraMemberRows = listOf(targetExtraRow, "garbage")
        )
        val localOptimistic = group(
            members = listOf(
                member("owner", lifetime = 500L),
                member("owner2", lifetime = 300L)
            ),
            removedUserIds = listOf("gone", "plain"),
            rawExtraMemberRows = listOf("garbage")
        )

        val rolled = GroupRepository.rolledBackRemovalGroup(
            localOptimistic, cloudGroup
        )

        assertEquals(
            listOf("owner", "owner2", "plain"),
            rolled.members.map { it.userId }
        )
        // A current member is never left revoked.
        assertEquals(listOf("gone"), rolled.removedUserIds)
        assertFalse("plain" in rolled.removedUserIds)
        assertEquals(
            listOf<Any?>(targetExtraRow, "garbage"),
            rolled.rawExtraMemberRows
        )
        assertEquals(
            listOf("owner", "owner2"), rolled.ownerUserIds
        )
        assertEquals(900L, rolled.serverTotalCount)
    }

    // F3) App parser: bare code parameter ignored,
    // exactly one code= value exact-validated; the
    // neighbouring shapes agree with the landing page.
    @Test
    fun inviteQuery_bareCodeParamIgnoredParity() {
        val host =
            "https://gen-lang-client-0318050933.firebaseapp.com"
        // The Round 28 case, both orders, and bare-only.
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri(
                "$host/join?code=ABC234&code"
            )
        )
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri(
                "$host/join?code&code=ABC234"
            )
        )
        assertNull(
            InviteLink.extractCodeFromUri("$host/join?code")
        )
        assertNull(
            InviteLink.extractCodeFromUri("$host/join?code=")
        )
        // Duplicate code= still rejects; unrelated and
        // lookalike parameters never count.
        assertNull(
            InviteLink.extractCodeFromUri(
                "$host/join?code=ABC234&code=XYZ789"
            )
        )
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri(
                "$host/join?xcode=XYZ789&code=ABC234&foo=bar"
            )
        )
        assertNull(
            InviteLink.extractCodeFromUri(
                "$host/join?CODE=ABC234"
            )
        )
        assertNull(
            InviteLink.extractCodeFromUri(
                "$host/join?code==ABC234"
            )
        )
        // Percent-escapes and semicolon stay in the
        // value and reject, in both parsers.
        assertNull(
            InviteLink.extractCodeFromUri(
                "$host/join?code=ABC%32%33%34&code"
            )
        )
        assertNull(
            InviteLink.extractCodeFromUri(
                "$host/join?code=ABC234;foo=1"
            )
        )
        // Path shapes: /JOIN/CODE accepts, trailing
        // slash and extra segments reject, fragment
        // never carries the code.
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri("$host/JOIN/ABC234")
        )
        assertNull(
            InviteLink.extractCodeFromUri("$host/join/ABC234/")
        )
        assertNull(
            InviteLink.extractCodeFromUri(
                "$host/join/ABC234/extra"
            )
        )
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri(
                "$host/join?code=ABC234&code#frag"
            )
        )
        assertNull(
            InviteLink.extractCodeFromUri(
                "$host/join#code=ABC234"
            )
        )
        // Copy/share still carry the FULL invite link.
        assertEquals(
            "$host/join/ABC234",
            InviteLink.buildInviteLink("ABC234")
        )
    }
}
