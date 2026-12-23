package com.example

import com.example.groups.GroupLogic
import com.example.groups.InviteLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fix 163 (owner phone verdict 23 Dec 2026): bare code
 * paste joined, invite LINK paste answered
 * "Invalid code". Root: MainViewModel.onJoinGroupByCode
 * ran normalizeInviteCode on the raw box input, turning
 * the link into one long alphanumeric garbage string;
 * the repository extract then saw no link. The VM now
 * extracts at entry. These tests lock the exact owner
 * path: full link -> extract -> valid six-char code,
 * and document why normalize-first can never work.
 */
class JoinLinkPasteFix163Test {

    private val ownerLink =
        "https://gen-lang-client-0318050933.firebaseapp.com/join/SLGABG"

    @Test
    fun fullLinkPaste_extractsToValidCode() {
        val code = GroupLogic.extractInviteCodeInput(ownerLink)
        assertEquals("SLGABG", code)
        assertTrue(InviteLink.isValidInviteCode(code))
    }

    @Test
    fun normalizeFirst_destroyedTheLink() {
        // The old VM step: normalize the raw link.
        val mangled = GroupLogic.normalizeInviteCode(ownerLink)
        assertFalse(InviteLink.isValidInviteCode(mangled))
        // And the repository extract could not recover it.
        assertFalse(
            InviteLink.isValidInviteCode(
                GroupLogic.extractInviteCodeInput(mangled)
            )
        )
    }

    @Test
    fun bareCodeAndShareMessage_stillResolve() {
        assertEquals(
            "SLGABG",
            GroupLogic.extractInviteCodeInput("slgabg")
        )
        assertEquals(
            "SLGABG",
            GroupLogic.extractInviteCodeInput(
                "Join my group: $ownerLink"
            )
        )
        assertEquals(
            "SLGABG",
            GroupLogic.extractInviteCodeInput("$ownerLink/")
        )
    }
}
