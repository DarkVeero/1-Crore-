package com.example.ui.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.Credential
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.example.floating.FloatingCounterManager
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.notifications.ReminderScheduler
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.google.firebase.Firebase
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

internal const val GOOGLE_CREDENTIAL_TIMEOUT_MS = 15_000L
internal const val GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MS = 30_000L
internal const val EMAIL_AUTH_TIMEOUT_MS = 15_000L

// Interactive sign-in: the Google account sheet is USER-paced — the user may
// take a while to pick an account, and on a slow phone/network the sheet +
// token round-trip routinely exceeds 15s. The old 15s guillotine cancelled
// the request while the sheet was still open, so the sheet vanished mid-pick
// and the user saw "sign in canceled" — retrying only worked because Play
// Services was warm by then. 120s bounds a true hang without cutting off a
// real user. The 15s constant above stays for the NON-interactive flows
// (auto sign-in, re-auth), where no user is waiting on a sheet.
internal const val GOOGLE_INTERACTIVE_CREDENTIAL_TIMEOUT_MS = 120_000L

/**
 * Runs a Firebase Auth call with a timeout. Round 1 A-P2-3: bare .await()
 * calls hung forever on a dead network (no timeout, no cancel), leaving the
 * user staring at a spinner. Returns Result.failure with a
 * TimeoutCancellationException on expiry, so the caller's normal error
 * mapping shows a timeout message instead of hanging. A genuine external
 * cancellation still propagates (never swallowed into a Result) — only the
 * timeout thrown by withTimeout itself is caught. (The String constructor
 * of TimeoutCancellationException is internal in this coroutines version,
 * so the exception is the one withTimeout throws, message included.)
 */
suspend fun <T> runAuthWithTimeout(
    timeoutMillis: Long = EMAIL_AUTH_TIMEOUT_MS,
    block: suspend () -> T
): Result<T> {
    return try {
        Result.success(withTimeout(timeoutMillis) { block() })
    } catch (e: TimeoutCancellationException) {
        Result.failure(e)
    }
}

internal const val GOOGLE_CREDENTIAL_TIMEOUT_MESSAGE =
    "Google Sign-In timed out waiting for Google Play Services. Please check your internet connection and try again."

internal const val GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MESSAGE =
    "Signing in with Firebase timed out. Please check your internet connection and try again."

internal const val GOOGLE_CONFIG_ERROR_MESSAGE =
    "Google Sign-In could not verify this build with Google Play / Firebase (this build's signing SHA-1 fingerprint may not be registered in Firebase Console). Please use the verified build or sign in with email and password."

internal const val GOOGLE_NO_CREDENTIAL_MESSAGE =
    "Google couldn't reach your account just now. Please tap again — or add a Google account in device Settings."

internal sealed interface GoogleSignInAttemptResult {
    data class Success(val idToken: String) : GoogleSignInAttemptResult
    data object Cancelled : GoogleSignInAttemptResult
    data class Error(
        val message: String,
        val isConfigurationIssue: Boolean = false
    ) : GoogleSignInAttemptResult
}

internal data class ClassifiedGoogleSignInFailure(
    val isCancelled: Boolean,
    val message: String = "",
    val shouldAttemptFallback: Boolean = false,
    val isConfigurationIssue: Boolean = false
)

internal fun findHostActivity(context: Context): Activity? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

internal fun buildSignInWithGoogleRequest(serverClientId: String): GetCredentialRequest {
    val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = serverClientId).build()
    return GetCredentialRequest.Builder()
        .addCredentialOption(signInOption)
        .build()
}

internal fun buildGoogleIdRequest(
    serverClientId: String,
    filterByAuthorizedAccounts: Boolean,
    autoSelectEnabled: Boolean = false
): GetCredentialRequest {
    val googleIdOption = GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(filterByAuthorizedAccounts)
        .setServerClientId(serverClientId)
        .setAutoSelectEnabled(autoSelectEnabled)
        .build()
    return GetCredentialRequest.Builder()
        .addCredentialOption(googleIdOption)
        .build()
}

internal fun isGoogleConfigErrorMessage(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    val lower = message.lowercase()
    return lower.contains("developer console") ||
        lower.contains("developer_error") ||
        lower.contains("28444") ||
        lower.contains("28434") ||
        lower.contains("10:") ||
        lower.contains("status code: 10") ||
        lower.contains("certificate") ||
        lower.contains("sha-1") ||
        lower.contains("sha1") ||
        lower.contains("fingerprint") ||
        lower.contains("unregistered") ||
        lower.contains("misconfigured") ||
        lower.contains("client_id") ||
        lower.contains("api_not_connected")
}

internal fun classifyGoogleSignInException(error: Throwable): ClassifiedGoogleSignInFailure {
    if (error is CancellationException) throw error
    val msg = error.message ?: error.localizedMessage

    return when (error) {
        is GetCredentialCancellationException -> {
            if (isGoogleConfigErrorMessage(msg)) {
                ClassifiedGoogleSignInFailure(
                    isCancelled = false,
                    message = GOOGLE_CONFIG_ERROR_MESSAGE,
                    shouldAttemptFallback = false,
                    isConfigurationIssue = true
                )
            } else {
                ClassifiedGoogleSignInFailure(isCancelled = true)
            }
        }
        is GetCredentialProviderConfigurationException -> ClassifiedGoogleSignInFailure(
            isCancelled = false,
            message = GOOGLE_CONFIG_ERROR_MESSAGE,
            shouldAttemptFallback = false,
            isConfigurationIssue = true
        )
        is GetCredentialUnsupportedException -> ClassifiedGoogleSignInFailure(
            isCancelled = false,
            message = "Google Sign-In is not supported on this device (Credential Manager unavailable). Please sign in with email and password.",
            shouldAttemptFallback = false,
            isConfigurationIssue = false
        )
        is GoogleIdTokenParsingException -> ClassifiedGoogleSignInFailure(
            isCancelled = false,
            message = GOOGLE_CONFIG_ERROR_MESSAGE,
            shouldAttemptFallback = false,
            isConfigurationIssue = true
        )
        is FirebaseNetworkException -> ClassifiedGoogleSignInFailure(
            isCancelled = false,
            message = "No internet connection. Please connect and try again.",
            shouldAttemptFallback = false,
            isConfigurationIssue = false
        )
        is FirebaseAuthException -> ClassifiedGoogleSignInFailure(
            isCancelled = false,
            message = mapFirebaseAuthError(error),
            shouldAttemptFallback = false,
            isConfigurationIssue = false
        )
        is NoCredentialException -> {
            if (isGoogleConfigErrorMessage(msg)) {
                ClassifiedGoogleSignInFailure(
                    isCancelled = false,
                    message = GOOGLE_CONFIG_ERROR_MESSAGE,
                    shouldAttemptFallback = false,
                    isConfigurationIssue = true
                )
            } else {
                ClassifiedGoogleSignInFailure(
                    isCancelled = false,
                    message = GOOGLE_NO_CREDENTIAL_MESSAGE,
                    shouldAttemptFallback = true,
                    isConfigurationIssue = false
                )
            }
        }
        is GetCredentialException -> {
            val isConfig = isGoogleConfigErrorMessage(msg)
            ClassifiedGoogleSignInFailure(
                isCancelled = false,
                message = if (isConfig) {
                    GOOGLE_CONFIG_ERROR_MESSAGE
                } else {
                    msg?.takeIf { it.isNotBlank() }
                        ?: "Google Sign-In failed. Please check your internet connection and try again."
                },
                shouldAttemptFallback = false,
                isConfigurationIssue = isConfig
            )
        }
        else -> {
            val isConfig = isGoogleConfigErrorMessage(msg)
            ClassifiedGoogleSignInFailure(
                isCancelled = false,
                message = if (isConfig) {
                    GOOGLE_CONFIG_ERROR_MESSAGE
                } else {
                    error.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "Google Sign-In failed. Please check your internet connection."
                },
                shouldAttemptFallback = false,
                isConfigurationIssue = isConfig
            )
        }
    }
}

internal suspend fun executeInteractiveGoogleCredentialFlow(
    serverClientId: String,
    fetchCredential: suspend (GetCredentialRequest) -> Credential,
    extractIdToken: (Credential) -> String? = { credential ->
        if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
            GoogleIdTokenCredential.createFrom(credential.data).idToken
        } else {
            null
        }
    },
    signInWithIdToken: suspend (String) -> Unit,
    credentialTimeoutMillis: Long = GOOGLE_INTERACTIVE_CREDENTIAL_TIMEOUT_MS,
    firebaseSignInTimeoutMillis: Long = GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MS
): GoogleSignInAttemptResult {
    if (serverClientId.isBlank()) {
        return GoogleSignInAttemptResult.Error(
            message = "Google Sign-In configuration missing: Web Client ID is empty.",
            isConfigurationIssue = true
        )
    }

    suspend fun completeWithRequest(request: GetCredentialRequest): GoogleSignInAttemptResult {
        val credential = withTimeoutOrNull(credentialTimeoutMillis) {
            fetchCredential(request)
        } ?: return GoogleSignInAttemptResult.Error(
            message = GOOGLE_CREDENTIAL_TIMEOUT_MESSAGE
        )
        val googleIdToken = extractIdToken(credential)
            ?: return GoogleSignInAttemptResult.Error("Unexpected credential type returned.")
        val signInCompleted = withTimeoutOrNull(firebaseSignInTimeoutMillis) {
            signInWithIdToken(googleIdToken)
            true
        }
        if (signInCompleted != true) {
            return GoogleSignInAttemptResult.Error(
                message = GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MESSAGE
            )
        }
        return GoogleSignInAttemptResult.Success(googleIdToken)
    }

    val primaryFailure = try {
        return completeWithRequest(buildSignInWithGoogleRequest(serverClientId))
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        classifyGoogleSignInException(e)
    }

    if (primaryFailure.isCancelled) {
        return GoogleSignInAttemptResult.Cancelled
    }
    if (!primaryFailure.shouldAttemptFallback) {
        return GoogleSignInAttemptResult.Error(
            message = primaryFailure.message,
            isConfigurationIssue = primaryFailure.isConfigurationIssue
        )
    }

    return try {
        completeWithRequest(
            buildGoogleIdRequest(
                serverClientId = serverClientId,
                filterByAuthorizedAccounts = false,
                autoSelectEnabled = false
            )
        )
    } catch (fallbackError: Throwable) {
        if (fallbackError is CancellationException) throw fallbackError
        val secondaryFailure = classifyGoogleSignInException(fallbackError)
        when {
            secondaryFailure.isCancelled -> GoogleSignInAttemptResult.Cancelled
            // Fix 110b (29 Nov 2026, owner order 23:10 PKT: "ak tap pr app
            // auto 2 3 br try krry or result dy seedha, is tarah ka error
            // nhe"): a plain NoCredentialException from BOTH attempts is
            // transient — Credential Manager / Play Services still warming
            // up — not a missing account and NOT a SHA-1 problem. Retry the
            // primary request up to 2 MORE times (1.5s apart) before any
            // error is shown, so one tap usually just logs in. A config
            // failure or a cancellation stops the loop at once.
            !primaryFailure.isConfigurationIssue &&
                !secondaryFailure.isConfigurationIssue &&
                secondaryFailure.message == GOOGLE_NO_CREDENTIAL_MESSAGE -> {
                var last: GoogleSignInAttemptResult = GoogleSignInAttemptResult.Error(
                    message = secondaryFailure.message,
                    isConfigurationIssue = false
                )
                for (attempt in 1..2) {
                    delay(1_500L)
                    val retryResult = try {
                        completeWithRequest(buildSignInWithGoogleRequest(serverClientId))
                    } catch (retryError: Throwable) {
                        if (retryError is CancellationException) throw retryError
                        val retryFailure = classifyGoogleSignInException(retryError)
                        if (retryFailure.isCancelled) {
                            GoogleSignInAttemptResult.Cancelled
                        } else {
                            GoogleSignInAttemptResult.Error(
                                message = retryFailure.message,
                                isConfigurationIssue = retryFailure.isConfigurationIssue
                            )
                        }
                    }
                    last = retryResult
                    if (retryResult is GoogleSignInAttemptResult.Success) break
                    if (retryResult is GoogleSignInAttemptResult.Cancelled) break
                    if (retryResult is GoogleSignInAttemptResult.Error && retryResult.isConfigurationIssue) break
                }
                last
            }
            primaryFailure.isConfigurationIssue && !secondaryFailure.isConfigurationIssue -> {
                GoogleSignInAttemptResult.Error(
                    message = primaryFailure.message,
                    isConfigurationIssue = true
                )
            }
            else -> {
                GoogleSignInAttemptResult.Error(
                    message = secondaryFailure.message,
                    isConfigurationIssue = secondaryFailure.isConfigurationIssue || primaryFailure.isConfigurationIssue
                )
            }
        }
    }
}

fun attemptAutoSignIn(
    context: Context,
    credentialManager: CredentialManager,
    onAuthSuccess: () -> Unit,
    onUnauthenticated: () -> Unit,
    scope: CoroutineScope
) {
    if (Firebase.auth.currentUser != null) {
        onAuthSuccess()
        return
    }
    val clientId = try {
        context.getString(R.string.default_web_client_id)
    } catch (_: Exception) {
        onUnauthenticated()
        return
    }

    val request = buildGoogleIdRequest(
        serverClientId = clientId,
        filterByAuthorizedAccounts = true,
        autoSelectEnabled = true
    )

    scope.launch {
        try {
            val hostContext = findHostActivity(context) ?: context
            // Round 1 A-P2-3: bounded — a hung credential fetch or sign-in
            // used to leave the app stuck on the login screen forever.
            val result = runAuthWithTimeout(GOOGLE_CREDENTIAL_TIMEOUT_MS) {
                credentialManager.getCredential(hostContext, request)
            }.getOrThrow()
            val credential = result.credential
            if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val googleIdToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
                val authCredential = GoogleAuthProvider.getCredential(googleIdToken, null)
                runAuthWithTimeout(GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MS) {
                    Firebase.auth.signInWithCredential(authCredential).await()
                }.getOrThrow()
                Firebase.auth.currentUser?.uid?.let { uid ->
                    AuthFlowStore.markGoogleSignIn(context, uid)
                }
                onAuthSuccess()
            } else {
                onUnauthenticated()
            }
        } catch (e: TimeoutCancellationException) {
            Log.w("Auth", "Auto sign-in timed out", e)
            onUnauthenticated()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Auth", "Auto sign-in failed", e)
            onUnauthenticated()
        }
    }
}

// Re-authenticates the currently signed-in Firebase user with a fresh Google
// R4-D2: if no authorised Google credential exists on this device, the
// authorized-accounts-only request fails outright. Retry once letting the
// user pick ANY Google account on the device, instead of failing. A user
// cancellation is never retried (the picker must not pop up again unasked).
internal suspend fun reauthenticateWithGoogle(
    context: Context,
    credentialManager: CredentialManager
): Result<Unit> {
    val user = Firebase.auth.currentUser
        ?: return Result.failure(IllegalStateException("Account session not found. Please sign in again."))
    val clientId = try {
        context.getString(R.string.default_web_client_id)
    } catch (_: Exception) {
        return Result.failure(IllegalStateException(GOOGLE_CONFIG_ERROR_MESSAGE))
    }
    val firstAttempt = tryReauthenticateWithGoogle(
        user = user,
        context = context,
        credentialManager = credentialManager,
        clientId = clientId,
        filterByAuthorizedAccounts = true
    )
    if (firstAttempt.isSuccess) return firstAttempt
    if (firstAttempt.exceptionOrNull() is GetCredentialCancellationException) return firstAttempt
    return tryReauthenticateWithGoogle(
        user = user,
        context = context,
        credentialManager = credentialManager,
        clientId = clientId,
        filterByAuthorizedAccounts = false
    )
}

private suspend fun tryReauthenticateWithGoogle(
    user: FirebaseUser,
    context: Context,
    credentialManager: CredentialManager,
    clientId: String,
    filterByAuthorizedAccounts: Boolean
): Result<Unit> {
    return try {
        val request = buildGoogleIdRequest(
            serverClientId = clientId,
            filterByAuthorizedAccounts = filterByAuthorizedAccounts,
            autoSelectEnabled = true
        )
        val hostContext = findHostActivity(context) ?: context
        // Round 1 A-P2-5: bounded — the Google re-auth for delete used to
        // hang forever (and the dialog was undismissable while it hung).
        val result = runAuthWithTimeout(GOOGLE_CREDENTIAL_TIMEOUT_MS) {
            credentialManager.getCredential(hostContext, request)
        }.getOrElse { return Result.failure(it) }
        val credential = result.credential
        if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
            val googleIdToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
            val authCredential = GoogleAuthProvider.getCredential(googleIdToken, null)
            runAuthWithTimeout(GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MS) {
                user.reauthenticate(authCredential).await()
            }.getOrElse { return Result.failure(it) }
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException(GOOGLE_NO_CREDENTIAL_MESSAGE))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

// Single-flight guard for the interactive Google sign-in (see onGoogleSignInClicked).
private val googleSignInInFlight = AtomicBoolean(false)

fun onGoogleSignInClicked(
    context: Context,
    credentialManager: CredentialManager,
    onAuthSuccess: () -> Unit,
    onAuthError: (String) -> Unit,
    scope: CoroutineScope,
    onAuthCancelled: () -> Unit = {}
) {
    val clientId = try {
        context.getString(R.string.default_web_client_id)
    } catch (_: Exception) {
        onAuthError("Google Sign-In configuration missing: default_web_client_id not found.")
        return
    }

    val hostContext = findHostActivity(context) ?: context

    // Single-flight: Credential Manager allows only one pending getCredential
    // request per activity — a second launch (double-tap slipping past the
    // button guard, a recomposition, the override path) cancels the first
    // one, and the user sees "sign in canceled" even though they did nothing.
    // Ignore the later tap; the first attempt owns the sheet.
    if (!googleSignInInFlight.compareAndSet(false, true)) return

    scope.launch {
        try {
            when (
                val outcome = executeInteractiveGoogleCredentialFlow(
                    serverClientId = clientId,
                    fetchCredential = { request ->
                        credentialManager.getCredential(hostContext, request).credential
                    },
                    signInWithIdToken = { googleIdToken ->
                        val authCredential = GoogleAuthProvider.getCredential(googleIdToken, null)
                        Firebase.auth.signInWithCredential(authCredential).await()
                        Firebase.auth.currentUser?.uid?.let { uid ->
                            AuthFlowStore.markGoogleSignIn(context, uid)
                        }
                    }
                )
            ) {
                is GoogleSignInAttemptResult.Success -> onAuthSuccess()
                is GoogleSignInAttemptResult.Cancelled -> {
                    Log.w("Auth", "Google Sign-In cancelled or dismissed by user.")
                    onAuthCancelled()
                }
                is GoogleSignInAttemptResult.Error -> {
                    Log.e("Auth", "Google Sign-In failed: ${outcome.message}")
                    onAuthError(outcome.message)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Auth", "Google Sign-In unexpected error", e)
            onAuthError(classifyGoogleSignInException(e).message.ifBlank {
                "Google Sign-In failed. Please check your internet connection."
            })
        } finally {
            googleSignInInFlight.set(false)
        }
    }
}

// Round 10 Area A P2-1/P3-3: sign-out is a process-wide in-flight
// operation, claimed SYNCHRONOUSLY on the caller's thread before any
// coroutine launches. The ViewModel blocks mutable operations
// (counters, restore, export, delete, sync) while it is set, and
// Settings shows it — previously sign-out had no in-flight state at
// all, so taps/restores raced the teardown and could write under
// the account being signed out. The work itself runs on an app
// scope, never the caller's composition scope: leaving Settings
// (or the delete dialog) cancelled the launched sign-out silently.
private val signOutInFlightFlow = MutableStateFlow(false)
val signOutInFlightState: StateFlow<Boolean> =
    signOutInFlightFlow.asStateFlow()

fun isSignOutInFlight(): Boolean = signOutInFlightFlow.value

// Test seam: drive the in-flight fence without a real sign-out.
internal fun setSignOutInFlightForTest(inFlight: Boolean) {
    signOutInFlightFlow.value = inFlight
}

private val signOutScope =
    CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

// Completion callbacks queued while a sign-out is already running
// (e.g. delete-success landing during a logout): every caller that
// handed work to sign-out must learn when it lands — the delete
// guard is held until then. Guarded by signOutCallbacksLock.
private val signOutCallbacksLock = Any()
private val pendingSignOutCallbacks = mutableListOf<() -> Unit>()

internal const val CLEAR_CREDENTIAL_STATE_TIMEOUT_MS = 5_000L

/**
 * Round 28 Area A F2: clear the widget/floating identity
 * (which empties the cached counts) and immediately push
 * the cleared state to the launcher, so the home-screen
 * widget ends sign-out / account deletion at 0/0 instead
 * of the previous user's counts. Internal so the
 * sequence is testable without a real sign-out.
 */
internal fun clearActiveUserAndPushClearedWidget(context: Context) {
    val appContext = context.applicationContext
    WidgetAndFloatingBridge.setActiveUserId(appContext, null)
    OneCroreWidgetProvider.updateAllWidgetsState(appContext)
}

/**
 * Sign out, tearing down every per-account surface. Returns true
 * when this call started the sign-out, false when one was already
 * in flight (the completion callback is still queued and fires
 * when that sign-out lands). [scope] is retained for call-site
 * compatibility but deliberately unused — see above.
 */
fun signOutUser(
    context: Context,
    credentialManager: CredentialManager,
    @Suppress("UNUSED_PARAMETER") scope: CoroutineScope,
    onSignOutComplete: () -> Unit = {}
): Boolean {
    synchronized(signOutCallbacksLock) {
        if (signOutInFlightFlow.value) {
            pendingSignOutCallbacks.add(onSignOutComplete)
            return false
        }
        signOutInFlightFlow.value = true
        pendingSignOutCallbacks.add(onSignOutComplete)
    }
    val appContext = context.applicationContext
    signOutScope.launch {
        withContext(NonCancellable) {
            val signingOutUid = runCatching {
                Firebase.auth.currentUser?.uid
            }.getOrNull()
            try {
                // Fence the external counters FIRST: the floating
                // pill / widget kept counting into the signing-out
                // account for the whole credential clear below.
                // Sign-out always proceeds from here, so early
                // teardown cannot strand a signed-in session.
                runCatching { FloatingCounterManager.stopFloatingButton(appContext) }
                // Round 28 Area A F2: stopFloatingButton
                // above pushes widget state while the old
                // counts are still cached; clearing the
                // active user then empties the cache, but
                // nothing pushed the cleared 0/0 to the
                // launcher — the widget showed the previous
                // user's counts until its 30-minute refresh
                // (no VM collector runs signed out). Push
                // again AFTER the clear. Delete-account
                // reaches here too (its success hands over
                // to signOutUser), so it is covered.
                runCatching { clearActiveUserAndPushClearedWidget(appContext) }
                runCatching { ReminderScheduler.cancelAll(appContext) }
                // Round 30 Area A F1 (P2): retract posted
                // Group Weekly Top 3 tray items too —
                // group name + ranked readers survived
                // sign-out / deletion (delete reaches
                // here via signOutUser) for the next
                // account on this phone.
                runCatching {
                    GroupWeeklyTop3Worker
                        .cancelAllTrayNotifications(appContext)
                }
                try {
                    // Bounded like the delete path (5s): an
                    // unbounded clearCredentialState could hang
                    // sign-out (and every blocked mutation) forever.
                    withTimeoutOrNull(CLEAR_CREDENTIAL_STATE_TIMEOUT_MS) {
                        credentialManager.clearCredentialState(
                            ClearCredentialStateRequest()
                        )
                    } ?: Log.w(
                        "Auth",
                        "clearCredentialState timed out — continuing sign-out"
                    )
                } catch (e: Exception) {
                    Log.w("Auth", "Failed to clear credential state: ${e.message}")
                }
                runCatching { AuthFlowStore.clearFreshLogin(signingOutUid) }
                runCatching {
                    EmailVerificationAutoSender.clearForUser(appContext, signingOutUid)
                }
                // Round 1 A-P2-1 / C-P2-3: sign-out cleanup lives HERE, not at
                // the call sites — the Settings logout path missed it, so the
                // widget / floating button kept counting into the signed-out
                // account (resolveUserId falls back to the stored/Room UID).
                // stopFloatingButton stops ANY mode (main + group); the old
                // call sites only stopped the group button, leaving the main
                // one running. Each step is guarded so a cleanup failure can
                // never block the sign-out itself.
                // Fix R5-S-P2-1 (Round 5): leave the announcements FCM topic,
                // or pushes keep arriving after sign-out / account deletion
                // (delete-account reaches here via onSuccess).
                runCatching { com.example.announcements.AnnouncementNotificationHelper.unsubscribeFromAnnouncementsTopic(appContext) }
                // Round 7 Area C (P2): tear down scheduled
                // announcements — alarms, FCM retry worker, retry
                // attempts and dispatchable store copies. They
                // survived sign-out before and fired into the
                // signed-out session / the next account. Pending
                // owner work is preserved under its owner stamp.
                // Round 8 Area C (P3): pass the signing-out uid so
                // unstamped pending work is stamped with its owner
                // instead of being adopted by the next account.
                runCatching { com.example.announcements.AnnouncementScheduledDispatcher.clearScheduledAnnouncementsForSignOut(appContext, signingOutUid) }
                // Fix 324 Item 1: drop this user's group ledgers on
                // sign-out, so the next sign-in starts with a clean
                // per-user ledger (the self view falls back to the
                // member_history doc while the ledger is empty).
                runCatching { com.example.groups.GroupRepository.clearAllGroupDailyLedgersForUser(appContext, signingOutUid.orEmpty()) }
            } finally {
                try {
                    runCatching { Firebase.auth.signOut() }
                } finally {
                    // Drain + clear atomically: a callback queued
                    // after the drain would otherwise wait for a
                    // sign-out that already landed. Guards handed
                    // over to sign-out (delete) stay held until
                    // their callback runs below, so clearing the
                    // flag first opens no mutation gap for them.
                    val callbacks = synchronized(signOutCallbacksLock) {
                        val queued = pendingSignOutCallbacks.toList()
                        pendingSignOutCallbacks.clear()
                        signOutInFlightFlow.value = false
                        queued
                    }
                    callbacks.forEach { runCatching { it() } }
                }
            }
        }
    }
    return true
}
