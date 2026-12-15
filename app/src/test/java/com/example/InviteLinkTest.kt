package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupType
import com.example.groups.InviteLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InviteLinkTest {

    @Test
    fun buildInviteLink_usesFirebaseHostAndNormalizedCode() {
        assertEquals(
            "https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8",
            InviteLink.buildInviteLink(" gv2-hh8 ")
        )
    }

    @Test
    fun extractCodeFromUri_httpsJoinLink() {
        assertEquals(
            "GV2HH8",
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8"
            )
        )
        assertEquals(
            "7UXRWG",
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/7uxrwg?x=1"
            )
        )
    }

    @Test
    fun extractCodeFromUri_customScheme() {
        assertEquals("GV2HH8", InviteLink.extractCodeFromUri("onecrore://join/GV2HH8"))
    }

    @Test
    fun extractCodeFromUri_rejectsAuthAndForeignLinks() {
        // Email verification links must never be treated as invites.
        assertNull(
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/verify-email?oobCode=abc123"
            )
        )
        assertNull(
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/__/auth/action?mode=verifyEmail&oobCode=abc123"
            )
        )
        assertNull(InviteLink.extractCodeFromUri("https://example.com/join/GV2HH8"))
        assertNull(InviteLink.extractCodeFromUri(null))
        assertNull(InviteLink.extractCodeFromUri(""))
        assertNull(
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/"
            )
        )
    }

    @Test
    fun extractCodeFromClipboardText_linkOrBareCodeOnly() {
        assertEquals(
            "GV2HH8",
            InviteLink.extractCodeFromClipboardText(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8"
            )
        )
        assertEquals("GV2HH8", InviteLink.extractCodeFromClipboardText("GV2HH8"))
        // Random clipboard text never matches.
        assertNull(InviteLink.extractCodeFromClipboardText("Assalamualaikum bhai, kal milte hain"))
        assertNull(InviteLink.extractCodeFromClipboardText("12345678901"))
        assertNull(InviteLink.extractCodeFromClipboardText(null))
    }

    @Test
    fun shareMessage_linkFirstCodeFallback_andPastedMessageExtractsCode() {
        val group = GroupItem(
            id = "grp_link",
            name = "Sixth Year",
            inviteCode = "GV2HH8",
            type = GroupType.MAIN_DUROOD,
            creatorUserId = "creator_1",
            members = emptyList()
        )
        val message = GroupLogic.buildMergedWhatsAppInviteMessage(group)
        assertTrue(message.contains("Sixth Year"))
        assertTrue(
            message.contains(
                "Join: https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8"
            )
        )
        assertTrue(message.contains("Invite Code: GV2HH8"))
        assertFalse(message.contains("DarkVeero"))
        // Whole pasted share message in the manual join box still works.
        assertEquals("GV2HH8", GroupLogic.extractInviteCodeInput(message))
        assertEquals(
            "GV2HH8",
            GroupLogic.extractInviteCodeInput(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8"
            )
        )
    }
}
