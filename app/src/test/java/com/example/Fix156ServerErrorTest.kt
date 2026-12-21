package com.example

import com.example.groups.GroupRepository
import com.google.firebase.firestore.FirebaseFirestoreException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Fix 156 (21 Dec 2026): server refusals must not be masked as
// "Couldn't reach the server". Written, not run here (Gradle/Java
// TCP blocked in this cell; CI runs assembleRelease only).
@RunWith(RobolectricTestRunner::class)
class Fix156ServerErrorTest {

    @Test
    fun permissionDeniedIsNamed() {
        val msg = GroupRepository.groupServerErrorMessage(
            FirebaseFirestoreException.Code.PERMISSION_DENIED
        )
        assertTrue(msg.contains("permissions"))
    }

    @Test
    fun quotaIsNamed() {
        val msg = GroupRepository.groupServerErrorMessage(
            FirebaseFirestoreException.Code.RESOURCE_EXHAUSTED
        )
        assertTrue(msg.contains("daily limit"))
    }

    @Test
    fun unauthenticatedIsNamed() {
        val msg = GroupRepository.groupServerErrorMessage(
            FirebaseFirestoreException.Code.UNAUTHENTICATED
        )
        assertTrue(msg.contains("Sign-in expired"))
    }

    @Test
    fun unavailableAndNullKeepReachabilityLine() {
        val expected = "Couldn't reach the server — showing the saved copy."
        assertEquals(
            expected,
            GroupRepository.groupServerErrorMessage(
                FirebaseFirestoreException.Code.UNAVAILABLE
            )
        )
        assertEquals(
            expected,
            GroupRepository.groupServerErrorMessage(null)
        )
    }
}
