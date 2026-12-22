package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupRepository
import com.example.groups.InviteLink
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.groups.ShareInviteOutcome
import com.example.groups.boundedStoredUidOrNull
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
 * Round 45 Area B regression tests.
 * P3) Separator '|' in a uid doomed every joined
 *     store: markClipboardDismissed stored
 *     "ABC234|a|b|now" (split 4, never active,
 *     prune drops it), a kept-notice save for actor
 *     "a|b" lost the notice on the next read, and a
 *     legacy kept owner "a|b" encoded doomed while
 *     the write removed its legacy keys. The stored
 *     judge and both write judges now reject '|'
 *     (and a newline, the beyond-scan preservation
 *     separator) in the uid span: mark/kept store
 *     nothing, legacy owner reads sentinel-hidden.
 * Audit) Other separator-joined fields in
 *     InviteLink: code is canonical [A-Z0-9]{6} and
 *     stamp a Long at every encode site, so neither
 *     carries a separator; stored code/stamp
 *     separator shapes never activate. The pending
 *     slot is separate keys, never joined/split, so
 *     its bound uid is unchanged.
 * Khas) Copy = POORA link, proven-published exact
 *     code only, chip "Invite link · CODE".
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound45AreaBTest {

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

    private fun seedKeptEntries(vararg entries: String) {
        prefs().edit()
            .putStringSet("kept_notice_entries", entries.toSet())
            .commit()
    }

    private fun storedKeptEntries(): Set<String> =
        prefs().getStringSet(
            "kept_notice_entries", emptySet()
        ).orEmpty()

    private fun seedDismissals(vararg entries: String) {
        prefs().edit()
            .putStringSet(
                "dismissed_clipboard_entries", entries.toSet()
            )
            .commit()
    }

    private fun storedDismissals(): Set<String> =
        prefs().getStringSet(
            "dismissed_clipboard_entries", emptySet()
        ).orEmpty()

    // ---- P3 stored-uid judge ----

    @Test
    fun p3_storedUidJudge_rejectsSeparatorInSpan() {
        assertNull(boundedStoredUidOrNull("a|b"))
        assertNull(boundedStoredUidOrNull(" a|b "))
        assertNull(boundedStoredUidOrNull("|"))
        assertNull(boundedStoredUidOrNull("a\nb"))
        assertNull(boundedStoredUidOrNull("a\rb"))
        assertNull(boundedStoredUidOrNull(" a\nb "))
        // Padding separators are trimmed, not span:
        // a padded real uid still judges canonical.
        assertEquals(
            "userA", boundedStoredUidOrNull("\n userA \r\n")
        )
        assertEquals("userA", boundedStoredUidOrNull("  userA  "))
        // Round 50 Area B F3: internal space is
        // outside the one uid shape — no uid.
        assertNull(boundedStoredUidOrNull(" a b "))
        assertEquals("", boundedStoredUidOrNull("   "))
        assertEquals(
            "u".repeat(128),
            boundedStoredUidOrNull("u".repeat(128))
        )
    }

    // ---- P3 dismissal mark stores nothing ----

    @Test
    fun p3_markSeparatorUid_storesNothingKeepsOthers() {
        seedDismissals("ABC234|userA|${now - 1_000}")
        PendingInviteStore.markClipboardDismissed(
            context, "XYZ789", "a|b", now
        )
        PendingInviteStore.markClipboardDismissed(
            context, "DEF456", " a|b ", now
        )
        PendingInviteStore.markClipboardDismissed(
            context, "GHI789", "a\nb", now
        )
        PendingInviteStore.markClipboardDismissed(
            context, "JKL012", "a\rb", now
        )
        // Nothing stored, nothing pruned away.
        assertEquals(
            setOf("ABC234|userA|${now - 1_000}"),
            storedDismissals()
        )
        // No aliasing onto either side of the '|'.
        assertFalse(
            PendingInviteStore.isClipboardDismissed(
                context, "XYZ789", "a|b", now
            )
        )
        assertFalse(
            PendingInviteStore.isClipboardDismissed(
                context, "XYZ789", "a", now
            )
        )
        assertFalse(
            PendingInviteStore.isClipboardDismissed(
                context, "XYZ789", "b", now
            )
        )
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "userA", now
            )
        )
        // A real uid still marks and reads back.
        PendingInviteStore.markClipboardDismissed(
            context, "XYZ789", "userA", now
        )
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "XYZ789", "userA", now
            )
        )
    }

    @Test
    fun p3_storedDoomedEntries_inactiveAndPruned() {
        // Pre-fix shapes already on disk: split-4 and
        // newline-owner entries never activate and
        // the prune drops them (no live dismissal is
        // lost — none was ever readable).
        val entries = setOf(
            "ABC234|a|b|${now - 1_000}",
            "XYZ789|a\nb|${now - 1_000}",
            "DEF456|a\rb|${now - 1_000}"
        )
        assertFalse(
            isClipboardDismissalActive(
                entries, "ABC234", "a|b", now
            )
        )
        assertFalse(
            isClipboardDismissalActive(
                entries, "XYZ789", "a\nb", now
            )
        )
        assertTrue(
            PendingInviteStore.prunedClipboardDismissals(
                entries, now
            ).isEmpty()
        )
    }

    // ---- P3 kept-notice save stores nothing ----

    @Test
    fun p3_keptSaveSeparatorActor_noDoomedNotice() {
        seedKeptEntries("DEF456|userB|${now - 1_000}")
        prefs().edit()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "userA")
            .commit()
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "a|b", now
            )
        )
        // Store-nothing: only the pre-existing live
        // notice is written back, no doomed entry.
        assertEquals(
            setOf("DEF456|userB|${now - 1_000}"),
            storedKeptEntries()
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a|b", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "b", now
            )
        )
        // Newline actor: same store-nothing verdict.
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "a\nb", now
            )
        )
        assertEquals(
            setOf("DEF456|userB|${now - 1_000}"),
            storedKeptEntries()
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a\nb", now
            )
        )
        // The other account's notice was not crowded
        // out or erased by either separator save.
        assertEquals(
            "DEF456",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
    }

    // ---- P3 legacy owner sentinel ----

    @Test
    fun p3_legacySeparatorOwner_sentinelHidden() {
        for (owner in listOf("a|b", " a|b ", "a\nb", "a\rb")) {
            resetPrefs()
            prefs().edit()
                .putString("kept_notice_code", "ABC234")
                .putString("kept_notice_user_id", owner)
                .putLong(
                    "kept_notice_at_millis", now - 1_000
                )
                .commit()
            // Hidden from its own (unreal) owner and
            // never claimable as an unbound notice.
            assertNull(
                PendingInviteStore.consumeKeptInviteNotice(
                    context, owner, now
                )
            )
            assertNull(
                PendingInviteStore.consumeKeptInviteNotice(
                    context, "userB", now
                )
            )
            // Migrated as a parseable sentinel entry;
            // legacy keys removed by that write, and
            // the entry survives the next read whole
            // instead of splitting in 4 and vanishing.
            assertFalse(prefs().contains("kept_notice_code"))
            assertEquals(
                setOf(
                    "ABC234|\u0000corrupt-owner|${now - 1_000}"
                ),
                storedKeptEntries()
            )
            assertNull(
                PendingInviteStore.consumeKeptInviteNotice(
                    context, "userB", now
                )
            )
            assertEquals(
                setOf(
                    "ABC234|\u0000corrupt-owner|${now - 1_000}"
                ),
                storedKeptEntries()
            )
        }
    }

    @Test
    fun p3_keptStoredSeparatorEntries_droppedOtherStays() {
        seedKeptEntries(
            "ABC234|a\nb|${now - 1_000}",
            "XYZ789|a|b|${now - 1_000}",
            "DEF456|userB|${now - 1_000}"
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a\nb", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "a|b", now
            )
        )
        assertEquals(
            "DEF456",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
    }

    // ---- Audit: code / stamp separator shapes ----

    @Test
    fun audit_codeAndStampSeparators_neverActivate() {
        // Code/stamp are canonical/Long at every
        // encode site; separator shapes on disk are
        // corrupt and never match a live entry.
        val entries = setOf(
            "ABC|234|userA|${now - 1_000}",
            "ABC\n234|userA|${now - 1_000}",
            "ABC234|userA|123|456",
            "ABC234|userA|${now - 1_000}\n1"
        )
        assertFalse(
            isClipboardDismissalActive(
                entries, "ABC234", "userA", now
            )
        )
        assertTrue(
            PendingInviteStore.prunedClipboardDismissals(
                entries, now
            ).isEmpty()
        )
        // A separator code is not a code at all on
        // the write side either.
        assertEquals(
            PendingInviteSaveResult.INVALID,
            PendingInviteStore.save(
                context, "ABC|234", "userA", now
            )
        )
        PendingInviteStore.markClipboardDismissed(
            context, "ABC\n234", "userA", now
        )
        assertTrue(storedDismissals().isEmpty())
    }

    @Test
    fun audit_keptStampSeparator_healsFreshNotLost() {
        // Kept-notice corrupt stamp reads fresh (the
        // Round 35 treatment) and re-encodes as a
        // Long; a separator code entry is dropped.
        seedKeptEntries(
            "ABC\n234|userA|${now - 1_000}",
            "XYZ789|userA|123\n456"
        )
        assertEquals(
            "XYZ789",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
    }

    @Test
    fun audit_pendingSlotSeparateKeys_boundUidUnchanged() {
        // Round 47 Area B F2 superseded the Round 45 audit: a
        // separator-carrying actor uid is no account at all.
        // The pending slot is separate keys, but the binding
        // judge now refuses to bind to such an actor — the
        // save lands UNBOUND, the separator actor cannot claim
        // or hide it, and a real account claims it normally.
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "ABC234", "a|b", now
            )
        )
        assertEquals(
            "",
            prefs().getString("pending_bound_user_id", null)
        )
        // Unbound: readable, but the separator actor's peek
        // binds nothing.
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(context, "a|b", now + 1)
        )
        assertEquals(
            "",
            prefs().getString("pending_bound_user_id", null)
        )
        // A real account claims and binds it; then the
        // separator actor is hidden from it like anyone else.
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(context, "userB", now + 1)
        )
        assertEquals(
            "userB",
            prefs().getString("pending_bound_user_id", null)
        )
        assertNull(
            PendingInviteStore.peek(context, "a|b", now + 1)
        )
        PendingInviteStore.clear(context, "ABC234", "userB")
        assertNull(
            PendingInviteStore.peek(context, "userB", now + 2)
        )
        // Newline actor: same unbound save.
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "XYZ789", "a\nb", now
            )
        )
        assertEquals(
            "",
            prefs().getString("pending_bound_user_id", null)
        )
        assertEquals(
            "XYZ789",
            PendingInviteStore.peek(context, "a\nb", now + 1)
        )
    }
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
        // Zero code-only / dead-link paths.
        assertNull(extractCopyableInviteLink("abc234"))
        assertNull(extractCopyableInviteLink(" ABC234 "))
        assertNull(extractCopyableInviteLink("ABC-234"))
        assertNull(extractCopyableInviteLink(""))
        // Proven-published only copies.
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
        assertEquals(
            CopyInviteLinkOutcome.BlockedCollision,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome =
                    ShareInviteOutcome.BlockedCollision
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedNotMember,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome =
                    ShareInviteOutcome.BlockedNotMember
            )
        )
    }
}
