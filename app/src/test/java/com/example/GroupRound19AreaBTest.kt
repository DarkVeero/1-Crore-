package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 19 Area B regression tests. Rules-side forge /
 * heal cases are pinned in firestore.test.js; the
 * transaction paths (publish exact-code collision,
 * removed-member adopt block, stats restore/materialize
 * writes, celebration commit) are trace-reviewed and
 * their pure decisions pinned here. Written, not run
 * (per task instruction).
 */
class GroupRound19AreaBTest {

    private val todayKey: String = LocalDate.of(2026, 12, 15).toString()
    private val weekKey: String =
        GroupLogic.currentIsoWeekKey(LocalDate.of(2026, 12, 15))

    private fun member(
        userId: String = "a",
        lifetime: Long = 0L,
        todayCount: Long = 0L,
        weekly: Long = 0L,
        updatedAtMillis: Long = 1_000L,
        synthesized: Boolean = false,
        displayName: String = userId
    ) = GroupMemberProgress(
        userId = userId,
        displayName = displayName,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weekKey,
        updatedAtMillis = updatedAtMillis,
        joinedAtMillis = 500L,
        statsRowSynthesized = synthesized
    )

    // P2-3: normalize-valid is not exact. abc234 / ABC-234
    // must never be adopted or shared as ABC234.
    @Test
    fun exactInviteCode_onlyStoredShape() {
        assertTrue(InviteLink.isExactInviteCode("ABC234"))
        assertTrue(InviteLink.isExactInviteCode("ZZZ999"))
        assertFalse(InviteLink.isExactInviteCode("abc234"))
        assertFalse(InviteLink.isExactInviteCode("ABC-234"))
        assertFalse(InviteLink.isExactInviteCode(" ABC234 "))
        assertFalse(InviteLink.isExactInviteCode("ABC23"))
        assertFalse(InviteLink.isExactInviteCode("ABC2345"))
        assertFalse(InviteLink.isExactInviteCode(null))
        // The old normalize-then-check accepted all of these.
        assertTrue(InviteLink.isValidInviteCode("abc234"))
    }

    // P2-2 + P2-3: adopt needs proven CLOUD membership and
    // an exact stored code; a dead stored code routes to
    // owner regeneration / non-owner block.
    @Test
    fun legacyCodeHeal_cloudMemberAndExactCodeOnly() {
        fun decide(
            actorIsCloudMember: Boolean = true,
            cloudCodeValid: Boolean = true,
            actorIsCloudOwner: Boolean = false
        ) = GroupRepository.legacyInviteCodeHealDecision(
            localCodeValid = false,
            actorIsCloudMember = actorIsCloudMember,
            actorIsLocalOwner = false,
            cloudExists = true,
            cloudCodeValid = cloudCodeValid,
            actorIsCloudOwner = actorIsCloudOwner,
            hasPendingCreate = false,
            soleCreatorMember = false
        )
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.AdoptCloudCode,
            decide()
        )
        // Removed member: stale local copy, not in the cloud
        // memberIds — never mirrors the regenerated code.
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.BlockedNonOwner,
            decide(actorIsCloudMember = false)
        )
        // Dead stored code (abc234/ABC-234): owner
        // regenerates, non-owner blocked even as a member.
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision
                .RegenerateCloudCode,
            decide(cloudCodeValid = false, actorIsCloudOwner = true)
        )
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.BlockedNonOwner,
            decide(cloudCodeValid = false)
        )
    }

    // P3-1: mirrored-code stamp bounded to now+5min.
    @Test
    fun boundedMirrorStamp_futureCloudStampClamped() {
        val now = 1_700_000_000_000L
        assertEquals(
            now + 5 * 60_000L,
            GroupRepository.boundedMirrorStampMillis(
                localUpdatedAtMillis = 1_000L,
                stampAtLeastMillis = now + 86_400_000L,
                nowMillis = now
            )
        )
        assertEquals(
            now + 5 * 60_000L,
            GroupRepository.boundedMirrorStampMillis(
                localUpdatedAtMillis = now + 86_400_000L,
                stampAtLeastMillis = 1_000L,
                nowMillis = now
            )
        )
        assertEquals(
            2_000L,
            GroupRepository.boundedMirrorStampMillis(
                localUpdatedAtMillis = 1_000L,
                stampAtLeastMillis = 2_000L,
                nowMillis = now
            )
        )
    }

    // P2-1 self-heal: regression below baseline without a
    // stamp advance is a forge; a stamp-advanced reduction
    // (another device) and an advance are not.
    @Test
    fun cloudRowRegressed_forgeVsLegitReduction() {
        val baseline = member(
            lifetime = 1_000L, todayCount = 100L, weekly = 300L,
            updatedAtMillis = 5_000L
        )
        // Deflated, stamp untouched: forge.
        assertTrue(
            GroupRepository.cloudRowRegressedVsBaseline(
                baseline.copy(lifetimeTotalCount = 10L), baseline
            )
        )
        // Row deleted: synthesized zero, stamp 0.
        assertTrue(
            GroupRepository.cloudRowRegressedVsBaseline(
                member(synthesized = true, updatedAtMillis = 0L),
                baseline
            )
        )
        // Today-only deflation, same day key.
        assertTrue(
            GroupRepository.cloudRowRegressedVsBaseline(
                baseline.copy(todayCount = 1L), baseline
            )
        )
        // Another device's manual reduction stamps forward.
        assertFalse(
            GroupRepository.cloudRowRegressedVsBaseline(
                baseline.copy(
                    lifetimeTotalCount = 900L,
                    updatedAtMillis = 6_000L
                ),
                baseline
            )
        )
        // Advance / identical / no baseline: not regression.
        assertFalse(
            GroupRepository.cloudRowRegressedVsBaseline(
                baseline.copy(lifetimeTotalCount = 1_100L), baseline
            )
        )
        assertFalse(
            GroupRepository.cloudRowRegressedVsBaseline(
                baseline, baseline
            )
        )
        assertFalse(
            GroupRepository.cloudRowRegressedVsBaseline(baseline, null)
        )
    }

    // P2-1 restore values: newer local intent wins; an
    // adopted-forged local row restores to baseline truth.
    @Test
    fun forgeHealedCounts_localIntentVsBaselineTruth() {
        val baseline = member(
            lifetime = 1_000L, todayCount = 100L, weekly = 300L,
            updatedAtMillis = 5_000L
        )
        // Taps since baseline (newer local): local absolute.
        assertEquals(
            Triple(1_050L, 150L, 350L),
            GroupRepository.forgeHealedMemberCounts(
                member(
                    lifetime = 1_050L, todayCount = 150L,
                    weekly = 350L, updatedAtMillis = 6_000L
                ),
                baseline
            )
        )
        // Manual reduction on this phone (newer local).
        assertEquals(
            Triple(900L, 0L, 200L),
            GroupRepository.forgeHealedMemberCounts(
                member(
                    lifetime = 900L, todayCount = 0L,
                    weekly = 200L, updatedAtMillis = 6_000L
                ),
                baseline
            )
        )
        // Local adopted the forged row (stamp not newer):
        // restore at least the baseline truth.
        assertEquals(
            Triple(1_000L, 100L, 300L),
            GroupRepository.forgeHealedMemberCounts(
                member(
                    lifetime = 10L, todayCount = 1L, weekly = 3L,
                    updatedAtMillis = 5_000L
                ),
                baseline
            )
        )
    }

    // P3-3: synthesized base row materializes at zero
    // delta; a real identical row still skips; a regressed
    // row always writes the restore.
    @Test
    fun statsPushNoDelta_synthesizedAndRegressedWrite() {
        val local = member(displayName = "Friend")
        val synthesized = member(
            displayName = "Friend", synthesized = true,
            updatedAtMillis = 0L
        )
        assertFalse(
            GroupRepository.statsPushNoDelta(
                synthesized, local, 0L, 0L, 0L,
                cloudRowRegressed = false
            )
        )
        val real = member(displayName = "Friend")
        assertTrue(
            GroupRepository.statsPushNoDelta(
                real, local, 0L, 0L, 0L,
                cloudRowRegressed = false
            )
        )
        assertFalse(
            GroupRepository.statsPushNoDelta(
                real, local, 0L, 0L, 0L,
                cloudRowRegressed = true
            )
        )
        // A real delta is never no-delta.
        assertFalse(
            GroupRepository.statsPushNoDelta(
                real, local.copy(lifetimeTotalCount = 5L),
                5L, 0L, 0L, cloudRowRegressed = false
            )
        )
    }

    // P3-2: the writer never emits padded name/zikr/
    // displayName (rules store trimmed).
    @Test
    fun firestoreMap_trimsNameZikrDisplayName() {
        val group = GroupItem(
            id = "grp_r19b",
            name = "  Halqa  ",
            inviteCode = "ABC234",
            type = GroupType.CUSTOM_ZIKR,
            zikrName = "  Ya Allah ",
            creatorUserId = "a",
            ownerUserIds = listOf("a"),
            members = listOf(member(displayName = "  Amina ")),
            createdAtMillis = 1_000L,
            updatedAtMillis = 1_000L
        )
        val map = GroupRepository.groupFirestoreMapForTest(group)
        assertEquals("Halqa", map["name"])
        assertEquals("Ya Allah", map["zikrName"])
        @Suppress("UNCHECKED_CAST")
        val rows = map["members"] as List<Map<String, Any?>>
        assertEquals("Amina", rows.single()["displayName"])
    }
}
