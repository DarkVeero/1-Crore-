package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import com.example.groups.isBoundedUidShape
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
 * Round 50 Area B regression tests.
 * F1) Bare-code label delimiter / natural
 *     phrasing: "Code=FAKE12", "Code|FAKE12",
 *     "Code:: FAKE12", "Code-FAKE12",
 *     "Code, FAKE12", "Code/FAKE12",
 *     "Codes=FAKE12", "Invite code is FAKE12",
 *     "Code is FAKE12", "Invite FAKE12" and
 *     "Join: FAKE12" survived in the share
 *     name. Bare delimiter is now any
 *     non-alphanumeric run carrying a
 *     punctuation mark (space-only "Durood
 *     Code Circle" stays, "?code=" param and
 *     "decode:" stay), optional "is", and a
 *     bare invite/join/code + exactly
 *     [A-Z0-9]{6} token ("Join Durood Group"
 *     stays).
 * F2) URL structural suffix / percent forms:
 *     "FAKE12;param", "FAKE12.json/.txt",
 *     "FAKE12%2Fextra", "F%41KE12",
 *     "%6aoin/FAKE12", bare-host trailing dot
 *     "evil.com./join/FAKE12" and dot segment
 *     "evil.com/./join/FAKE12" survived. All
 *     strip whole; legit URLs/names stay.
 * F3) Phantom uid shape: bound/stored/actor
 *     judges rejected only |/newline/CR/NUL,
 *     so "a/b", "a@b", "a b" and control
 *     actors claimed/bound an unbound invite,
 *     consumed a kept notice and matched a
 *     dismissal. One uid shape
 *     [A-Za-z0-9_-]{1,128} now: bound corrupt
 *     reads the sentinel, stored reads null,
 *     actor reads blank-invalid; the NUL
 *     sentinel migration is preserved.
 * Khas) Copy = POORA link, proven-published
 *     exact code only, chip "Invite link ·
 *     CODE", clipboard-moment recheck.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound50AreaBTest {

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
    }

    private fun group(
        id: String = "grp_r50b",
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

    // ---- F1 bare-code delimiter / natural ----

    @Test
    fun f1_shareName_bareDelimiterStripped() {
        for (fake in listOf(
            "Code=FAKE12",
            "Code|FAKE12",
            "Code:: FAKE12",
            "Code-FAKE12",
            "Code, FAKE12",
            "Code/FAKE12",
            "Codes=FAKE12",
            "Code==FAKE12",
            "Code:=FAKE12",
            "Code|=FAKE12",
            "Code =FAKE12",
            "code=FAKE_12",
            "#code: FAKE|12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa Durood",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Code=FAKE12 Durood"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa; Code|FAKE12"
            )
        )
    }

    @Test
    fun f1_shareName_naturalFormsStripped() {
        for (fake in listOf(
            "Invite code is FAKE12",
            "Code is FAKE12",
            "Invite FAKE12",
            "Join: FAKE12",
            "Join FAKE12",
            "Invite: FAKE12",
            "Join code is FAKE12",
            "Invite Code: is FAKE12",
            "Code: is FAKE12",
            "Invite is FAKE12",
            "Join is FAKE12",
            "Code FAKE12",
            "Join FAKE-12",
            "Invite FAKE_12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Invite code is FAKE12 Halqa"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Invite FAKE12"
            )
        )
    }

    @Test
    fun f1_shareName_legitPreserved() {
        for (name in listOf(
            "Durood Code Circle",
            "Join Durood Group",
            "Invite Code Study Circle",
            "Invite circle",
            "Join Group",
            "Code Circle",
            "decode: FAKE12",
            "?code=FAKE12",
            "example.com/about?code=FAKE-12",
            "example.com/about#code=FAKE12",
            "Invite Code: well-known",
            "Invite FAKE12-34",
            "Halqa"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F2 URL suffix / percent forms ----

    @Test
    fun f2_shareName_urlSuffixPercentStripped() {
        for (fake in listOf(
            "evil.com/join/FAKE12;param",
            "evil.com/join/FAKE12.json",
            "evil.com/join/FAKE12.txt",
            "evil.com/join/FAKE12.tar.gz",
            "evil.com/join/FAKE12%2Fextra",
            "evil.com/join/F%41KE12",
            "evil.com/%6aoin/FAKE12",
            "evil.com./join/FAKE12",
            "evil.com/./join/FAKE12",
            "evil.com/join/%46AKE12",
            "evil.com/j%6fin/FAKE12",
            "evil.com/../join/FAKE12",
            "evil.com/join/./FAKE12",
            "evil.com/foo/join/FAKE12",
            "https://evil.com/./join/F%41KE12.json;param",
            "onecrore://join/./FAKE12",
            "onecrore://%6aoin/FAKE12",
            "evil.com/%6aoin?code=FAKE12",
            "evil.com/join?%63ode=FAKE12",
            "evil.com./join?code=FAKE12",
            "www.evil.com./join/FAKE12",
            "evil.com:8080/join/FAKE12;param",
            "evil.com/join?code=F%41KE12;param",
            "gen-lang-client-0318050933" +
                ".firebaseapp.com./join/FAKE12",
            "Invite Code: F%41KE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join/FAKE12.json Halqa"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/./join/FAKE12"
            )
        )
    }

    @Test
    fun f2_shareName_legitPreserved() {
        for (name in listOf(
            "evil.com/join/well-known",
            "evil.com/join/well.known",
            "evil.com/join/my_group",
            "evil.com/join/FAKE-12-34",
            "evil.com/join/FAKE12.34",
            "evil.com/join/FAKE123",
            "example.com/about?code=FAKE12",
            "example.com./about",
            "example.com/./about",
            // Round 57 Area B: join-us is a
            // route segment now and strips
            // (GroupRound57AreaBTest).
            "example.com/about-us?code=FAKE-12",
            "Join https://example.com/about",
            "🔥 Halqa 🔥"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    @Test
    fun f1f2_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Code=FAKE12 " +
                        "evil.com/./join/F%41KE12.json"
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

    // ---- F3 phantom uid shape ----

    private val phantomUids = listOf(
        "a/b", "a@b", "a b", "a\u0001b", "a|b",
        "a\nb", "a\rb", "a\u0000b", "a.b", "a+b",
        "u".repeat(129)
    )

    @Test
    fun f3_uidJudges_oneShape() {
        for (phantom in phantomUids) {
            assertEquals(
                CORRUPT_BOUND_SENTINEL,
                boundedPendingBoundUid(phantom)
            )
            assertEquals(
                "",
                boundedPendingActorUid(phantom)
            )
            assertNull(boundedStoredUidOrNull(phantom))
            assertFalse(isBoundedUidShape(phantom))
        }
        // Padded phantom is phantom still.
        assertEquals(
            CORRUPT_BOUND_SENTINEL,
            boundedPendingBoundUid(" a/b ")
        )
        assertEquals("", boundedPendingActorUid(" a b "))
        assertNull(boundedStoredUidOrNull(" a@b "))
        // Real Firebase-shaped uids unchanged,
        // padded or not; blank stays unbound.
        val realUid = "AbC123xYz_-09".repeat(2) + "Ab"
        assertTrue(isBoundedUidShape(realUid))
        assertEquals(realUid, boundedPendingBoundUid(realUid))
        assertEquals(
            "userA", boundedPendingBoundUid(" userA ")
        )
        assertEquals(
            "userA", boundedPendingActorUid(" userA ")
        )
        assertEquals(
            "userA", boundedStoredUidOrNull("  userA  ")
        )
        assertEquals("", boundedPendingBoundUid("  "))
        assertEquals("", boundedPendingActorUid("   "))
        assertEquals("", boundedStoredUidOrNull("   "))
        assertEquals(
            "u".repeat(128),
            boundedPendingActorUid("u".repeat(128))
        )
        // NUL sentinel migration preserved (46B):
        // sentinel bound preserved, old padded
        // shape migrates, exact names stay real.
        assertEquals(
            CORRUPT_BOUND_SENTINEL,
            boundedPendingBoundUid(CORRUPT_BOUND_SENTINEL)
        )
        assertEquals(
            CORRUPT_BOUND_SENTINEL,
            boundedPendingBoundUid(" corrupt-bound")
        )
        assertEquals(
            "corrupt-bound",
            boundedPendingBoundUid("corrupt-bound")
        )
        assertEquals(
            "corrupt-bound",
            boundedPendingActorUid(" corrupt-bound ")
        )
        assertEquals(
            "",
            boundedPendingActorUid(CORRUPT_BOUND_SENTINEL)
        )
        assertNull(boundedStoredUidOrNull(CORRUPT_OWNER_SENTINEL))
        assertEquals(
            "corrupt-owner",
            boundedStoredUidOrNull("corrupt-owner")
        )
    }

    @Test
    fun f3_phantomActor_cannotClaimBindClearSave() {
        for (phantom in phantomUids) {
            // Unbound peek: RETURN like signed-out,
            // never CLAIM_AND_RETURN (no binding).
            assertEquals(
                PendingInvitePeekDecision.RETURN,
                pendingInvitePeekDecision(
                    now - 1, "", phantom, now
                )
            )
            // Phantom bound hides from everyone,
            // the same phantom included.
            assertEquals(
                PendingInvitePeekDecision.KEEP_HIDDEN,
                pendingInvitePeekDecision(
                    now - 1, phantom, phantom, now
                )
            )
            assertEquals(
                PendingInvitePeekDecision.KEEP_HIDDEN,
                pendingInvitePeekDecision(
                    now - 1, phantom, "userA", now
                )
            )
            assertFalse(
                shouldClearPendingInviteForAccount(
                    "ABC234", "ABC234", phantom, phantom
                )
            )
            assertFalse(
                shouldClearPendingInviteForAccount(
                    "ABC234", "ABC234", "userA", phantom
                )
            )
            assertFalse(
                shouldSavePendingInvite(
                    "ABC234", now - 1, phantom, phantom, now
                )
            )
            assertFalse(
                shouldSavePendingInvite(
                    "ABC234", now - 1, "userA", phantom, now
                )
            )
        }
        // Real account paths unchanged.
        assertEquals(
            PendingInvitePeekDecision.CLAIM_AND_RETURN,
            pendingInvitePeekDecision(
                now - 1, "", "userA", now
            )
        )
        assertTrue(
            shouldClearPendingInviteForAccount(
                "ABC234", "ABC234", "userA", "userA"
            )
        )
        assertTrue(
            shouldSavePendingInvite(
                "ABC234", now - 1, "userA", "userA", now
            )
        )
    }

    @Test
    fun f3_phantomDismissal_neverMatchesOrStores() {
        val unbound = setOf("ABC234||${now - 1_000}")
        val owned = setOf("ABC234|userA|${now - 1_000}")
        for (phantom in phantomUids) {
            assertFalse(
                isClipboardDismissalActive(
                    unbound, "ABC234", phantom, now
                )
            )
            assertFalse(
                isClipboardDismissalActive(
                    owned, "ABC234", phantom, now
                )
            )
            // A phantom-owned stored entry is
            // pruned, never active.
            val phantomEntry =
                setOf("ABC234|$phantom|${now - 1_000}")
            assertTrue(
                PendingInviteStore
                    .prunedClipboardDismissals(
                        phantomEntry, now
                    ).isEmpty()
            )
        }
        assertTrue(
            isClipboardDismissalActive(
                unbound, "ABC234", "", now
            )
        )
        assertTrue(
            isClipboardDismissalActive(
                owned, "ABC234", "userA", now
            )
        )
        // Writer: phantom stores nothing, the
        // signed-out dismissal still stores and
        // matches only signed-out.
        PendingInviteStore.markClipboardDismissed(
            context, "ABC234", "a/b", now
        )
        assertFalse(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "a/b", now
            )
        )
        assertFalse(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "", now
            )
        )
        PendingInviteStore.markClipboardDismissed(
            context, "ABC234", "", now
        )
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "", now
            )
        )
        assertFalse(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "a/b", now
            )
        )
    }

    @Test
    fun f3_phantomStore_noBindNoKeptNotice() {
        // Phantom peek of an unbound invite
        // binds nothing; the real account then
        // claims it, and the phantom is hidden
        // out afterwards.
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "ABC234", "", now - 2_000
            )
        )
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(
                context, "a/b", now - 1_000
            )
        )
        assertEquals(
            "",
            prefs().getString("pending_bound_user_id", "")
        )
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(
                context, "userA", now - 500
            )
        )
        assertEquals(
            "userA",
            prefs().getString("pending_bound_user_id", "")
        )
        assertNull(
            PendingInviteStore.peek(context, "a@b", now)
        )
        // Phantom kept tap stores no notice for
        // anyone; a real kept tap still does,
        // and the phantom cannot consume it.
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "a b", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a b", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "userB", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a\u0001b", now
            )
        )
        assertEquals(
            "XYZ789",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
    }

    @Test
    fun f3_legacyPhantomOwner_sentinelHidden() {
        prefs().edit()
            .putString("kept_notice_code", "ABC234")
            .putString("kept_notice_user_id", "a/b")
            .putLong("kept_notice_at_millis", now - 1_000)
            .commit()
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a/b", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "", now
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
        // Clipboard-moment membership/code recheck.
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "ABC234",
                preparedCode = "ABC234"
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "XYZ789",
                preparedCode = "ABC234"
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedNotMember,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = false,
                currentCode = "ABC234",
                preparedCode = "ABC234"
            )
        )
    }
}
