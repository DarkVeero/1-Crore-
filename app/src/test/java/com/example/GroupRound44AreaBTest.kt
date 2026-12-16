package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.InviteLink
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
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
 * Round 44 Area B regression tests.
 * F1) Kept-notice code canonicalized on read (set
 *     + legacy slot): exact dedupe/clear/consume,
 *     no padded toast, no stale notice after join.
 * F2) Dismissal prune judges the uid by trimmed
 *     span (kept-notice parity), so a padded-uid
 *     entry active on read survives mark/read-prune
 *     whole-set writes; retained entry canonical.
 * Audit) Pending peek returns canonical; write-side
 *     uid past the real-uid bound stores no doomed
 *     kept/dismissal entry.
 * Khas) Copy = POORA link, proven-published exact
 *     code only, chip "Invite link · CODE".
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound44AreaBTest {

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

    // ---- F1 kept-notice canonical read ----

    @Test
    fun f1_consume_paddedLowercaseReturnsExactCode() {
        seedKeptEntries(" abc234 |userA|${now - 1_000}")
        // Toast text gets the exact code, no spaces.
        assertEquals(
            "ABC234",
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
    fun f1_dedupe_caseVariantsOneNoticeNoCapCrowd() {
        // abc234 + ABC234 are ONE notice; with three
        // other distinct codes the per-owner cap (4)
        // keeps all four distinct notices.
        seedKeptEntries(
            "abc234|userA|${now - 5_000}",
            "XYZ789|userA|${now - 4_000}",
            "DEF456|userA|${now - 3_000}",
            "GHI789|userA|${now - 2_000}",
            "ABC234|userA|${now - 1_000}"
        )
        val consumed = mutableListOf<String>()
        repeat(5) {
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )?.let { consumed += it }
        }
        assertEquals(4, consumed.size)
        assertEquals(
            setOf("ABC234", "XYZ789", "DEF456", "GHI789"),
            consumed.toSet()
        )
    }

    @Test
    fun f1_clearKept_clearsLowercaseStoredOtherStays() {
        // clearKeptInviteNotice reads on system time,
        // so seed/consume relative to it.
        val realNow = System.currentTimeMillis()
        seedKeptEntries(
            "abc234|userA|${realNow - 1_000}",
            "abc234|userB|${realNow - 1_000}"
        )
        PendingInviteStore.clearKeptInviteNotice(
            context, "ABC234", "userA"
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", realNow
            )
        )
        assertEquals(
            "ABC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", realNow
            )
        )
    }

    @Test
    fun f1_saveSuccess_clearsLowercaseAndUnboundNotice() {
        seedKeptEntries(
            "abc234|userA|${now - 1_000}",
            " abc234 ||${now - 1_000}",
            "abc234|userB|${now - 1_000}"
        )
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "ABC234", "userA", now
            )
        )
        // No stale "enter manually" toast after join
        // for the saver or the unbound entry; the
        // other account's notice survives exact.
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        assertEquals(
            "ABC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
    }

    @Test
    fun f1_legacySlot_paddedLowercaseCanonical() {
        prefs().edit()
            .putString("kept_notice_code", " abc234 ")
            .putString("kept_notice_user_id", " userA ")
            .putLong("kept_notice_at_millis", now - 1_000)
            .commit()
        assertEquals(
            "ABC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        // Legacy clear path too.
        resetPrefs()
        prefs().edit()
            .putString("kept_notice_code", "abc234")
            .putString("kept_notice_user_id", "userA")
            .putLong("kept_notice_at_millis", now - 1_000)
            .commit()
        PendingInviteStore.clearKeptInviteNotice(
            context, "ABC234", "userA"
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
    }

    @Test
    fun f1_legacyOwnerPastUidBound_hiddenNotClaimable() {
        val longOwner = "u".repeat(129)
        prefs().edit()
            .putString("kept_notice_code", "ABC234")
            .putString("kept_notice_user_id", longOwner)
            .putLong("kept_notice_at_millis", now - 1_000)
            .commit()
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, longOwner, now
            )
        )
        // Not an unbound notice the next account claims.
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
    }

    // ---- F2 dismissal padded-uid prune ----

    @Test
    fun f2_paddedUid_activeAndSurvivesPruneCanonical() {
        val uid = "u".repeat(29)
        // Raw uid part is 129 chars (> 128 raw gate),
        // trimmed uid is a real 29-char uid.
        val entry = "ABC234|" + " ".repeat(100) + uid +
            "|${now - 1_000}"
        assertTrue(
            isClipboardDismissalActive(
                setOf(entry), "ABC234", uid, now
            )
        )
        val pruned = PendingInviteStore
            .prunedClipboardDismissals(setOf(entry), now)
        assertEquals(
            setOf("ABC234|$uid|${now - 1_000}"), pruned
        )
        assertTrue(
            isClipboardDismissalActive(
                pruned, "ABC234", uid, now
            )
        )
    }

    @Test
    fun f2_markWholeSetWrite_keepsPaddedUidEntry() {
        val uid = "u".repeat(29)
        seedDismissals(
            " abc234 |" + " ".repeat(100) + uid +
                "|${now - 1_000}"
        )
        PendingInviteStore.markClipboardDismissed(
            context, "XYZ789", uid, now
        )
        // Padded entry healed canonical, not erased;
        // prompt does not repeat for ABC234.
        assertTrue(
            "ABC234|$uid|${now - 1_000}" in storedDismissals()
        )
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", uid, now
            )
        )
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "XYZ789", uid, now
            )
        )
    }

    @Test
    fun f2_readPruneOversized_keepsPaddedUidEntry() {
        val uid = "u".repeat(29)
        val expired = (0 until 300).map {
            "ZZZ999|user$it|${now - 8L * 24 * 3600 * 1000}"
        }
        seedDismissals(
            *expired.toTypedArray(),
            "ABC234|" + " ".repeat(100) + uid + "|${now - 1_000}"
        )
        // Oversized set: read prunes + rewrites whole
        // set; the live padded entry must survive it.
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", uid, now
            )
        )
        assertTrue(
            "ABC234|$uid|${now - 1_000}" in storedDismissals()
        )
        assertTrue(storedDismissals().size <= 256)
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", uid, now
            )
        )
    }

    @Test
    fun f2_storedUidSpanJudge_boundedParity() {
        assertEquals("userA", boundedStoredUidOrNull("  userA  "))
        assertEquals("", boundedStoredUidOrNull("   "))
        // Round 50 Area B F3: internal space is
        // outside the one uid shape — no uid.
        assertNull(boundedStoredUidOrNull(" a b "))
        assertEquals(
            "u".repeat(29),
            boundedStoredUidOrNull(
                " ".repeat(100) + "u".repeat(29)
            )
        )
        assertEquals(
            "u".repeat(128),
            boundedStoredUidOrNull("u".repeat(128))
        )
        // Trimmed past the real-uid bound: no uid.
        assertNull(boundedStoredUidOrNull("u".repeat(129)))
        assertNull(
            boundedStoredUidOrNull(" " + "u".repeat(129) + " ")
        )
        // Mega raw part rejected on length, never
        // trim-scanned whole.
        assertNull(
            boundedStoredUidOrNull(" ".repeat(100_000) + "uid")
        )
    }

    @Test
    fun f2_trimmedUidPastBound_inactiveAndPruned() {
        val longUid = "u".repeat(129)
        val entry = "ABC234|$longUid|${now - 1_000}"
        // Active and prune agree: not a real uid.
        assertFalse(
            isClipboardDismissalActive(
                setOf(entry), "ABC234", longUid, now
            )
        )
        assertTrue(
            PendingInviteStore.prunedClipboardDismissals(
                setOf(entry), now
            ).isEmpty()
        )
    }

    // ---- Audit siblings ----

    @Test
    fun audit_peekClaim_returnsCanonicalCode() {
        prefs().edit()
            .putString("pending_code", " abc234 ")
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "")
            .commit()
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(context, "userA", now + 1)
        )
        assertEquals(
            "userA",
            prefs().getString("pending_bound_user_id", null)
        )
        // Exact caller compares now agree with the
        // canonical clipboard-extracted code.
        assertEquals(
            InviteLink.extractCodeFromClipboardText("ABC234"),
            PendingInviteStore.peek(context, "userA", now + 2)
        )
    }

    @Test
    fun audit_markPastUidBound_storesNothingKeepsOthers() {
        seedDismissals("ABC234|userA|${now - 1_000}")
        PendingInviteStore.markClipboardDismissed(
            context, "XYZ789", "u".repeat(129), now
        )
        assertEquals(
            setOf("ABC234|userA|${now - 1_000}"),
            storedDismissals()
        )
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "userA", now
            )
        )
    }

    @Test
    fun audit_keptSavePastUidBound_noDoomedNotice() {
        seedKeptEntries("DEF456|userB|${now - 1_000}")
        prefs().edit()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "userA")
            .commit()
        val longUid = "u".repeat(129)
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", longUid, now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, longUid, now
            )
        )
        // Existing live notice not crowded out.
        assertEquals(
            "DEF456",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
    }

    // ---- Khas full-link copy ----

    @Test
    fun khas_copyIsFullLinkExactCodeOnlyChipLabel() {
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
    }
}
