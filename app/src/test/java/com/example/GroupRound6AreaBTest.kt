package com.example

import com.example.groups.GroupCelebrationStore
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.PendingInviteStore
import com.example.groups.isClipboardDismissalActive
import com.example.groups.sanitizeGroupMemberDays
import com.example.groups.shouldSavePendingInvite
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 6 Area B (groups/invite) regression tests — pure logic
 * seams for the P1/P2/P3 fixes. Rules arms (duplicate
 * remaining memberIds dedupe heal, members[] shorter than
 * memberIds, create exactly one row), cloud transactions,
 * cache/listener handling and worker/UI paths are covered by
 * trace review; these pin the decision logic the client and
 * rules must agree on. Rules deploy is still pending.
 */
class GroupRound6AreaBTest {

    private fun member(
        userId: String,
        lifetime: Long = 0L,
        today: Long = 0L,
        weekly: Long = 0L,
        updatedAtMillis: Long = 1L,
        synthesized: Boolean = false
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = today,
        todayDateKey = "2026-12-15",
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = GroupLogic.currentIsoWeekKey(LocalDate.of(2026, 12, 15)),
        updatedAtMillis = updatedAtMillis,
        statsRowSynthesized = synthesized
    )

    private fun group(
        members: List<GroupMemberProgress>,
        creator: String = members.first().userId,
        owners: List<String> = listOf(creator),
        updatedAtMillis: Long = 100L
    ) = GroupItem(
        id = "grp_test",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = creator,
        ownerUserIds = owners,
        members = members,
        serverTotalCount = null,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis
    )

    private fun memberMap(
        uid: String,
        lifetime: Long,
        updatedAtMillis: Long = 1L,
        overrides: Map<String, Any?> = emptyMap()
    ) = mapOf<String, Any?>(
        "userId" to uid,
        "displayName" to uid,
        "todayCount" to 0L,
        "todayDateKey" to "2026-12-15",
        "lifetimeTotalCount" to lifetime,
        "weeklyCount" to 0L,
        "weeklyDateKey" to "",
        "updatedAtMillis" to updatedAtMillis
    ) + overrides

    private fun doc(
        memberIds: List<Any?>,
        members: List<Any?>,
        overrides: Map<String, Any?> = emptyMap()
    ) = mapOf<String, Any?>(
        "name" to "Halqa",
        "inviteCode" to "ABC234",
        "type" to "main_durood",
        "zikrName" to "",
        "targetCount" to 100_000L,
        "creatorUserId" to "a",
        "ownerUserIds" to listOf("a"),
        "memberIds" to memberIds,
        "members" to members,
        "serverTotalCount" to 0L,
        "createdAtMillis" to 1_700_000_000_000L,
        "updatedAtMillis" to 100L
    ) + overrides

    // P3 URI parse strict: exact host/path/code shape only.
    @Test
    fun uri_strictShapeOnly() {
        val host = InviteLink.HOST
        assertEquals("ABC234", InviteLink.extractCodeFromUri("https://$host/join/ABC234"))
        assertEquals("ABC234", InviteLink.extractCodeFromUri("https://$host/join?code=ABC234"))
        assertEquals("ABC234", InviteLink.extractCodeFromUri("onecrore://join/ABC234"))
        // Extra segment, prefix path, punctuation, wrong length.
        assertNull(InviteLink.extractCodeFromUri("https://$host/join/ABC234/extra"))
        assertNull(InviteLink.extractCodeFromUri("https://$host/joinXYZ/ABC234"))
        assertNull(InviteLink.extractCodeFromUri("https://$host/join/ABC-23"))
        assertNull(InviteLink.extractCodeFromUri("https://$host/join/ABC23"))
        assertNull(InviteLink.extractCodeFromUri("https://$host/join/ABC2345"))
        // Foreign host, auth link, duplicate code params.
        assertNull(InviteLink.extractCodeFromUri("https://example.com/join/ABC234"))
        assertNull(
            InviteLink.extractCodeFromUri(
                "https://$host/__/auth/action?mode=verifyEmail&oobCode=ABC234"
            )
        )
        assertNull(
            InviteLink.extractCodeFromUri("https://$host/join?code=ABC234&code=XYZ789")
        )
        assertNull(InviteLink.extractCodeFromUri("https://$host/join/ABC 234"))
    }

    // P3 pending invite save account: bound code is never
    // clobbered by another account or a signed-out tap.
    @Test
    fun pendingInviteSave_boundAccountProtected() {
        val now = 1_700_000_000_000L
        assertFalse(
            shouldSavePendingInvite("ABC234", now - 1_000L, "userA", "userB", now)
        )
        assertFalse(
            shouldSavePendingInvite("ABC234", now - 1_000L, "userA", "", now)
        )
        assertTrue(
            shouldSavePendingInvite("ABC234", now - 1_000L, "userA", "userA", now)
        )
        assertTrue(
            shouldSavePendingInvite("ABC234", now - 1_000L, "", "userB", now)
        )
        // Expired stored code may be replaced by anyone.
        assertTrue(
            shouldSavePendingInvite(
                "ABC234",
                now - PendingInviteStore.PENDING_INVITE_TTL_MILLIS - 1L,
                "userA",
                "userB",
                now
            )
        )
        assertTrue(shouldSavePendingInvite(null, 0L, "", "userB", now))
    }

    // P3 clipboard per user + expiry.
    @Test
    fun clipboardDismissal_perUserAndExpiring() {
        val now = 1_700_000_000_000L
        val entries = setOf("ABC234|userA|${now - 1_000L}")
        assertTrue(isClipboardDismissalActive(entries, "ABC234", "userA", now))
        assertFalse(isClipboardDismissalActive(entries, "ABC234", "userB", now))
        assertFalse(isClipboardDismissalActive(entries, "XYZ789", "userA", now))
        val expired = setOf(
            "ABC234|userA|${now - PendingInviteStore.PENDING_INVITE_TTL_MILLIS - 1L}"
        )
        assertFalse(isClipboardDismissalActive(expired, "ABC234", "userA", now))
        val future = setOf("ABC234|userA|${now + 60_000L}")
        assertFalse(isClipboardDismissalActive(future, "ABC234", "userA", now))
    }

    // Round 21 F6: synthesized row display caps to its
    // known aggregates (zero here) — unconfirmed history
    // never displays/ranks; the doc itself is preserved
    // by the push merge (see Round 21 tests).
    @Test
    fun sanitize_synthesizedRowKeepsHistoryDays() {
        val days = mapOf("2026-12-14" to 500L, "2026-12-15" to 300L)
        val synthesized = member("b", synthesized = true)
        assertTrue(
            sanitizeGroupMemberDays(days, synthesized, LocalDate.of(2026, 12, 15))
                .values.sum() == 0L
        )
        val realZero = member("b")
        assertTrue(
            sanitizeGroupMemberDays(days, realZero, LocalDate.of(2026, 12, 15))
                .values.sum() == 0L
        )
    }

    // P1 never write a synthesized zero row; the uid stays in
    // memberIds and a synthesized row with counts is written.
    @Test
    fun firestoreMap_omitsSynthesizedZeroRowOnly() {
        val g = group(
            listOf(
                member("a", lifetime = 100L),
                member("b", synthesized = true),
                member("c", lifetime = 50L, synthesized = true)
            )
        )
        val map = GroupRepository.groupFirestoreMapForTest(g)
        @Suppress("UNCHECKED_CAST")
        val memberIds = map["memberIds"] as List<String>
        @Suppress("UNCHECKED_CAST")
        val rows = map["members"] as List<Map<String, Any?>>
        assertEquals(listOf("a", "b", "c"), memberIds)
        assertEquals(listOf("a", "c"), rows.map { it["userId"] })
    }

    // P1 pending-create upload shape: creator only, one row,
    // sole owner — even from a multi-member local copy.
    @Test
    fun createUpload_creatorOnlyShape() {
        val g = group(
            listOf(
                member("a", lifetime = 100L),
                member("b", lifetime = 50L),
                member("c", synthesized = true)
            ),
            owners = listOf("a", "b")
        )
        val upload = GroupRepository.createUploadGroup(g)
        assertEquals(listOf("a"), upload.members.map { it.userId })
        assertEquals(listOf("a"), upload.ownerUserIds)
        assertEquals("a", upload.creatorUserId)
        assertEquals(100L, upload.serverTotalCount)
        assertFalse(upload.members.single().statsRowSynthesized)
    }

    // P2 parse bounds + owners filter first: ghost owners at
    // the head cannot crowd out the real owner; counts,
    // timestamps and date keys are bounded.
    @Test
    fun parse_ownersFilteredBeforeCapAndBoundsApplied() {
        val future = System.currentTimeMillis() + 86_400_000L
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_test",
            doc(
                memberIds = listOf("a", "b"),
                members = listOf(
                    memberMap(
                        "a",
                        lifetime = Long.MAX_VALUE,
                        updatedAtMillis = future,
                        overrides = mapOf(
                            "todayCount" to Long.MAX_VALUE,
                            "todayDateKey" to "2026-13-40",
                            "weeklyDateKey" to "not-a-date"
                        )
                    ),
                    memberMap("b", lifetime = 10L)
                ),
                overrides = mapOf(
                    "ownerUserIds" to listOf("g1", "g2", "g3", "g4", "g5", "b"),
                    "updatedAtMillis" to future
                )
            )
        )!!
        assertEquals(listOf("b"), parsed.ownerUserIds)
        assertEquals(1_000_000_000_000L, parsed.members[0].lifetimeTotalCount)
        assertEquals(100_000_000L, parsed.members[0].todayCount)
        assertEquals("", parsed.members[0].todayDateKey)
        assertEquals("", parsed.members[0].weeklyDateKey)
        assertTrue(parsed.members[0].updatedAtMillis <= System.currentTimeMillis() + 300_000L)
        assertTrue(parsed.updatedAtMillis <= System.currentTimeMillis() + 300_000L)
    }

    // P2 invite malformed: non-string / invalid groupId is
    // definitively unusable, never a throw.
    @Test
    fun inviteGroupId_malformedIsNull() {
        assertEquals(
            "grp_1",
            GroupRepository.inviteGroupIdFromDoc(mapOf("groupId" to "grp_1"))
        )
        assertNull(GroupRepository.inviteGroupIdFromDoc(mapOf("groupId" to 42L)))
        assertNull(GroupRepository.inviteGroupIdFromDoc(mapOf("groupId" to "")))
        assertNull(GroupRepository.inviteGroupIdFromDoc(mapOf("groupId" to "a/b")))
        assertNull(GroupRepository.inviteGroupIdFromDoc(null))
        assertNull(GroupRepository.inviteGroupIdFromDoc(emptyMap()))
    }

    // P2 remote merge any-dirty preserve + synthesized zero
    // never beats a real row.
    @Test
    fun merge_anyDirtyRowPreservedAndSynthesizedZeroLoses() {
        val local = group(
            listOf(
                member("a", lifetime = 100L, updatedAtMillis = 10L),
                member("b", lifetime = 900L, updatedAtMillis = 10L)
            )
        )
        val remote = group(
            listOf(
                member("a", lifetime = 100L, updatedAtMillis = 20L),
                member("b", synthesized = true, updatedAtMillis = 20L)
            ),
            updatedAtMillis = 200L
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote, dirtyUserIds = setOf("b")
        )
        assertEquals(
            900L,
            merged.members.first { it.userId == "b" }.lifetimeTotalCount
        )
        // Even without the dirty flag, the synthesized zero
        // remote row must not erase the real local row.
        val mergedNoDirty = GroupRepository.mergeRemoteAndLocalGroup(local, remote)
        assertEquals(
            900L,
            mergedNoDirty.members.first { it.userId == "b" }.lifetimeTotalCount
        )
    }

    // P3 outcome empty guard: an empty outcome never replaces
    // the local copy.
    @Test
    fun outcomeMerge_emptyOutcomeKeepsLocal() {
        val local = group(listOf(member("a", lifetime = 100L)))
        val emptyOutcome = group(listOf(member("a", lifetime = 100L)))
            .copy(members = emptyList(), ownerUserIds = emptyList())
        val merged = GroupRepository.mergeOutcomeGroup(local, emptyOutcome)
        assertEquals(listOf("a"), merged.members.map { it.userId })
        // No local copy: the outcome stands as-is.
        val noLocal = GroupRepository.mergeOutcomeGroup(null, emptyOutcome)
        assertTrue(noLocal.members.isEmpty())
    }

    // P3 celebration seen-id cap.
    @Test
    fun celebration_seenIdsCappedKeepingNewest() {
        val ids = (1..600).map { "id-$it" }.toSet()
        val pruned = GroupCelebrationStore.pruneSeenIds(ids, "id-600")
        assertEquals(GroupCelebrationStore.MAX_SEEN_CELEBRATION_IDS, pruned.size)
        assertTrue("id-600" in pruned)
        val small = setOf("a", "b")
        assertEquals(small, GroupCelebrationStore.pruneSeenIds(small, "b"))
    }

    // P2 date-key validation seam (ledger/backup bounds).
    @Test
    fun dateKey_validation() {
        assertTrue(GroupRepository.isValidGroupDateKey("2026-12-15"))
        assertFalse(GroupRepository.isValidGroupDateKey("2026-13-01"))
        assertFalse(GroupRepository.isValidGroupDateKey("2026-02-30"))
        assertFalse(GroupRepository.isValidGroupDateKey("15-12-2026"))
        assertFalse(GroupRepository.isValidGroupDateKey(""))
    }
}
