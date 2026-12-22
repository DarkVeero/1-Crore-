package com.example

import com.google.android.gms.tasks.Tasks
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.FirebaseUserMetadata
import com.google.firebase.auth.GetTokenResult
import com.google.firebase.auth.auth
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic

/**
 * Test-only signed-in auth seed (round-2 triage, 22 Dec 2026).
 *
 * The strict actor fence (GroupManager.actorStillSignedIn,
 * MainViewModel.groupActorStillCurrent, WidgetAndFloatingBridge
 * verified identity) reads `Firebase.auth.currentUser?.uid` and
 * refuses signed-out. Robolectric has no signed-in user, so every
 * pre-fence test that acts as a harness user failed at the fence
 * before reaching the logic under test.
 *
 * [signIn] makes `Firebase.auth.currentUser.uid == uid` for the
 * rest of the test, without touching app code:
 *
 * - FirebaseApp already initialised (ExampleRobolectricTest):
 *   a MockK [FirebaseUser] is reflection-seeded into the real
 *   [FirebaseAuth] instance's single FirebaseUser-typed field
 *   (`getCurrentUser()` is a plain field return in
 *   firebase-auth 24.2.0, verified against the AAR), so
 *   `Firebase.auth`, `FirebaseAuth.getInstance()` and auth-state
 *   listeners all see the same user. Registered listeners are
 *   notified, mirroring a real sign-in.
 * - No FirebaseApp (GroupRound*AreaBTest classes never init one,
 *   and initialising it would also wake Firestore): the
 *   `Firebase.auth` ktx extension (facade
 *   `com.google.firebase.auth.AuthKt`) is static-mocked to a
 *   MockK [FirebaseAuth] whose currentUser is the seeded user.
 *   Its addAuthStateListener fires immediately and signOut()
 *   clears + notifies, like the real thing.
 *
 * Call [signIn] again mid-test to switch account. [signOut]
 * returns to signed-out while keeping the seam installed.
 * [clear] (wire into @After, and @Before for leak-proofing)
 * removes the seed and any static mock so passing tests that
 * expect signed-out are never affected.
 *
 * The seeded user's getIdToken() fails fast (no token), so
 * cloud paths classify offline instead of hanging on await().
 */
object TestAuthSeed {

    /** GroupRound* harness actor. */
    const val DEFAULT_UID = "a"

    private var staticMockInstalled = false
    private var mockAuth: FirebaseAuth? = null
    private var currentUser: FirebaseUser? = null
    private val listeners = mutableListOf<FirebaseAuth.AuthStateListener>()

    @Synchronized
    fun signIn(uid: String = DEFAULT_UID) {
        require(uid.isNotBlank()) { "TestAuthSeed uid must not be blank" }
        val user = fakeUser(uid)
        currentUser = user
        if (firebaseAppInitialised()) {
            seedRealAuth(user)
            notifyRealListeners()
        } else {
            installStaticMock()
            notifyMockListeners()
        }
    }

    @Synchronized
    fun signOut() {
        currentUser = null
        if (firebaseAppInitialised()) {
            seedRealAuth(null)
            notifyRealListeners()
        } else if (staticMockInstalled) {
            notifyMockListeners()
        }
    }

    @Synchronized
    fun clear() {
        currentUser = null
        listeners.clear()
        if (staticMockInstalled) {
            runCatching { unmockkStatic(AUTH_KT_FACADE) }
            staticMockInstalled = false
            mockAuth = null
        }
        if (firebaseAppInitialised()) {
            seedRealAuth(null)
        }
    }

    private fun firebaseAppInitialised(): Boolean =
        runCatching { FirebaseApp.getInstance() }.isSuccess

    private fun installStaticMock() {
        if (staticMockInstalled) return
        val auth = mockk<FirebaseAuth>(relaxed = true)
        every { auth.currentUser } answers { currentUser }
        every { auth.addAuthStateListener(any()) } answers {
            val listener = firstArg<FirebaseAuth.AuthStateListener>()
            synchronized(listeners) { listeners += listener }
            listener.onAuthStateChanged(auth)
        }
        every { auth.removeAuthStateListener(any()) } answers {
            synchronized(listeners) {
                listeners -= firstArg<FirebaseAuth.AuthStateListener>()
            }
        }
        every { auth.signOut() } answers { signOut() }
        mockAuth = auth
        mockkStatic(AUTH_KT_FACADE)
        every { Firebase.auth } returns auth
        staticMockInstalled = true
    }

    private fun notifyMockListeners() {
        val auth = mockAuth ?: return
        val snapshot = synchronized(listeners) { listeners.toList() }
        snapshot.forEach { runCatching { it.onAuthStateChanged(auth) } }
    }

    private fun realAuth(): FirebaseAuth? =
        runCatching { FirebaseAuth.getInstance() }.getOrNull()

    private fun seedRealAuth(user: FirebaseUser?) {
        val auth = realAuth() ?: return
        // firebase-auth 24.2.0: exactly one FirebaseUser-typed
        // field (zzh); getCurrentUser() returns it directly.
        val field = FirebaseAuth::class.java.declaredFields
            .singleOrNull { it.type == FirebaseUser::class.java }
            ?: error(
                "TestAuthSeed: FirebaseAuth currentUser field " +
                    "not found (firebase-auth internals changed?)"
            )
        field.isAccessible = true
        field.set(auth, user)
    }

    private fun notifyRealListeners() {
        val auth = realAuth() ?: return
        val field = FirebaseAuth::class.java.declaredFields
            .singleOrNull {
                it.genericType.toString()
                    .contains("FirebaseAuth\$AuthStateListener")
            } ?: return
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val registered =
            field.get(auth) as? List<FirebaseAuth.AuthStateListener>
                ?: return
        registered.toList().forEach {
            runCatching { it.onAuthStateChanged(auth) }
        }
    }

    private fun fakeUser(uid: String): FirebaseUser {
        val metadata = mockk<FirebaseUserMetadata>(relaxed = true)
        every { metadata.creationTimestamp } returns 1_700_000_000_000L
        every { metadata.lastSignInTimestamp } returns 1_700_000_000_000L
        val user = mockk<FirebaseUser>(relaxed = true)
        every { user.uid } returns uid
        every { user.email } returns "$uid@test.local"
        every { user.displayName } returns uid
        every { user.photoUrl } returns null
        every { user.phoneNumber } returns null
        every { user.tenantId } returns null
        every { user.providerId } returns "firebase"
        every { user.isAnonymous } returns false
        every { user.isEmailVerified } returns true
        every { user.providerData } returns emptyList()
        every { user.metadata } returns metadata
        every { user.getIdToken(any()) } returns Tasks.forException<GetTokenResult>(
            IllegalStateException("TestAuthSeed: no ID token in tests")
        )
        return user
    }

    private const val AUTH_KT_FACADE = "com.google.firebase.auth.AuthKt"
}
