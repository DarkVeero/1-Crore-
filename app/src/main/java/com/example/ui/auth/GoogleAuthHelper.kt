package com.example.ui.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.CancellationSignal
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.Credential
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialManagerCallback
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.example.floating.FloatingCounterManager
import com.example.notifications.ReminderScheduler
import com.example.widget.WidgetAndFloatingBridge
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.google.firebase.Firebase
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.AuthResult
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.OAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal const val GOOGLE_CREDENTIAL_TIMEOUT_MS = 15_000L
internal const val GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MS = 30_000L
internal const val EMAIL_AUTH_TIMEOUT_MS = 15_000L

// Fix 192 (1 Dec 2026, owner order "poora code prhoo khud issue
// dhoondoo"): the interactive credential timeout was 120 s — a stuck
// Credential Manager request (the Google sheet never appears, Play
// Services never responds) spun silently for up to ~7 min per tap
// (primary + fallback + retries), the button stuck on "Signing in..."
// the whole time. The sheet appears in ~2 s when it is going to appear
// and a real user picks an account within 25 s, so 25 s bounds a true
// hang without cutting off a real pick. After a timeout the Firebase
// provider fallback runs (see below), so a dead credential service no
// longer strands the user — the 15 s constant above stays for the
// NON-interactive flows (auto sign-in, re-auth), where no user is
// waiting on a sheet.
internal const val GOOGLE_INTERACTIVE_CREDENTIAL_TIMEOUT_MS = 25_000L

// Fix 192: the Firebase provider fallback (browser sign-in) is
// USER-paced — the user may take a while in the browser — so it gets
// a long bound of its own. Unlike the credential fetch, this one is a
// Task.await(), which cooperates with cancellation, so withTimeoutOrNull
// enforces it reliably.
internal const val GOOGLE_PROVIDER_SIGN_IN_TIMEOUT_MS = 120_000L

// Fix 182 (emergency): the retry phase gets its own budget. One tap
// could previously spin silently for up to ~10 min (primary + fallback
// + 2 retries x (120 s credential + 30 s Firebase)). Retries only cover
// the transient Play Services warm-up case, so they use a 30 s credential
// timeout and stop once the shared 60 s budget is spent.
internal const val GOOGLE_SIGN_IN_RETRY_BUDGET_MS = 60_000L
internal const val GOOGLE_RETRY_CREDENTIAL_TIMEOUT_MS = 30_000L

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

/**
 * Fix 192 (1 Dec 2026): fetches a Google credential with a GUARANTEED
 * timeout. The suspend CredentialManager.getCredential relies on Play
 * Services invoking its callback; when Play Services never responds
 * (the account sheet never appears) the call suspends forever and even
 * withTimeoutOrNull cannot interrupt it — the callback simply never
 * fires, so the sign-in button stays on "Signing in..." and the
 * single-flight guard stays locked, and every later tap is a no-op.
 * The callback API + a watchdog timer complete this call either way:
 * whichever fires first (the real callback or the timer) wins, and the
 * other is a harmless no-op. The library's own cancellation (the
 * CancellationSignal) is still honoured when Play Services cooperates.
 */
internal suspend fun fetchCredentialWithTimeout(
    credentialManager: CredentialManager,
    activity: Activity,
    request: GetCredentialRequest,
    timeoutMillis: Long
): Credential = coroutineScope {
    val deferred = CompletableDeferred<Credential>()
    val cancellationSignal = CancellationSignal()
    val watchdog = launch {
        delay(timeoutMillis)
        cancellationSignal.cancel()
        deferred.completeExceptionally(Exception(GOOGLE_CREDENTIAL_TIMEOUT_MESSAGE))
    }
    // Fix 192: getCredentialAsync is the callback API (the suspend
    // getCredential is only a wrapper over it). The Context here is the
    // host Activity — the credential UI needs one to show the sheet.
    credentialManager.getCredentialAsync(
        activity,
        request,
        cancellationSignal,
        ContextCompat.getMainExecutor(activity),
        object : CredentialManagerCallback<GetCredentialResponse, GetCredentialException> {
            override fun onResult(response: GetCredentialResponse) {
                deferred.complete(response.credential)
            }

            override fun onError(e: GetCredentialException) {
                deferred.completeExceptionally(e)
            }
        }
    )
    try {
        deferred.await()
    } finally {
        watchdog.cancel()
        cancellationSignal.cancel()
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
    firebaseSignInTimeoutMillis: Long = GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MS,
    // Fix 192: last-resort sign-in that does NOT touch Credential Manager
    // (Firebase's browser provider flow). Runs once, only when the whole
    // Credential Manager path ends in a non-config error (timeout, dead
    // credential service). Null keeps the old behaviour (tests, re-auth
    // callers that cannot launch a browser flow).
    signInWithProviderFallback: (suspend () -> GoogleSignInAttemptResult)? = null
): GoogleSignInAttemptResult {
    if (serverClientId.isBlank()) {
        return GoogleSignInAttemptResult.Error(
            message = "Google Sign-In configuration missing: Web Client ID is empty.",
            isConfigurationIssue = true
        )
    }

    // Fix 182: retry budget clock starts here.
    val flowStartMillis = System.currentTimeMillis()

    // Fix 192: runs the provider fallback once for a non-config error and
    // returns its result; Success / Cancelled / config errors pass through
    // untouched. A fallback that itself throws (other than cancellation)
    // keeps the original error, so a broken fallback can never hide the
    // real failure.
    suspend fun maybeProviderFallback(result: GoogleSignInAttemptResult): GoogleSignInAttemptResult {
        if (result is GoogleSignInAttemptResult.Error &&
            !result.isConfigurationIssue &&
            signInWithProviderFallback != null
        ) {
            return try {
                signInWithProviderFallback()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                result
            }
        }
        return result
    }

    suspend fun completeWithRequest(
        request: GetCredentialRequest,
        credentialTimeout: Long = credentialTimeoutMillis,
        firebaseTimeout: Long = firebaseSignInTimeoutMillis
    ): GoogleSignInAttemptResult {
        val credential = withTimeoutOrNull(credentialTimeout) {
            fetchCredential(request)
        } ?: return GoogleSignInAttemptResult.Error(
            message = GOOGLE_CREDENTIAL_TIMEOUT_MESSAGE
        )
        val googleIdToken = extractIdToken(credential)
            ?: return GoogleSignInAttemptResult.Error("Unexpected credential type returned.")
        val signInCompleted = withTimeoutOrNull(firebaseTimeout) {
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
        // Fix 192: a primary timeout used to return the Error at once with
        // no fallback at all — the provider fallback now gets its chance.
        return maybeProviderFallback(completeWithRequest(buildSignInWithGoogleRequest(serverClientId)))
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        classifyGoogleSignInException(e)
    }

    if (primaryFailure.isCancelled) {
        return GoogleSignInAttemptResult.Cancelled
    }
    if (!primaryFailure.shouldAttemptFallback) {
        return maybeProviderFallback(
            GoogleSignInAttemptResult.Error(
                message = primaryFailure.message,
                isConfigurationIssue = primaryFailure.isConfigurationIssue
            )
        )
    }

    return maybeProviderFallback(try {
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
            // error is shown, so one tap usually just logs in. Fix 173
            // (Round 10 L5-P3-1): that is up to 2 retries after the primary
            // + fallback attempts — up to 4 credential fetches per tap, NOT
            // the "1 retry" the original brief said. The behaviour stays as
            // is (deliberate and safe: config/cancel break out at once); only
            // this spec comment is corrected. A config
            // failure or a cancellation stops the loop at once.
            !primaryFailure.isConfigurationIssue &&
                !secondaryFailure.isConfigurationIssue &&
                secondaryFailure.message == GOOGLE_NO_CREDENTIAL_MESSAGE -> {
                var last: GoogleSignInAttemptResult = GoogleSignInAttemptResult.Error(
                    message = secondaryFailure.message,
                    isConfigurationIssue = false
                )
                for (attempt in 1..2) {
                    // Fix 182: stop retrying once the retry budget is spent.
                    if (System.currentTimeMillis() - flowStartMillis > GOOGLE_SIGN_IN_RETRY_BUDGET_MS) break
                    delay(1_500L)
                    val retryResult = try {
                        completeWithRequest(
                            buildSignInWithGoogleRequest(serverClientId),
                            credentialTimeout = GOOGLE_RETRY_CREDENTIAL_TIMEOUT_MS
                        )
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
    })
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

    // Fix 192: the Firebase provider fallback needs a real Activity to
    // launch the browser flow; without one there is no fallback.
    val hostActivity = hostContext as? Activity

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
                        // Fix 192: guaranteed timeout (see
                        // fetchCredentialWithTimeout) — the suspend
                        // getCredential used to hang forever when Play
                        // Services never responded. Without an Activity
                        // the callback API cannot run, so fall back to
                        // the suspend call (old behaviour).
                        val activity = hostContext as? Activity
                        val credential = if (activity != null) {
                            fetchCredentialWithTimeout(
                                credentialManager = credentialManager,
                                activity = activity,
                                request = request,
                                timeoutMillis = GOOGLE_INTERACTIVE_CREDENTIAL_TIMEOUT_MS
                            )
                        } else {
                            credentialManager.getCredential(hostContext, request).credential
                        }
                        // Fix 193 (diagnostic): the account sheet worked
                        // and an account was picked — the freeze is after
                        // this point, so record it on screen.
                        SignInDiag.set("Account mil gaya")
                        credential
                    },
                    signInWithIdToken = { googleIdToken ->
                        val authCredential = GoogleAuthProvider.getCredential(googleIdToken, null)
                        // Fix 194: the Firebase sign-in Task NEVER completes
                        // on this phone AND Task.await() does not respond to
                        // the 30 s withTimeoutOrNull — the Fix 193
                        // diagnostic proved it ("Account mil gaya" stays on
                        // screen forever, no error, no browser fallback).
                        // So do NOT rely on await() cancellation: drive the
                        // Task with a callback + CompletableDeferred + a
                        // watchdog timer (same pattern as Fix 192's
                        // credential fetch), so the sign-in ends either way
                        // — real completion or timer. On timeout the flow
                        // returns an Error and the browser provider fallback
                        // runs, which does not use this token exchange at
                        // all.
                        coroutineScope {
                            val deferred = CompletableDeferred<AuthResult>()
                            Firebase.auth.signInWithCredential(authCredential)
                                .addOnCompleteListener { task ->
                                    if (task.isSuccessful) {
                                        deferred.complete(task.result)
                                    } else {
                                        deferred.completeExceptionally(
                                            task.exception
                                                ?: Exception("Firebase sign-in failed.")
                                        )
                                    }
                                }
                            val watchdog = launch {
                                delay(GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MS)
                                deferred.completeExceptionally(
                                    TimeoutException("Firebase sign-in timed out.")
                                )
                            }
                            try {
                                deferred.await()
                            } finally {
                                watchdog.cancel()
                            }
                        }
                        Firebase.auth.currentUser?.uid?.let { uid ->
                            AuthFlowStore.markGoogleSignIn(context, uid)
                        }
                        // Fix 193 (diagnostic): Firebase sign-in finished
                        // — the freeze is after this point.
                        SignInDiag.set("Firebase sign-in ho gaya")
                    },
                    signInWithProviderFallback = if (hostActivity != null) {
                        {
                            // Fix 192: Credential Manager is stuck on this
                            // phone (the sheet never appears, the request
                            // never returns). Firebase's provider flow signs
                            // in through the browser instead — it does not
                            // touch Credential Manager at all, so a dead
                            // credential service cannot block it.
                            try {
                                val provider = OAuthProvider.newBuilder("google.com").build()
                                val authResult = withTimeoutOrNull(
                                    GOOGLE_PROVIDER_SIGN_IN_TIMEOUT_MS
                                ) {
                                    Firebase.auth.startActivityForSignInWithProvider(
                                        hostActivity,
                                        provider
                                    ).await()
                                }
                                if (authResult == null) {
                                    GoogleSignInAttemptResult.Error(
                                        message = GOOGLE_FIREBASE_SIGN_IN_TIMEOUT_MESSAGE
                                    )
                                } else {
                                    val user = authResult.user
                                    if (user == null) {
                                        GoogleSignInAttemptResult.Error(
                                            message = "Google Sign-In failed. Please try again."
                                        )
                                    } else {
                                        AuthFlowStore.markGoogleSignIn(context, user.uid)
                                        val idToken = runCatching {
                                            withTimeoutOrNull(10_000L) {
                                                user.getIdToken(false).await()?.token
                                            }
                                        }.getOrNull() ?: ""
                                        GoogleSignInAttemptResult.Success(idToken)
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                val failure = classifyGoogleSignInException(e)
                                if (failure.isCancelled) {
                                    GoogleSignInAttemptResult.Cancelled
                                } else {
                                    GoogleSignInAttemptResult.Error(
                                        message = failure.message,
                                        isConfigurationIssue = failure.isConfigurationIssue
                                    )
                                }
                            }
                        }
                    } else {
                        null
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

fun signOutUser(
    context: Context,
    credentialManager: CredentialManager,
    scope: CoroutineScope,
    onSignOutComplete: () -> Unit = {}
) {
    scope.launch {
        withContext(NonCancellable) {
            try {
                credentialManager.clearCredentialState(ClearCredentialStateRequest())
            } catch (e: Exception) {
                Log.w("Auth", "Failed to clear credential state: ${e.message}")
            } finally {
                val signingOutUid = Firebase.auth.currentUser?.uid
                AuthFlowStore.clearFreshLogin(signingOutUid)
                EmailVerificationAutoSender.clearForUser(context, signingOutUid)
                // Round 1 A-P2-1 / C-P2-3: sign-out cleanup lives HERE, not at
                // the call sites — the Settings logout path missed it, so the
                // widget / floating button kept counting into the signed-out
                // account (resolveUserId falls back to the stored/Room UID).
                // stopFloatingButton stops ANY mode (main + group); the old
                // call sites only stopped the group button, leaving the main
                // one running. Each step is guarded so a cleanup failure can
                // never block the sign-out itself.
                runCatching { FloatingCounterManager.stopFloatingButton(context) }
                runCatching { WidgetAndFloatingBridge.setActiveUserId(context, null) }
                runCatching { ReminderScheduler.cancelAll(context) }
                // Fix R5-S-P2-1 (Round 5): leave the announcements FCM topic,
                // or pushes keep arriving after sign-out / account deletion
                // (delete-account reaches here via onSuccess). Each step is
                // guarded so a cleanup failure can never block sign-out.
                runCatching { com.example.announcements.AnnouncementNotificationHelper.unsubscribeFromAnnouncementsTopic(context) }
                Firebase.auth.signOut()
                onSignOutComplete()
            }
        }
    }
}
