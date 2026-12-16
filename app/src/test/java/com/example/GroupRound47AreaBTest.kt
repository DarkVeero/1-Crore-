package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.floating.FloatingCounterManager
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
import com.example.groups.isClipboardDismissalActive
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
 * Round 47 Area B regression tests.
 * F1) Share name fake query invite: a bare-host
 *     "evil.com/join?code=FAKE12" /
 *     "www.evil.com/join/?code=FAKE12" and
 *     "onecrore://join?code=FAKE12" escaped the
 *     Round 46 strip (bare alternative knew only
 *     /join/CODE, scheme lookbehind only join/
 *     CODE), and a hyphen-split "Invite Code:
 *     FAKE-12" stayed visible. Query forms on
 *     every host/scheme + the hyphen code label
 *     strip; legit names stay byte-identical.
 * F2) Actor judge: boundedPendingActorUid
 *     rejected only NUL / mega (>256 raw), so a
 *     129..256-char or separator ("a|b") actor
 *     consumed/cleared an unbound kept notice,
 *     claimed/bound a pending invite, and saved
 *     as the binding — while kept-write /
 *     dismissal already refused that shape. The
 *     actor shape is now trimmed <=128 with no
 *     separator/NUL at every gate.
 * F3) Floating group id: <=128 non-blank let a
 *     separator ("a|b") / padded id persist; the
 *     pill tapped a corrupt group whose pending-
 *     dirty entry is refused, losing the sync
 *     owed. boundedFloatingGroupIdOrNull now
 *     judges the isValidFirestoreId shape.
 * F4) Owner-intent encode had no raw cap: 20
 *     entries of 128-char uids in both lists
 *     encoded past the 4096 parse cap, read back
 *     Corrupt, and the retry cleared the owed
 *     intent. Encode is the exact inverse of
 *     parse (one shared cap); past it the whole
 *     encode refuses and the caller stores
 *     nothing, a prior intent untouched.
 * Khas) Copy = POORA link, proven-published
 *     exact code only, chip "Invite link · CODE".
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound47AreaBTest {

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

    private fun resetPrefs() {
        prefs().edit().clear().commit()
        context.getSharedPreferences(
            "one_crore_floating_counter_prefs",
            Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

    private fun group(
        id: String = "grp_r47b",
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

    // ---- F1 share name fake query / hyphen ----

    @Test
    fun f1_shareName_bareHostQueryStripped() {
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join?code=FAKE12"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "www.evil.com/join/?code=FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/join?code=FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Join: evil.com/join?x=1&code=FAKE12 Halqa"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "https://evil.com/join/?code=FAKE12 Halqa"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "onecrore://join?code=FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "onecrore://join/?code=FAKE12 Halqa"
            )
        )
    }

    @Test
    fun f1_shareName_hyphenCodeLabelStripped() {
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Invite Code: FAKE-12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Invite Code: FAKE-12"
            )
        )
        assertEquals(
            "Durood",
            GroupLogic.sanitizeShareGroupName(
                "Invite Code: ABC-234 Durood"
            )
        )
        assertEquals(
            "Durood",
            GroupLogic.sanitizeShareGroupName(
                "Code: FAKE-12 Durood"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "invite code fake-12"
            )
        )
    }

    @Test
    fun f1_shareName_legitPreserved() {
        for (name in listOf(
            "Halqa",
            "Invite Code Study Circle",
            "Invite Code: well-known",
            "Invite Code: check-in",
            "Join Durood Group",
            "Join https://example.com/about",
            "example.com/about?code=FAKE12",
            // Round 57 Area B: join-us is a
            // route segment now and strips
            // (GroupRound57AreaBTest).
            "example.com/about-us?code=FAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    @Test
    fun f1_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "evil.com/join?code=FAKE12 " +
                        "Invite Code: FAKE-12"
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
        assertFalse(message.contains("FAKE"))
    }

    // ---- F2 actor judge ----

    @Test
    fun f2_actorJudge_shape() {
        assertEquals("userA", boundedPendingActorUid("userA"))
        assertEquals(
            "userA", boundedPendingActorUid(" userA ")
        )
        assertEquals(
            "u".repeat(128),
            boundedPendingActorUid("u".repeat(128))
        )
        assertEquals(
            "u".repeat(128),
            boundedPendingActorUid(
                " " + "u".repeat(128) + " "
            )
        )
        // 129..256 and separator/NUL actors are no
        // account at all.
        assertEquals("", boundedPendingActorUid("u".repeat(129)))
        assertEquals("", boundedPendingActorUid("u".repeat(200)))
        assertEquals(
            "",
            boundedPendingActorUid(" " + "u".repeat(129))
        )
        assertEquals("", boundedPendingActorUid("a|b"))
        assertEquals("", boundedPendingActorUid("a\nb"))
        assertEquals("", boundedPendingActorUid("a\rb"))
        assertEquals("", boundedPendingActorUid("a\u0000b"))
        assertEquals("", boundedPendingActorUid(""))
        assertEquals("", boundedPendingActorUid("   "))
    }

    @Test
    fun f2_invalidActor_decisions() {
        for (actor in listOf("u".repeat(129), "a|b")) {
            // Unbound pending: no claim/bind for an
            // invalid actor (signed-out RETURN only).
            assertEquals(
                PendingInvitePeekDecision.RETURN,
                pendingInvitePeekDecision(
                    now, "", actor, now + 1
                )
            )
            // A binding in the invalid shape is not
            // theirs to peek/clear/replace.
            assertEquals(
                PendingInvitePeekDecision.KEEP_HIDDEN,
                pendingInvitePeekDecision(
                    now, actor, actor, now + 1
                )
            )
            assertFalse(
                shouldClearPendingInviteForAccount(
                    "ABC234", "ABC234", actor, actor
                )
            )
            assertFalse(
                shouldSavePendingInvite(
                    "ABC234", now, actor, actor, now + 1
                )
            )
        }
        // A real actor still claims an unbound code.
        assertEquals(
            PendingInvitePeekDecision.CLAIM_AND_RETURN,
            pendingInvitePeekDecision(
                now, "", "userB", now + 1
            )
        )
    }

    @Test
    fun f2_invalidActor_cannotConsumeOrClearUnboundKept() {
        prefs().edit()
            .putStringSet(
                "kept_notice_entries",
                setOf("ABC234||${now - 1_000}")
            )
            .commit()
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "u".repeat(129), now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a|b", now
            )
        )
        PendingInviteStore.clearKeptInviteNotice(
            context, "ABC234", "a|b"
        )
        PendingInviteStore.clearKeptInviteNotice(
            context, "ABC234", "u".repeat(200)
        )
        // The unbound notice survives for its real
        // claimer.
        assertEquals(
            "ABC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
    }

    @Test
    fun f2_invalidActor_peekDoesNotBindSaveDoesNotBind() {
        // Peek of an unbound code by an invalid
        // actor binds nothing; the next real account
        // claims it.
        prefs().edit()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "")
            .commit()
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(context, "a|b", now + 1)
        )
        assertEquals(
            "",
            prefs().getString("pending_bound_user_id", null)
        )
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(
                context, "u".repeat(129), now + 1
            )
        )
        assertEquals(
            "",
            prefs().getString("pending_bound_user_id", null)
        )
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(context, "userB", now + 1)
        )
        assertEquals(
            "userB",
            prefs().getString("pending_bound_user_id", null)
        )
        // Save by an invalid actor stores unbound,
        // never the invalid shape as the binding.
        resetPrefs()
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "XYZ789", "a|b", now
            )
        )
        assertEquals(
            "",
            prefs().getString("pending_bound_user_id", null)
        )
        resetPrefs()
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "XYZ789", "u".repeat(200), now
            )
        )
        assertEquals(
            "",
            prefs().getString("pending_bound_user_id", null)
        )
    }

    @Test
    fun f2_invalidActor_keptPathStoresAndErasesNothing() {
        // Another account's bound invite + an
        // unbound kept notice already owed.
        prefs().edit()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "userA")
            .putStringSet(
                "kept_notice_entries",
                setOf("DEF456||${now - 1_000}")
            )
            .commit()
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "u".repeat(129), now
            )
        )
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "a|b", now
            )
        )
        // No notice written for the invalid actor,
        // and the unbound notice was not erased by
        // its blank reading.
        assertEquals(
            setOf("DEF456||${now - 1_000}"),
            prefs().getStringSet(
                "kept_notice_entries", emptySet()
            ).orEmpty()
        )
        assertEquals(
            "ABC234", prefs().getString("pending_code", null)
        )
        // A successful save by an invalid actor
        // likewise clears no unbound notice.
        resetPrefs()
        prefs().edit()
            .putStringSet(
                "kept_notice_entries",
                setOf("ABC234||${now - 1_000}")
            )
            .commit()
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "ABC234", "a|b", now
            )
        )
        assertEquals(
            setOf("ABC234||${now - 1_000}"),
            prefs().getStringSet(
                "kept_notice_entries", emptySet()
            ).orEmpty()
        )
    }

    @Test
    fun f2_invalidActor_dismissal() {
        val entries = setOf(
            "ABC234||${now - 1_000}",
            "ABC234|userA|${now - 1_000}"
        )
        // Invalid actor matches nothing, not even
        // the unbound dismissal.
        assertFalse(
            isClipboardDismissalActive(
                entries, "ABC234", "a|b", now
            )
        )
        assertFalse(
            isClipboardDismissalActive(
                entries, "ABC234", "u".repeat(129), now
            )
        )
        assertTrue(
            isClipboardDismissalActive(
                entries, "ABC234", "", now
            )
        )
        assertTrue(
            isClipboardDismissalActive(
                entries, "ABC234", "userA", now
            )
        )
        // Mark stores nothing for an invalid actor.
        PendingInviteStore.markClipboardDismissed(
            context, "ABC234", "a|b", now
        )
        PendingInviteStore.markClipboardDismissed(
            context, "ABC234", "u".repeat(129), now
        )
        assertFalse(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "a|b", now
            )
        )
        assertTrue(
            prefs().getStringSet(
                "dismissed_clipboard_entries", emptySet()
            ).orEmpty().isEmpty()
        )
    }

    // ---- F3 floating group id shape ----

    @Test
    fun f3_floatingGroupId_shapeJudge() {
        assertEquals(
            "grp_r47b",
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("grp_r47b")
        )
        assertEquals(
            "grp-1_A",
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("grp-1_A")
        )
        assertEquals(
            "a".repeat(128),
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("a".repeat(128))
        )
        // Separator / padded / dotted / slashed ids
        // within the cap are not ids.
        for (bad in listOf(
            "a|b", " grp_r47b ", "grp r47b", "grp.r47b",
            "grp/r47b", "", "   ", "g".repeat(129)
        )) {
            assertNull(
                FloatingCounterManager
                    .boundedFloatingGroupIdOrNull(bad)
            )
        }
        assertNull(
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull(null)
        )
    }

    @Test
    fun f3_floatingStartArm_separatorPaddedRefused() {
        assertFalse(
            FloatingCounterManager.startGroupFloatingButton(
                context, group(id = "a|b")
            )
        )
        assertFalse(
            FloatingCounterManager.startGroupFloatingButton(
                context, group(id = " grp_r47b ")
            )
        )
        assertFalse(
            FloatingCounterManager
                .requestEnableGroupFloatingButton(
                    context, group(id = "a|b"),
                    openSettingsIfNeeded = false
                )
        )
        assertFalse(
            FloatingCounterManager
                .requestEnableGroupFloatingButton(
                    context, group(id = " grp_r47b "),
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

    // ---- F4 owner-intent encode cap ----

    @Test
    fun f4_ownerIntentEncode_rawCapRefusesWhole() {
        // 10 distinct 128-char uids, 20 entries a
        // list (distinct inside its cap): the old
        // encode wrote ~5.1k chars the parse then
        // read as corrupt.
        val ten = ('a'..'j').map { it.toString().repeat(128) }
        val twenty = ten + ten
        val manual = twenty.joinToString(",") + ">" +
            twenty.joinToString(",")
        assertTrue(
            manual.length >
                GroupRepository
                    .MAX_PENDING_OWNER_INTENT_CHARS
        )
        assertNull(
            GroupRepository.parsePendingOwnerIntent(manual)
        )
        assertEquals(
            GroupRepository.PendingOwnerIntentState.Corrupt,
            GroupRepository.classifyPendingOwnerIntent(
                manual, present = true
            )
        )
        // Encode refuses the whole intent (the
        // caller then stores nothing, prior owed
        // intent untouched).
        assertNull(
            GroupRepository.encodePendingOwnerIntentOrNull(
                twenty, twenty
            )
        )
        // One heavy list alone is inside the cap
        // and still encodes / round-trips.
        val oneHeavy =
            GroupRepository.encodePendingOwnerIntentOrNull(
                twenty, listOf("b")
            )
        assertEquals(
            ten to listOf("b"),
            GroupRepository.parsePendingOwnerIntent(
                oneHeavy!!
            )
        )
    }

    @Test
    fun f4_ownerIntentEncode_exactCapRoundTrips() {
        val ten = ('a'..'j').map { it.toString().repeat(128) }
        val base = ten + ten
        // Proposed csv of exactly 1516 chars, so
        // the whole encoding is exactly the cap.
        val proposed = listOf(
            ten[0], ten[1], ten[2], ten[3], ten[4],
            ten[5], ten[6], ten[7], ten[8],
            ten[0], ten[1], "j".repeat(97)
        )
        val encoded =
            GroupRepository.encodePendingOwnerIntentOrNull(
                base, proposed
            )
        assertEquals(
            GroupRepository.MAX_PENDING_OWNER_INTENT_CHARS,
            encoded!!.length
        )
        assertEquals(
            ten to (ten.dropLast(1) + "j".repeat(97)),
            GroupRepository.parsePendingOwnerIntent(encoded)
        )
        // A normal intent is byte-identical.
        assertEquals(
            "a,b>a,c",
            GroupRepository.encodePendingOwnerIntentOrNull(
                listOf("a", "b"), listOf("a", "c")
            )
        )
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
