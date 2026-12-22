package com.example

import com.example.groups.InviteLink
import com.example.qa.LocalDataSync
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AreaCRound66Test {

    @Test
    fun paddedIdCollisionIsDetected() {
        assertTrue(LocalDataSync.hasIdCollision(listOf("x"), listOf(" x ")))
        assertTrue(LocalDataSync.hasIdCollision(listOf(" x "), listOf("x")))
        assertTrue(LocalDataSync.hasIdCollision(listOf("x"), listOf("\u00A0x\u200B")))
        assertFalse(LocalDataSync.hasIdCollision(listOf("x"), listOf("y")))
        assertFalse(LocalDataSync.hasIdCollision(emptyList(), listOf("x")))
    }

    @Test
    fun urduOnlyQaRowGetsFindableQuestionAndAnswer() {
        val qa = LocalDataSync.parseQaArray(
            JSONArray(
                """[{"id":"q1","questionUr":"سوال","answerEn":"Answer"}]"""
            )
        )
        assertEquals(1, qa.size)
        assertEquals("سوال", qa[0].question)
        assertEquals("Answer", qa[0].answer)
    }

    @Test
    fun khasInviteLinkIsFullLink() {
        assertEquals(
            "https://gen-lang-client-0318050933.firebaseapp.com/join/ABC123",
            InviteLink.buildInviteLink("ABC123")
        )
    }
}
