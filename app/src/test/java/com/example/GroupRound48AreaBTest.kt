package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.groups.ShareInviteOutcome
import com.example.groups.boundedActorIsSignedOut
import com.example.groups.boundedPendingActorUid
import com.example.groups.isClipboardDismissalActive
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
 * Round 48 Area B regression tests.
 * F1) Share name fake separator: the Round 47
 *     split-code label knew only the hyphen, so
 *     "Invite Code: FAKE_12" / "FAKE.12" /
 *     "FAKE/12" / "FAKE–12" (en dash) and the
 *     bare "Code: FAKE_12" stayed visible above
 *     the real code line, and a hyphen-split
 *     code in a URL ("evil.com/join/FAKE-12",
 *     "evil.com/join?code=FAKE-12") missed the
 *     [a-z0-9]{6} token while WhatsApp linkified
 *     it whole and normalize strips the
 *     punctuation back to FAKE12. The label
 *     split now takes - _ . / – — − and the URL
 *     token the hyphen split, both exactly six
 *     alphanumerics; legit separated words
 *     ("well-known") stay byte-identical.
 * F2) Mega-whitespace actor: the signed-out
 *     gates read the raw actor with isBlank(),
 *     so a 257-space actor — blank raw, past
 *     the 256 padded-id bound, blank-as-invalid
 *     at the actor judge — aliased to signed
 *     out: it consumed/cleared the unbound
 *     kept notice, matched the unbound
 *     dismissal, and its save replaced/cleared
 *     unbound notices (and a mega actor was
 *     blank-scanned whole). Signed out is now
 *     bounded blank (raw <= 256 and blank);
 *     larger is an invalid actor.
 * Khas) Copy = POORA link, proven-published
 *     exact code only, chip "Invite link · CODE".
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound48AreaBTest {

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
        id: String = "grp_r48b",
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

    // ---- F1 share name fake separator ----

    @Test
    fun f1_shareName_labelSeparatorsStripped() {
        for (fake in listOf(
            "Invite Code: FAKE_12",
            "Invite Code: FAKE.12",
            "Invite Code: FAKE/12",
            "Invite Code: FAKE–12",
            "Invite Code: FAKE—12",
            "Invite Code: FAKE−12",
            "Invite Code: FAKE-12",
            "Code: FAKE_12",
            "Code: FAKE.12",
            "Code: FAKE/12",
            "Code: FAKE–12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        // Any split point, either label.
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Invite Code: F_AKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Invite Code: FAKE1/2 Halqa"
            )
        )
        assertEquals(
            "Durood",
            GroupLogic.sanitizeShareGroupName(
                "Code: ABC.234 Durood"
            )
        )
        assertEquals(
            "Halqa Durood",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Code: FAKE_12 Durood"
            )
        )
    }

    @Test
    fun f1_shareName_urlHyphenSplitStripped() {
        for (fake in listOf(
            "evil.com/join/FAKE-12",
            "evil.com/join?code=FAKE-12",
            "www.evil.com/join/?code=FAKE-12",
            "https://evil.com/join/FAKE-12",
            "onecrore://join/FAKE-12",
            "onecrore://join?code=FAKE-12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/join/ABC-234"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Join: evil.com/join?x=1&code=FAKE-12 Halqa"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "https://evil.com/join/?code=FAKE-12 Halqa"
            )
        )
    }

    @Test
    fun f1_shareName_legitPreserved() {
        for (name in listOf(
            "Halqa",
            "Invite Code Study Circle",
            "Invite Code: well-known",
            "Invite Code: well.known",
            "Invite Code: my_group",
            "Invite Code: check-in",
            "Invite Code: FAKE-123",
            "Invite Code: FAKE.12.34",
            "Join Durood Group",
            "evil.com/join/well-known",
            "evil.com/join?code=well-known",
            "evil.com/join/FAKE-123",
            "example.com/about?code=FAKE-12",
            // Round 57 Area B: join-us is a
            // route segment now and strips
            // (GroupRound57AreaBTest); the
            // non-route twin still stays.
            "example.com/about-us?code=FAKE-12"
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
                    name = "evil.com/join/FAKE-12 " +
                        "Invite Code: FAKE_12"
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

    // ---- F2 mega-whitespace actor ----

    @Test
    fun f2_signedOutJudge_boundedBlank() {
        assertTrue(boundedActorIsSignedOut(""))
        assertTrue(boundedActorIsSignedOut("   "))
        assertTrue(boundedActorIsSignedOut(" ".repeat(256)))
        // Past the padded-id bound the actor judge
        // reads blank-as-invalid; signed out must
        // not alias it, however blank the raw is.
        assertFalse(boundedActorIsSignedOut(" ".repeat(257)))
        assertFalse(
            boundedActorIsSignedOut(" ".repeat(100_000))
        )
        assertFalse(boundedActorIsSignedOut("userA"))
        assertFalse(boundedActorIsSignedOut(" userA "))
        assertFalse(boundedActorIsSignedOut("a|b"))
        assertEquals(
            "",
            boundedPendingActorUid(" ".repeat(257))
        )
    }

    @Test
    fun f2_megaWhitespace_cannotConsumeOrClearUnboundKept() {
        prefs().edit()
            .putStringSet(
                "kept_notice_entries",
                setOf("ABC234||${now - 1_000}")
            )
            .commit()
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, " ".repeat(257), now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, " ".repeat(100_000), now
            )
        )
        PendingInviteStore.clearKeptInviteNotice(
            context, "ABC234", " ".repeat(257)
        )
        // The unbound notice survives for its real
        // claimer.
        assertEquals(
            "ABC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
        // Boundary: 256 spaces is still signed out
        // and claims the unbound notice.
        resetPrefs()
        prefs().edit()
            .putStringSet(
                "kept_notice_entries",
                setOf("ABC234||${now - 1_000}")
            )
            .commit()
        assertEquals(
            "ABC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, " ".repeat(256), now
            )
        )
    }

    @Test
    fun f2_megaWhitespace_dismissal() {
        val entries = setOf(
            "ABC234||${now - 1_000}",
            "ABC234|userA|${now - 1_000}"
        )
        // Mega-whitespace matches nothing, not even
        // the unbound dismissal.
        assertFalse(
            isClipboardDismissalActive(
                entries, "ABC234", " ".repeat(257), now
            )
        )
        assertFalse(
            isClipboardDismissalActive(
                entries, "ABC234", " ".repeat(100_000), now
            )
        )
        assertTrue(
            isClipboardDismissalActive(
                entries, "ABC234", " ".repeat(256), now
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
        // Mark stores nothing for it either.
        PendingInviteStore.markClipboardDismissed(
            context, "ABC234", " ".repeat(257), now
        )
        assertTrue(
            prefs().getStringSet(
                "dismissed_clipboard_entries", emptySet()
            ).orEmpty().isEmpty()
        )
    }

    @Test
    fun f2_megaWhitespace_saveReplaceKeepsUnboundNotice() {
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
                context, "XYZ789", " ".repeat(257), now
            )
        )
        // No notice written for the invalid actor,
        // and the unbound notice was not replaced
        // (erased) by its blank reading.
        assertEquals(
            setOf("DEF456||${now - 1_000}"),
            prefs().getStringSet(
                "kept_notice_entries", emptySet()
            ).orEmpty()
        )
        assertEquals(
            "ABC234", prefs().getString("pending_code", null)
        )
        assertEquals(
            "userA",
            prefs().getString("pending_bound_user_id", null)
        )
    }

    @Test
    fun f2_megaWhitespace_saveClearKeepsUnboundNotice() {
        // A successful save by a mega-whitespace
        // actor stores unbound and clears no
        // unbound notice.
        prefs().edit()
            .putStringSet(
                "kept_notice_entries",
                setOf("ABC234||${now - 1_000}")
            )
            .commit()
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "ABC234", " ".repeat(257), now
            )
        )
        assertEquals(
            "",
            prefs().getString("pending_bound_user_id", null)
        )
        assertEquals(
            setOf("ABC234||${now - 1_000}"),
            prefs().getStringSet(
                "kept_notice_entries", emptySet()
            ).orEmpty()
        )
        // Boundary: a truly signed-out save (256
        // spaces) still clears its unbound notice.
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "ABC234", " ".repeat(256), now
            )
        )
        assertTrue(
            prefs().getStringSet(
                "kept_notice_entries", emptySet()
            ).orEmpty().isEmpty()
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
