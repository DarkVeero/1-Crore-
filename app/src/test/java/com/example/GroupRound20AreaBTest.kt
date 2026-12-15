package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 20 Area B regression tests. Rules-side revocation /
 * poison-row / heal cases are pinned in firestore.test.js;
 * the transaction paths (join removed check, owner-remove
 * revocation write, clear-removed, stats forge restore,
 * mirror confirm gate) are trace-reviewed and their pure
 * decisions pinned here. Written, not run (per task
 * instruction).
 */
class GroupRound20AreaBTest {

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
        displayName: String = userId,
        joinedAtMillis: Long = 500L,
        stamps: List<String> = emptyList()
    ) = GroupMemberProgress(
        userId = userId,
        displayName = displayName,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weekKey,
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
        id = "grp_r20b",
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

    // P1: removed list rides the write only when non-empty,
    // deduped, members excluded; legacy parse = empty.
    @Test
    fun removedUserIds_writeAndParse() {
        val withRemoved = GroupRepository.groupFirestoreMapForTest(
            group(
                listOf(member("a"), member("b")),
                removed = listOf("c", "c", "a")
            )
        )
        assertEquals(listOf("c"), withRemoved["removedUserIds"])
        val without = GroupRepository.groupFirestoreMapForTest(
            group(listOf(member("a")))
        )
        assertFalse(without.containsKey("removedUserIds"))

        val doc = mapOf<String, Any?>(
            "id" to "grp_r20b",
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
            "removedUserIds" to listOf("c", "b", "bad|id", 42),
            "serverTotalCount" to 0L,
            "createdAtMillis" to 1_000L,
            "updatedAtMillis" to 1_000L
        )
        val parsed = GroupRepository
            .parseFirestoreGroupDocForTest("grp_r20b", doc)!!
        // Member "b" and corrupt entries drop.
        assertEquals(listOf("c"), parsed.removedUserIds)
        val legacy = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r20b", doc - "removedUserIds"
        )!!
        assertEquals(emptyList<String>(), legacy.removedUserIds)
    }

    // P2: another member's poison row rides VERBATIM; the
    // actor's changed row is canonical; extras ride within
    // capacity.
    @Test
    fun poisonRow_preservedVerbatim() {
        val poison = mapOf<String, Any?>(
            "userId" to "b",
            "displayName" to "😀".repeat(100),
            "todayCount" to 5L,
            "todayDateKey" to "2026-99-99",
            "lifetimeTotalCount" to 500L,
            "weeklyCount" to 5L,
            "weeklyDateKey" to "2026-W99",
            "updatedAtMillis" to System.currentTimeMillis() + 600_000L,
            "joinedAtMillis" to 500L,
            "statsPushStamps" to listOf(" forged ", 42, "x".repeat(100))
        )
        val parsedB = GroupRepository.parseMemberRow(poison)!!
        // Parse canonicalizes for display...
        assertEquals("", parsedB.todayDateKey)
        assertEquals("", parsedB.weeklyDateKey)
        assertTrue(
            GroupRepository.memberRowUnchangedFromRaw(parsedB)
        )
        // ...but the write re-emits the raw row untouched.
        val ghost = mapOf<String, Any?>(
            "userId" to "ghost", "lifetimeTotalCount" to 42L
        )
        val map = GroupRepository.groupFirestoreMapForTest(
            group(
                listOf(
                    member("a", lifetime = 10L),
                    parsedB,
                    member(
                        "c", synthesized = true,
                        displayName = "Friend", joinedAtMillis = 0L
                    )
                ),
                extras = listOf(ghost, 123)
            )
        )
        @Suppress("UNCHECKED_CAST")
        val rows = map["members"] as List<Any?>
        // a canonical + b verbatim + 1 extra (capacity = the
        // omitted synthesized slot); second extra dropped.
        assertEquals(3, rows.size)
        assertEquals(poison, rows[1])
        assertEquals(ghost, rows[2])

        // Actor row changed since parse: canonical, not raw.
        val changedB = parsedB.copy(lifetimeTotalCount = 600L)
        assertFalse(
            GroupRepository.memberRowUnchangedFromRaw(changedB)
        )
        val map2 = GroupRepository.groupFirestoreMapForTest(
            group(listOf(member("a"), changedB))
        )
        @Suppress("UNCHECKED_CAST")
        val rows2 = map2["members"] as List<Map<String, Any?>>
        assertEquals(600L, rows2[1]["lifetimeTotalCount"])
        assertEquals("", rows2[1]["todayDateKey"])
    }

    // P2: forge in either direction + joinedAt/stamps/name,
    // only without a stamp advance.
    @Test
    fun cloudRowForged_inflationJoinedAtStampsName() {
        val baseline = member(
            lifetime = 1_000L, todayCount = 100L, weekly = 300L,
            updatedAtMillis = 5_000L, displayName = "Amina",
            joinedAtMillis = 2_000L, stamps = listOf("stamp-1")
        )
        fun forged(row: GroupMemberProgress) =
            GroupRepository.cloudRowForgedVsBaseline(row, baseline)
        assertFalse(forged(baseline))
        // Inflation, stamp untouched.
        assertTrue(forged(baseline.copy(lifetimeTotalCount = 9_999L)))
        assertTrue(forged(baseline.copy(todayCount = 999L)))
        // Deflation (Round 19 case still covered).
        assertTrue(forged(baseline.copy(lifetimeTotalCount = 10L)))
        // Backdated / erased joinedAt.
        assertTrue(forged(baseline.copy(joinedAtMillis = 1L)))
        assertTrue(forged(baseline.copy(joinedAtMillis = 0L)))
        // Forged / dropped stamps, forged name.
        assertTrue(
            forged(baseline.copy(statsPushStamps = listOf("evil")))
        )
        assertTrue(forged(baseline.copy(statsPushStamps = emptyList())))
        assertTrue(forged(baseline.copy(displayName = "Forged")))
        // Stamp-advanced: another device's legit write.
        assertFalse(
            forged(
                baseline.copy(
                    lifetimeTotalCount = 1_100L,
                    updatedAtMillis = 6_000L,
                    statsPushStamps = listOf("stamp-1", "stamp-2")
                )
            )
        )
        // Deleted row (synthesized zero) against a baseline.
        assertTrue(
            forged(
                member(
                    synthesized = true, updatedAtMillis = 0L,
                    displayName = "Friend", joinedAtMillis = 0L
                )
            )
        )
        assertFalse(
            GroupRepository.cloudRowForgedVsBaseline(baseline, null)
        )
    }

    // P2: heal restores baseline EXACT (inflation adopted
    // locally does not persist via max).
    @Test
    fun forgeHealed_baselineExactNotMax() {
        val baseline = member(
            lifetime = 1_000L, todayCount = 100L, weekly = 300L,
            updatedAtMillis = 5_000L
        )
        assertEquals(
            Triple(1_000L, 100L, 300L),
            GroupRepository.forgeHealedMemberCounts(
                member(
                    lifetime = 9_999L, todayCount = 999L,
                    weekly = 999L, updatedAtMillis = 5_000L
                ),
                baseline
            )
        )
        // Newer local intent still wins outright.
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
    }

    // P2: baseline encode preserves joinedAt/stamps/name
    // when the stamp has not advanced.
    @Test
    fun baselineEncode_preservesKnownIdentity() {
        val existing = member(
            lifetime = 1_000L, updatedAtMillis = 5_000L,
            displayName = "Amina", joinedAtMillis = 2_000L,
            stamps = listOf("stamp-1")
        )
        val forgedAdvance = member(
            lifetime = 9_999L, updatedAtMillis = 5_000L,
            displayName = "Friend", joinedAtMillis = 1L,
            stamps = listOf("evil")
        )
        val encoded = GroupRepository.encodeLastSyncedMember(
            forgedAdvance, 5_001L, existing
        )
        val parts = encoded.split("|")
        assertEquals("2000", parts[6])
        assertEquals("stamp-1", parts[7])
        assertEquals("Amina", parts[8])
        // Stamp-advanced row carries its own values.
        val legit = forgedAdvance.copy(
            updatedAtMillis = 6_000L, displayName = "Amina Tariq",
            joinedAtMillis = 3_000L,
            statsPushStamps = listOf("stamp-1", "stamp-2")
        )
        val parts2 = GroupRepository.encodeLastSyncedMember(
            legit, 6_000L, existing
        ).split("|")
        assertEquals("3000", parts2[6])
        assertEquals("stamp-1,stamp-2", parts2[7])
        assertEquals("Amina Tariq", parts2[8])
    }

    // P3: synthesized Friend/zero materialize skip + mirror
    // confirm gate.
    @Test
    fun synthesizedZero_noMaterializeNoConfirm() {
        val synthesized = member(
            synthesized = true, updatedAtMillis = 0L,
            displayName = "Friend", joinedAtMillis = 0L
        )
        assertTrue(
            GroupRepository.synthesizedMaterializeSkipped(
                synthesized, synthesized, hasBaseline = false
            )
        )
        // Known name / baseline / counts materialize normally.
        assertFalse(
            GroupRepository.synthesizedMaterializeSkipped(
                synthesized,
                synthesized.copy(displayName = "Amina"),
                hasBaseline = false
            )
        )
        assertFalse(
            GroupRepository.synthesizedMaterializeSkipped(
                synthesized, synthesized, hasBaseline = true
            )
        )
        assertFalse(
            GroupRepository.synthesizedMaterializeSkipped(
                synthesized,
                synthesized.copy(lifetimeTotalCount = 5L),
                hasBaseline = false
            )
        )
        // Mirror never confirms zero aggregates over real
        // history days without a baseline.
        val zeroRow = member(displayName = "Friend", joinedAtMillis = 0L)
        assertFalse(
            GroupRepository.historyAggregatesConfirmable(
                zeroRow, docTotal = 106L, hasBaseline = false
            )
        )
        assertTrue(
            GroupRepository.historyAggregatesConfirmable(
                zeroRow, docTotal = 106L, hasBaseline = true
            )
        )
        assertFalse(
            GroupRepository.historyAggregatesConfirmable(
                synthesized, docTotal = 106L, hasBaseline = true
            )
        )
        assertTrue(
            GroupRepository.historyAggregatesConfirmable(
                member(lifetime = 500L), docTotal = 106L,
                hasBaseline = false
            )
        )
    }

    // P3: merged synthesized winner inherits known
    // name/joinedAt; corrupt group name parses to fallback.
    @Test
    fun synthesizedWinner_inheritsIdentityAndCorruptName() {
        val local = member(
            synthesized = true, updatedAtMillis = 0L,
            displayName = "Amina", joinedAtMillis = 2_000L
        )
        val remoteSynth = member(
            synthesized = true, updatedAtMillis = 0L,
            displayName = "Friend", joinedAtMillis = 0L
        )
        val merged = GroupRepository.resolveMergedMemberRow(
            local, remoteSynth, preserveLocal = false
        )
        assertEquals("Amina", merged.displayName)
        assertEquals(2_000L, merged.joinedAtMillis)

        val doc = mapOf<String, Any?>(
            "id" to "grp_r20b",
            "name" to "   ",
            "inviteCode" to "ABC234",
            "type" to "main_durood",
            "zikrName" to "",
            "targetCount" to 10_000_000L,
            "creatorUserId" to "a",
            "ownerUserIds" to listOf("a"),
            "memberIds" to listOf("a"),
            "members" to listOf(
                GroupRepository.canonicalMemberRowMap(member("a"))
            ),
            "serverTotalCount" to 0L,
            "createdAtMillis" to "corrupt",
            "updatedAtMillis" to 1_000L
        )
        val parsed = GroupRepository
            .parseFirestoreGroupDocForTest("grp_r20b", doc)!!
        assertEquals("1 Crore Group", parsed.name)
        assertEquals(0L, parsed.createdAtMillis)
        // A doc id mismatch in the stored id field is
        // ignored — the doc id is the identity.
        val mismatched = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r20b", doc + ("id" to "grp_other") + ("name" to "Halqa")
        )!!
        assertEquals("grp_r20b", mismatched.id)
        assertNull(
            GroupRepository.parseFirestoreGroupDocForTest(
                "grp_r20b", doc + ("inviteCode" to "bad")
            )
        )
    }

    // P3: canonical name trims after truncation (no
    // trailing-space denial on the actor row).
    @Test
    fun canonicalName_noTrailingSpace() {
        val raw = "a".repeat(79) + " " + "b".repeat(20)
        val canonical = GroupRepository.canonicalGroupName(raw, "Friend")
        assertEquals("a".repeat(79), canonical)
        assertEquals(
            "Friend",
            GroupRepository.canonicalGroupName("   ", "Friend")
        )
    }
}
