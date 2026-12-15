package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.floating.FloatingCounterManager
import com.example.groups.CORRUPT_BOUND_SENTINEL
import com.example.groups.CORRUPT_OWNER_SENTINEL
import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.PendingInvitePeekDecision
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.groups.ShareInviteOutcome
import com.example.groups.boundedPendingActorUid
import com.example.groups.boundedPendingBoundUid
import com.example.groups.boundedStoredUidOrNull
import com.example.groups.pendingInvitePeekDecision
import com.example.groups.shouldClearPendingInviteForAccount
import com.example.groups.shouldSavePendingInvite
import com.example.ui.screens.extractCopyableInviteLink
import com.example.ui.screens.inviteLinkChipLabel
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
 * Round 46 Area B regression tests.
 * F1) Sentinel alias: " corrupt-bound" /
 *     " corrupt-owner" trimmed into actor-matchable
 *     uids. Sentinels are NUL-prefixed now; actor /
 *     stored judges reject NUL, bound / owner judges
 *     preserve it, old padded sentinel entries
 *     migrate, exact corrupt-* uids stay real.
 * F2) Separator pending encodings: mark* writers
 *     judged blank only, so a '|' segment stored an
 *     extra-segment entry the malformed prune
 *     deleted (owed op lost), pendingValueKey
 *     collided ("a|b"+"c" == "a"+"b|c"), and an
 *     owner-intent uid with ',' / '>' encoded into
 *     different owners or corrupt. Write judges
 *     refuse non-id segments, store nothing; audit:
 *     value aux, backoff op keys, deleted marker,
 *     prefix sweeps, period value, last-synced key.
 * F3) Floating blank/mega group id: start/arm
 *     persisted it unbounded (blank tap fell to the
 *     MAIN ledger, mega restore stopped the pill).
 *     boundedFloatingGroupIdOrNull judges start/arm.
 * F4) Share name fake link: "Join https://…/join/
 *     FAKE12" / "Invite Code: FAKE12" survived the
 *     one-line sanitize and WhatsApp linkified it.
 *     sanitizeShareGroupName strips invite-URL +
 *     Invite Code label patterns; legit names stay.
 * Khas) Copy = POORA link, proven-published exact
 *     code only, chip "Invite link · CODE".
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound46AreaBTest {

    private lateinit var context: Context
    private val now: Long = 1_800_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        resetPrefs()
    }

    @After
    fun tearDown() {
        resetPrefs()
    }

    private fun prefs() = context.getSharedPreferences(
        "pending_invite", Context.MODE_PRIVATE
    )

    private fun groupPrefs() = context.getSharedPreferences(
        "one_crore_groups_store_prefs", Context.MODE_PRIVATE
    )

    private fun resetPrefs() {
        prefs().edit().clear().commit()
        groupPrefs().edit().clear().commit()
        context.getSharedPreferences(
            "one_crore_floating_counter_prefs",
            Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

    private fun group(
        id: String = "grp_r46b",
        name: String = "Halqa",
        inviteCode: String = "ABC234"
    ) = GroupItem(
        id = id,
        name = name,
        inviteCode = inviteCode,
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = emptyList(),
        serverTotalCount = 5L,
        createdAtMillis = 0L,
        updatedAtMillis = 100L,
        weeklyTargetCount = 500L
    )

    // ---- F1 sentinel judges ----

    @Test
    fun f1_sentinelJudges_rejectPreserveMigrate() {
        // Corrupt/mega bound reads the NUL sentinel.
        assertEquals(
            CORRUPT_BOUND_SENTINEL,
            boundedPendingBoundUid("u".repeat(5_000))
        )
        // Old padded sentinel migrates; new form kept.
        assertEquals(
            CORRUPT_BOUND_SENTINEL,
            boundedPendingBoundUid(" corrupt-bound")
        )
        assertEquals(
            CORRUPT_BOUND_SENTINEL,
            boundedPendingBoundUid(CORRUPT_BOUND_SENTINEL)
        )
        assertEquals(
            CORRUPT_BOUND_SENTINEL,
            boundedPendingBoundUid("a\u0000b")
        )
        // Exact corrupt-bound is a real uid; padded
        // real uids trim as before.
        assertEquals(
            "corrupt-bound",
            boundedPendingBoundUid("corrupt-bound")
        )
        assertEquals(
            "userA", boundedPendingBoundUid(" userA ")
        )
        assertEquals("", boundedPendingBoundUid("  "))
        // Actor judge rejects NUL, keeps the name.
        assertEquals(
            "",
            boundedPendingActorUid(CORRUPT_BOUND_SENTINEL)
        )
        assertEquals(
            "", boundedPendingActorUid("a\u0000b")
        )
        assertEquals(
            "corrupt-bound",
            boundedPendingActorUid(" corrupt-bound ")
        )
        // Stored judge rejects a NUL span.
        assertNull(boundedStoredUidOrNull(CORRUPT_OWNER_SENTINEL))
        assertNull(boundedStoredUidOrNull("a\u0000b"))
        assertEquals(
            "corrupt-owner",
            boundedStoredUidOrNull("corrupt-owner")
        )
    }

    @Test
    fun f1_actorCorruptBound_cannotPeekClaimClearSave() {
        // Sentinel-bound (mega / old padded / NUL):
        // actor corrupt-bound stays hidden out.
        for (bound in listOf(
            "u".repeat(5_000),
            " corrupt-bound",
            CORRUPT_BOUND_SENTINEL
        )) {
            assertEquals(
                PendingInvitePeekDecision.KEEP_HIDDEN,
                pendingInvitePeekDecision(
                    now, bound, "corrupt-bound", now + 1
                )
            )
            assertFalse(
                shouldClearPendingInviteForAccount(
                    "ABC234", "ABC234", bound, "corrupt-bound"
                )
            )
            assertFalse(
                shouldSavePendingInvite(
                    "ABC234", now, bound, "corrupt-bound",
                    now + 1
                )
            )
        }
        // The sentinel itself as actor claims nothing.
        assertEquals(
            PendingInvitePeekDecision.KEEP_HIDDEN,
            pendingInvitePeekDecision(
                now, CORRUPT_BOUND_SENTINEL,
                CORRUPT_BOUND_SENTINEL, now + 1
            )
        )
        // A REAL corrupt-bound binding is its owner's.
        assertEquals(
            PendingInvitePeekDecision.RETURN,
            pendingInvitePeekDecision(
                now, "corrupt-bound", "corrupt-bound",
                now + 1
            )
        )
        assertTrue(
            shouldClearPendingInviteForAccount(
                "ABC234", "ABC234",
                "corrupt-bound", "corrupt-bound"
            )
        )
        assertEquals(
            PendingInvitePeekDecision.CLAIM_AND_RETURN,
            pendingInvitePeekDecision(
                now, "", "corrupt-bound", now + 1
            )
        )
    }

    @Test
    fun f1_pendingSlot_oldSentinelHiddenUntilExpiry() {
        prefs().edit()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now)
            .putString(
                "pending_bound_user_id", " corrupt-bound"
            )
            .commit()
        assertNull(
            PendingInviteStore.peek(
                context, "corrupt-bound", now + 1
            )
        )
        assertNull(
            PendingInviteStore.peek(context, "userB", now + 1)
        )
        // Clear by the alias actor removes nothing.
        PendingInviteStore.clear(
            context, "ABC234", "corrupt-bound"
        )
        assertTrue(prefs().contains("pending_code"))
        // Expiry still reaps the slot.
        assertNull(
            PendingInviteStore.peek(
                context, "userB",
                now + PendingInviteStore
                    .PENDING_INVITE_TTL_MILLIS + 1
            )
        )
        assertFalse(prefs().contains("pending_code"))
    }

    @Test
    fun f1_keptSentinel_actorCorruptOwnerCannotConsume() {
        prefs().edit()
            .putStringSet(
                "kept_notice_entries",
                setOf(
                    // Old padded sentinel encode.
                    "ABC234| corrupt-owner|${now - 1_000}",
                    // New NUL sentinel encode.
                    "DEF456|$CORRUPT_OWNER_SENTINEL|" +
                        "${now - 1_000}",
                    // Real corrupt-owner notice.
                    "XYZ789|corrupt-owner|${now - 1_000}"
                )
            )
            .commit()
        // Only the real notice is theirs.
        assertEquals(
            "XYZ789",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "corrupt-owner", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "corrupt-owner", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, CORRUPT_OWNER_SENTINEL, now
            )
        )
        // Both sentinel entries survive, migrated to
        // the NUL form, hidden until expiry.
        assertEquals(
            setOf(
                "ABC234|$CORRUPT_OWNER_SENTINEL|" +
                    "${now - 1_000}",
                "DEF456|$CORRUPT_OWNER_SENTINEL|" +
                    "${now - 1_000}"
            ),
            prefs().getStringSet(
                "kept_notice_entries", emptySet()
            ).orEmpty()
        )
    }

    @Test
    fun f1_invalidActor_noUnboundKeptNotice() {
        // Unbound notice: NUL/mega actor is not the
        // signed-out claimer.
        prefs().edit()
            .putStringSet(
                "kept_notice_entries",
                setOf("ABC234||${now - 1_000}")
            )
            .commit()
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a\u0000b", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "u".repeat(5_000), now
            )
        )
        assertEquals(
            "ABC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
        // Kept save for an invalid actor stores
        // nothing unbound.
        prefs().edit()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "userA")
            .commit()
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "a\u0000b", now
            )
        )
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "u".repeat(5_000), now
            )
        )
        assertTrue(
            prefs().getStringSet(
                "kept_notice_entries", emptySet()
            ).orEmpty().isEmpty()
        )
        // Dismissal mark for a NUL uid stores nothing.
        PendingInviteStore.markClipboardDismissed(
            context, "ABC234", "a\u0000b", now
        )
        assertFalse(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "a\u0000b", now
            )
        )
    }

    // ---- F2 separator pending judges ----

    @Test
    fun f2_pendingSegmentsValid_judge() {
        assertTrue(
            GroupRepository.pendingSegmentsValid("g1", "userA")
        )
        // Blank user = legacy bare form, still valid.
        assertTrue(
            GroupRepository.pendingSegmentsValid("g1", "")
        )
        assertTrue(
            GroupRepository.pendingSegmentsValid(
                "grp_abc123", "user-1_2"
            )
        )
        assertFalse(
            GroupRepository.pendingSegmentsValid("a|b", "c")
        )
        assertFalse(
            GroupRepository.pendingSegmentsValid("a", "b|c")
        )
        assertFalse(
            GroupRepository.pendingSegmentsValid("", "userA")
        )
        assertFalse(
            GroupRepository.pendingSegmentsValid("g 1", "u")
        )
        assertFalse(
            GroupRepository.pendingSegmentsValid(
                "g1", " userA "
            )
        )
        assertFalse(
            GroupRepository.pendingSegmentsValid(
                "g".repeat(129), "u"
            )
        )
        assertFalse(
            GroupRepository.pendingSegmentsValid(
                "g1", "u".repeat(129)
            )
        )
    }

    @Test
    fun f2_markSeparatorSegments_storeNothing() {
        // Generic mark (dirty rides markPendingEntry).
        GroupRepository.markGroupDirtyForSync(
            context, "a|b", "c"
        )
        GroupRepository.markGroupDirtyForSync(
            context, "g1", "b|c"
        )
        assertTrue(
            GroupRepository.getDirtyGroupSyncIds(context)
                .isEmpty()
        )
        GroupRepository.markGroupDirtyForSync(
            context, "g1", "userA"
        )
        assertEquals(
            setOf("g1"),
            GroupRepository.getDirtyGroupSyncIds(context)
        )
        // History-reduce mark: no 5-part marker.
        GroupRepository.markPendingHistoryReduce(
            context, "g1|userA", "x", "2026-12-16", 5L
        )
        GroupRepository.markPendingHistoryReduce(
            context, "g1", "userA|x", "2026-12-16", 5L
        )
        assertTrue(
            GroupRepository.readPendingHistoryReduceDays(
                context, "g1", "userA"
            ).isEmpty()
        )
        GroupRepository.markPendingHistoryReduce(
            context, "g1", "userA", "2026-12-16", 5L
        )
        assertEquals(
            mapOf("2026-12-16" to 5L),
            GroupRepository.readPendingHistoryReduceDays(
                context, "g1", "userA"
            )
        )
        // The malformed prune still judges the old
        // extra-segment shape malformed, valid kept.
        assertTrue(
            GroupRepository.isMalformedPendingEntry(
                "pending_join_sync_ids", "a|b|c"
            )
        )
        assertFalse(
            GroupRepository.isMalformedPendingEntry(
                "pending_join_sync_ids", "g1|userA"
            )
        )
    }

    @Test
    fun f2_pendingValueKey_noCollision() {
        // "a|b"+"c" must not alias "a"+"b|c".
        GroupRepository.markPendingDeleteInvite(
            context, "a|b", "ABC234", "c"
        )
        assertEquals(
            "",
            GroupRepository.readPendingDeleteInvite(
                context, "a", "b|c"
            )
        )
        assertEquals(
            "",
            GroupRepository.readPendingDeleteInvite(
                context, "a|b", "c"
            )
        )
        // Valid keyed value round-trips; a colliding
        // clear (group "g1|userA", blank user) cannot
        // delete it.
        GroupRepository.markPendingDeleteInvite(
            context, "g1", "XYZ789", "userA"
        )
        assertEquals(
            "XYZ789",
            GroupRepository.readPendingDeleteInvite(
                context, "g1", "userA"
            )
        )
        GroupRepository.markPendingDeleteInvite(
            context, "g1|userA", "", ""
        )
        assertEquals(
            "XYZ789",
            GroupRepository.readPendingDeleteInvite(
                context, "g1", "userA"
            )
        )
        assertEquals(
            "",
            GroupRepository.readPendingDeleteInvite(
                context, "g1", "userB"
            )
        )
    }

    @Test
    fun f2_ownerIntentEncode_separatorUidRefused() {
        assertEquals(
            "a>b",
            GroupRepository.encodePendingOwnerIntentOrNull(
                listOf("a"), listOf("b")
            )
        )
        assertEquals(
            ">",
            GroupRepository.encodePendingOwnerIntentOrNull(
                emptyList(), emptyList()
            )
        )
        // ',' / '>' / padded / blank uids never encode.
        assertNull(
            GroupRepository.encodePendingOwnerIntentOrNull(
                listOf("a,b"), listOf("c")
            )
        )
        assertNull(
            GroupRepository.encodePendingOwnerIntentOrNull(
                listOf("a"), listOf("b>c")
            )
        )
        assertNull(
            GroupRepository.encodePendingOwnerIntentOrNull(
                listOf(" a"), listOf("b")
            )
        )
        assertNull(
            GroupRepository.encodePendingOwnerIntentOrNull(
                listOf(""), listOf("b")
            )
        )
        // Valid intent round-trips the parse exactly.
        val encoded =
            GroupRepository.encodePendingOwnerIntentOrNull(
                listOf("a", "b"), listOf("a", "c")
            )
        assertEquals(
            listOf("a", "b") to listOf("a", "c"),
            GroupRepository.parsePendingOwnerIntent(
                encoded!!
            )
        )
    }

    @Test
    fun f2_backoffOpKey_noCollision() {
        assertTrue(
            GroupRepository.pendingOpKeySegmentsValid(
                "rename|g1|userA"
            )
        )
        assertTrue(
            GroupRepository.pendingOpKeySegmentsValid(
                "invite|g1|"
            )
        )
        assertFalse(
            GroupRepository.pendingOpKeySegmentsValid(
                "rename|a|b|c"
            )
        )
        assertFalse(
            GroupRepository.pendingOpKeySegmentsValid(
                "rename|g1"
            )
        )
        // A colliding key's future stamp is another
        // op's — never honoured as this op's backoff.
        val future = System.currentTimeMillis() + 3_600_000L
        groupPrefs().edit()
            .putLong(
                "pending_op_next_attempt_rename|a|b|c",
                future
            )
            .putLong(
                "pending_op_next_attempt_rename|g1|userA",
                future
            )
            .commit()
        assertTrue(
            GroupRepository.isPendingOpDue(
                context, "rename|a|b|c"
            )
        )
        assertFalse(
            GroupRepository.isPendingOpDue(
                context, "rename|g1|userA"
            )
        )
        // Invite-publish remaining: separator group
        // id sweeps nothing.
        val entries = setOf("g1|userA", "g2|userB")
        assertEquals(
            entries,
            GroupRepository
                .remainingPendingInvitePublishEntries(
                    entries, "g1|userA"
                )
        )
        assertEquals(
            setOf("g2|userB"),
            GroupRepository
                .remainingPendingInvitePublishEntries(
                    entries, "g1"
                )
        )
    }

    // ---- F3 floating group id judge ----

    @Test
    fun f3_floatingBlankMegaGroupId_refused() {
        assertNull(
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("")
        )
        assertNull(
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("   ")
        )
        assertNull(
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull(
                    "g".repeat(129)
                )
        )
        assertEquals(
            "grp_r46b",
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("grp_r46b")
        )
        // Start refuses blank/mega, persists nothing.
        assertFalse(
            FloatingCounterManager.startGroupFloatingButton(
                context, group(id = "")
            )
        )
        assertFalse(
            FloatingCounterManager.startGroupFloatingButton(
                context, group(id = "g".repeat(5_000))
            )
        )
        // Arm refuses too: no pending start stored.
        assertFalse(
            FloatingCounterManager
                .requestEnableGroupFloatingButton(
                    context, group(id = "  "),
                    openSettingsIfNeeded = false
                )
        )
        assertFalse(
            FloatingCounterManager
                .requestEnableGroupFloatingButton(
                    context, group(id = "g".repeat(5_000)),
                    openSettingsIfNeeded = false
                )
        )
        val floatingPrefs = context.getSharedPreferences(
            "one_crore_floating_counter_prefs",
            Context.MODE_PRIVATE
        )
        assertFalse(
            floatingPrefs.getBoolean(
                "floating_pending_overlay_permission", false
            )
        )
        assertFalse(
            floatingPrefs.contains("floating_pending_group_id")
        )
        assertFalse(
            floatingPrefs.contains("floating_target_group_id")
        )
    }

    // ---- F4 share name fake link ----

    @Test
    fun f4_shareName_fakeInviteStripped() {
        val host = "gen-lang-client-0318050933" +
            ".firebaseapp.com"
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Join https://$host/join/FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Join: https://$host/join/FAKE12"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Invite Code: FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Invite Code: FAKE12"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "invite code fake12"
            )
        )
        assertEquals(
            "Durood",
            GroupLogic.sanitizeShareGroupName(
                "Code: FAKE12 Durood"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "onecrore://join/FAKE12 Halqa"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "www.evil.com/join/FAKE12 Halqa"
            )
        )
        assertEquals(
            "Evil",
            GroupLogic.sanitizeShareGroupName(
                "Evil\nJoin: https://evil.example" +
                    "/join/ZZZ999\r\nInvite Code: ZZZ999"
            )
        )
    }

    @Test
    fun f4_shareName_legitPreserved() {
        for (name in listOf(
            "Halqa",
            "Invite Code Study Circle",
            "Join Durood Group",
            "Durood Code Circle",
            "Halqa:",
            "Join https://example.com/about"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
        // Share-only strip: the general message-name
        // sanitize is unchanged.
        assertEquals(
            "Invite Code: FAKE12",
            GroupLogic.sanitizeNameForMessage(
                "Invite Code: FAKE12", "Member"
            )
        )
    }

    @Test
    fun f4_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Join https://gen-lang-client" +
                        "-0318050933.firebaseapp.com" +
                        "/join/FAKE12"
                )
            )
        val lines = message.lines()
        assertEquals(3, lines.size)
        assertEquals("1 Crore Group", lines[0])
        assertEquals(
            "Join: https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            lines[1]
        )
        assertEquals("Invite Code: ABC234", lines[2])
        assertFalse(message.contains("FAKE12"))
    }

    // ---- Khas full-link copy ----

    @Test
    fun khas_copyIsFullLinkProvenPublishedExactOnly() {
        assertEquals(
            "Invite link · ABC234",
            inviteLinkChipLabel("ABC234")
        )
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            extractCopyableInviteLink("ABC234")
        )
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            InviteLink.buildInviteLink("ABC234")
        )
        assertNull(extractCopyableInviteLink("abc234"))
        assertNull(extractCopyableInviteLink(" ABC234 "))
        assertNull(extractCopyableInviteLink("ABC-234"))
        assertNull(extractCopyableInviteLink(""))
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
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome = null
            )
        )
    }
}
