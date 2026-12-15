package com.example

import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.ShareInviteOutcome
import com.example.groups.mergeMemberHistoryDaysForPush
import com.example.groups.sanitizeGroupMemberDays
import com.example.ui.screens.extractCopyableInviteLink
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 21 Area B + owner copy-link order regression
 * tests. Rules-side duplicate-drop / mass-ghost /
 * poison-heal / float-heal cases are pinned in
 * firestore.test.js; the transaction paths (stale-drop
 * get-denial, share denial block, leave denial =
 * Removed, copy publish verify) are trace-reviewed and
 * their pure decisions pinned here. Written, not run
 * (per task instruction).
 */
class GroupRound21AreaBTest {

    private val today: LocalDate = LocalDate.of(2026, 12, 15)
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    private fun member(
        userId: String = "a",
        lifetime: Long = 0L,
        todayCount: Long = 0L,
        weekly: Long = 0L,
        updatedAtMillis: Long = 1_000L,
        synthesized: Boolean = false,
        displayName: String = userId,
        joinedAtMillis: Long = 500L,
        stamps: List<String> = emptyList(),
        todayDateKey: String = todayKey,
        weeklyDateKey: String = weekKey
    ) = GroupMemberProgress(
        userId = userId,
        displayName = displayName,
        todayCount = todayCount,
        todayDateKey = todayDateKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weeklyDateKey,
        updatedAtMillis = updatedAtMillis,
        joinedAtMillis = joinedAtMillis,
        statsRowSynthesized = synthesized,
        statsPushStamps = stamps
    )

    private fun group(
        members: List<GroupMemberProgress>,
        removed: List<String> = emptyList(),
        extras: List<Any?> = emptyList()
    ) = GroupItem(
        id = "grp_r21b",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        createdAtMillis = 1_000L,
        updatedAtMillis = 1_000L,
        removedUserIds = removed,
        rawExtraMemberRows = extras
    )

    private fun doc(
        overrides: Map<String, Any?> = emptyMap()
    ): Map<String, Any?> = mapOf(
        "id" to "grp_r21b",
        "name" to "Halqa",
        "inviteCode" to "ABC234",
        "type" to "main_durood",
        "zikrName" to "",
        "targetCount" to 10_000_000L,
        "creatorUserId" to "a",
        "ownerUserIds" to listOf("a"),
        "memberIds" to listOf("a", "b"),
        "members" to listOf(
            GroupRepository.canonicalMemberRowMap(member("a")),
            GroupRepository.canonicalMemberRowMap(member("b"))
        ),
        "serverTotalCount" to 0L,
        "createdAtMillis" to 1_000L,
        "updatedAtMillis" to 1_000L
    ) + overrides

    // Owner order: copy = full link exact, invalid = null,
    // unpublished = NotReady (copy nothing).
    @Test
    fun copyInviteLink_fullLinkExactAndDecision() {
        assertEquals(
            "https://gen-lang-client-0318050933.firebaseapp.com/join/ABC234",
            extractCopyableInviteLink("ABC234")
        )
        // Round 22 Area B P3: exact only, no trim — a
        // padded code copies nothing (its normalized link
        // can be dead; publish compares exact).
        assertNull(extractCopyableInviteLink("  ABC234 \n"))
        assertNull(extractCopyableInviteLink("abc234"))
        assertNull(extractCopyableInviteLink("ABC-234"))
        assertNull(extractCopyableInviteLink(""))
        assertNull(extractCopyableInviteLink("ABC23"))

        fun decide(
            exact: Boolean,
            owed: Boolean,
            outcome: ShareInviteOutcome?
        ) = GroupRepository.copyInviteLinkDecision(exact, owed, outcome)
        // No publish proof: copies nothing.
        assertEquals(
            CopyInviteLinkOutcome.NotReady, decide(true, false, null)
        )
        // Invalid + no publish attempt: blocked.
        assertEquals(
            CopyInviteLinkOutcome.BlockedInvalidCode,
            decide(false, false, null)
        )
        // Owed publish must land; unpublished copies nothing.
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            decide(true, true, ShareInviteOutcome.Published)
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            decide(true, true, ShareInviteOutcome.Unpublished)
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedNotMember,
            decide(true, true, ShareInviteOutcome.BlockedNotMember)
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedCollision,
            decide(true, true, ShareInviteOutcome.BlockedCollision)
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedInvalidCode,
            decide(false, true, ShareInviteOutcome.BlockedInvalidCode)
        )
    }

    // F1: get-denial proof + share denial verdict.
    @Test
    fun removedGetDenial_provesRemovedAndBlocksShare() {
        assertTrue(
            GroupRepository.groupGetDenialProvesRemoved(
                permissionDenied = true,
                actorSignedIn = true,
                validGroupId = true
            )
        )
        assertFalse(
            GroupRepository.groupGetDenialProvesRemoved(
                permissionDenied = false,
                actorSignedIn = true,
                validGroupId = true
            )
        )
        assertFalse(
            GroupRepository.groupGetDenialProvesRemoved(
                permissionDenied = true,
                actorSignedIn = false,
                validGroupId = true
            )
        )
        assertFalse(
            GroupRepository.groupGetDenialProvesRemoved(
                permissionDenied = true,
                actorSignedIn = true,
                validGroupId = false
            )
        )
        assertEquals(
            ShareInviteOutcome.BlockedNotMember,
            GroupRepository.shareOutcomeForPublishDenial(true)
        )
        assertEquals(
            ShareInviteOutcome.Unpublished,
            GroupRepository.shareOutcomeForPublishDenial(false)
        )
    }

    // F2 client: extras preservation queue is ghost-first,
    // duplicate-of-remaining-member last, so the excess
    // dropped over capacity is the duplicate copy.
    @Test
    fun extrasOrder_ghostBeforeDuplicate() {
        val ghost = mapOf<String, Any?>(
            "userId" to "ghost", "lifetimeTotalCount" to 42L
        )
        val duplicateB = mapOf<String, Any?>(
            "userId" to "b", "displayName" to "b",
            "todayCount" to 0L, "todayDateKey" to todayKey,
            "lifetimeTotalCount" to 7L, "weeklyCount" to 0L,
            "weeklyDateKey" to weekKey, "updatedAtMillis" to 900L
        )
        // memberIds [a,b,c], rows [a,b], c synthesized:
        // capacity 1 preserves the GHOST, drops duplicate b
        // (rules duplicate-drop allowance covers that drop
        // on c's materialize/leave write).
        val map = GroupRepository.groupFirestoreMapForTest(
            group(
                listOf(
                    member("a"),
                    member("b"),
                    member(
                        "c", synthesized = true,
                        displayName = "Friend", joinedAtMillis = 0L
                    )
                ),
                extras = listOf(duplicateB, ghost)
            )
        )
        @Suppress("UNCHECKED_CAST")
        val rows = map["members"] as List<Any?>
        assertEquals(3, rows.size)
        assertEquals(ghost, rows[2])
        assertFalse(rows.contains(duplicateB))
    }

    // F3: removedUserIds filter/distinct before take —
    // poison head entries never crowd out valid ones.
    @Test
    fun removedUserIds_filterDistinctBeforeTake() {
        val poisonHead = mutableListOf<Any?>()
        repeat(1_500) { poisonHead.add(42) }
        poisonHead.add(" bob ")
        poisonHead.add("bob")
        poisonHead.add("carol")
        poisonHead.add("a") // member: excluded
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r21b", doc(mapOf("removedUserIds" to poisonHead))
        )!!
        assertEquals(listOf("bob", "carol"), parsed.removedUserIds)
    }

    // F4: float scalars parse to canonical 0/default,
    // aligning with the rules heal arms.
    @Test
    fun floatScalars_parseCanonical() {
        assertNull(GroupRepository.integralLongOrNull(123.5))
        assertNull(GroupRepository.integralLongOrNull(123.0))
        assertEquals(123L, GroupRepository.integralLongOrNull(123L))
        assertEquals(123L, GroupRepository.integralLongOrNull(123))

        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r21b",
            doc(
                mapOf(
                    "createdAtMillis" to 123.5,
                    "targetCount" to 123.5,
                    "weeklyTargetCount" to 999.5,
                    "updatedAtMillis" to 456.5
                )
            )
        )!!
        assertEquals(0L, parsed.createdAtMillis)
        assertEquals(10_000_000L, parsed.targetCount)
        assertNull(parsed.weeklyTargetCount)
        assertEquals(0L, parsed.updatedAtMillis)

        val row = GroupRepository.parseMemberRow(
            mapOf<String, Any?>(
                "userId" to "b",
                "displayName" to "b",
                "todayCount" to 1.5,
                "todayDateKey" to todayKey,
                "lifetimeTotalCount" to 2.5,
                "weeklyCount" to 3.5,
                "weeklyDateKey" to weekKey,
                "updatedAtMillis" to 4.5,
                "joinedAtMillis" to 5.5
            )
        )!!
        assertEquals(0L, row.todayCount)
        assertEquals(0L, row.lifetimeTotalCount)
        assertEquals(0L, row.weeklyCount)
        assertEquals(0L, row.updatedAtMillis)
        assertEquals(0L, row.joinedAtMillis)
    }

    // F5: newer-period forge caps at baseline period truth.
    @Test
    fun forgeHeal_newerPeriodCapsAtBaselinePeriod() {
        val baseline = member(
            lifetime = 1_000L, todayCount = 100L, weekly = 300L,
            updatedAtMillis = 5_000L,
            todayDateKey = "2026-12-14",
            weeklyDateKey = "2026-W50"
        )
        val forged = member(
            lifetime = 1_000L, todayCount = 999L, weekly = 999L,
            updatedAtMillis = 5_000L,
            todayDateKey = todayKey,
            weeklyDateKey = weekKey
        )
        assertEquals(
            Triple(1_000L, 100L, 300L),
            GroupRepository.forgeHealedMemberCounts(forged, baseline)
        )
    }

    // F5: legacy baseline identity never records a forged
    // name/joinedAt; synthesized zero preserves stamps.
    @Test
    fun baselineEncode_legacyIdentityAndSynthesizedStamps() {
        val legacy = member(
            lifetime = 1_000L, updatedAtMillis = 5_000L,
            displayName = "", joinedAtMillis = 0L,
            stamps = emptyList()
        )
        val forged = member(
            lifetime = 1_000L, updatedAtMillis = 5_000L,
            displayName = "Forged", joinedAtMillis = 1L,
            stamps = listOf("evil")
        )
        val parts = GroupRepository.encodeLastSyncedMember(
            forged, 5_001L, legacy
        ).split("|")
        assertEquals("0", parts[6])
        assertEquals("", parts[7])
        assertEquals("", parts[8])

        // Known identity survives an unadvanced forged name.
        val known = member(
            lifetime = 1_000L, updatedAtMillis = 5_000L,
            displayName = "Amina", joinedAtMillis = 2_000L,
            stamps = listOf("stamp-1")
        )
        val parts2 = GroupRepository.encodeLastSyncedMember(
            forged, 5_001L, known
        ).split("|")
        assertEquals("2000", parts2[6])
        assertEquals("stamp-1", parts2[7])
        assertEquals("Amina", parts2[8])

        // Synthesized zero against stamp-only baseline is
        // forged (materialize restores stamps, never drops).
        val stampOnly = member(
            lifetime = 0L, updatedAtMillis = 5_000L,
            displayName = "", joinedAtMillis = 0L,
            stamps = listOf("stamp-1")
        )
        assertTrue(
            GroupRepository.cloudRowForgedVsBaseline(
                member(
                    synthesized = true, updatedAtMillis = 0L,
                    displayName = "Friend", joinedAtMillis = 0L
                ),
                stampOnly
            )
        )
        val parts3 = GroupRepository.encodeLastSyncedMember(
            member(
                synthesized = true, updatedAtMillis = 6_000L,
                displayName = "Friend", joinedAtMillis = 0L
            ),
            6_000L, known
        ).split("|")
        assertEquals("stamp-1", parts3[7])
        assertEquals("Amina", parts3[8])
    }

    // F6: synthesized display caps to known aggregates and
    // joinedAt; the push merge preserves the doc days.
    @Test
    fun sanitize_synthesizedCapsDisplayPushPreservesDoc() {
        val days = mapOf(todayKey to 106L)
        val synthesizedZero = member(
            "b", synthesized = true, displayName = "Friend",
            joinedAtMillis = 0L
        )
        assertTrue(
            sanitizeGroupMemberDays(days, synthesizedZero, today)
                .isEmpty()
        )
        // Known aggregates on a synthesized row cap to them.
        val synthesizedKnown = member(
            "b", lifetime = 50L, todayCount = 50L, weekly = 50L,
            synthesized = true
        )
        assertEquals(
            mapOf(todayKey to 50L),
            sanitizeGroupMemberDays(days, synthesizedKnown, today)
        )
        // Pre-join days drop even within the cap.
        val joined = LocalDate.of(2026, 12, 14)
            .atTime(12, 0)
            .atZone(java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        val withPreJoin = mapOf(
            "2026-12-01" to 40L, todayKey to 10L
        )
        assertEquals(
            mapOf(todayKey to 10L),
            sanitizeGroupMemberDays(
                withPreJoin,
                member(
                    "b", lifetime = 1_000L, todayCount = 10L,
                    weekly = 1_000L, joinedAtMillis = joined
                ),
                today
            )
        )
        // Push merge never wipes the doc for a synthesized
        // row: doc-implied caps preserve the days.
        val pushed = mergeMemberHistoryDaysForPush(
            existingDocDays = days,
            ledgerDays = emptyMap(),
            groupCreatedAtMillis = 0L,
            member = synthesizedZero,
            today = today
        )
        assertEquals(days, pushed)
    }
}
