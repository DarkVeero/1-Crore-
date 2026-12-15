package com.example.groups

import android.content.Context

/**
 * Group invite LINK (owner order 15 Dec 2026): tap link -> app opens ->
 * joins the group directly. The link carries the SAME invite code the
 * manual join uses, so every existing rule (max 5 groups, code-only
 * join, cloud lookup) is reused unchanged via joinGroupByCode.
 *
 * Link shape: https://gen-lang-client-0318050933.firebaseapp.com/join/CODE
 * (Firebase Hosting on the existing project; the domain is already in
 * the manifest as an autoVerify App Link host for verify-email.)
 * Custom-scheme fallback: onecrore://join/CODE (used by the landing
 * page intent:// URL, works even before App Link verification).
 */
object InviteLink {
    const val HOST = "gen-lang-client-0318050933.firebaseapp.com"
    const val SCHEME = "onecrore"

    fun buildInviteLink(inviteCode: String): String =
        "https://$HOST/join/${GroupLogic.normalizeInviteCode(inviteCode)}"

    private fun validCode(raw: String?): String? {
        val code = GroupLogic.normalizeInviteCode(raw.orEmpty())
        // Real codes are 6 chars from the invite alphabet; accept 4..10
        // so a future longer code still parses, reject everything else.
        return code.takeIf { it.length in 4..10 }
    }

    /**
     * Extracts the invite code from a deep-link URI string, or null.
     * Accepts only our https host /join/CODE, onecrore://join/CODE and
     * a ?code=CODE query on those. Anything else (verify-email links,
     * foreign hosts) returns null so auth links are never hijacked.
     */
    fun extractCodeFromUri(uriString: String?): String? {
        val uri = uriString?.trim().orEmpty()
        if (uri.isEmpty()) return null
        val lower = uri.lowercase()
        val isHttpsJoin = lower.startsWith("https://$HOST/join")
        val isSchemeJoin = lower.startsWith("$SCHEME://join")
        if (!isHttpsJoin && !isSchemeJoin) return null
        val pathPart = uri.substringBefore('?').substringBefore('#')
        val fromPath = pathPart.substringAfter("/join/", "").substringBefore('/')
        validCode(fromPath)?.let { return it }
        val query = uri.substringAfter('?', "").substringBefore('#')
        val fromQuery = query.split('&').firstNotNullOfOrNull { pair ->
            pair.substringAfter("code=", "").takeIf { pair.startsWith("code=") }
        }
        return validCode(fromQuery)
    }

    /**
     * Deferred join after install (Drive APK path): the landing page
     * copies the invite link to the clipboard when Download is tapped.
     * On first open the app may find that link (or a bare code the user
     * copied) on the clipboard. Only an exact invite link or a bare
     * 6-char code counts — random clipboard text never matches, and the
     * caller still asks the user to confirm before joining.
     */
    fun extractCodeFromClipboardText(text: String?): String? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        extractCodeFromUri(trimmed)?.let { return it }
        // Bare code only when the whole clipboard is the code.
        val code = GroupLogic.normalizeInviteCode(trimmed)
        return code.takeIf { trimmed.length == 6 && it.length == 6 }
    }
}

/**
 * Why a join failed, in terms the pending-invite flow can act on.
 * INVALID_CODE is definitive (the code will never work); GROUP_LIMIT
 * and TRANSIENT may succeed later (leave a group first / connection
 * returns), so a persisted invite must survive them.
 */
// PERMANENT (Round 1 Area B P2-12): the server definitively denied
// the join (PERMISSION_DENIED) — retrying the same code can never
// land, so a persisted invite must clear instead of retrying forever.
enum class GroupJoinFailureKind { INVALID_CODE, GROUP_LIMIT, TRANSIENT, PERMANENT }

class GroupJoinException(
    val kind: GroupJoinFailureKind,
    message: String
) : IllegalStateException(message)

/**
 * Adversarial trace fix (15 Dec 2026): the pending invite used to be
 * cleared BEFORE the join ran, so an offline / group-limit /
 * transient failure lost the code forever. Clear it only on success
 * ([error] == null) or a definitive invalid code; keep it otherwise
 * so the next cold start retries the join.
 */
fun shouldClearPendingInvite(error: Throwable?): Boolean =
    error == null ||
        (error is GroupJoinException &&
            (error.kind == GroupJoinFailureKind.INVALID_CODE ||
                error.kind == GroupJoinFailureKind.PERMANENT))

/**
 * Round 5 Area B P3: pending-invite decisions, pure for tests.
 * Peek/expiry/clear are all ACCOUNT-BOUND: a code bound to
 * account A is invisible to account B and to a signed-out peek
 * (the old peek returned it to a blank uid, handing A's code
 * to whoever reached the join effect next), expiry drops
 * only a code that is actually dead (legacy unstamped, past
 * TTL, or stamped in the future by a skewed clock — the old
 * age check let a future stamp live forever), and clear only
 * removes the code for the account it is bound to (A's join
 * callback could clear the same code B had just re-saved).
 */
enum class PendingInvitePeekDecision {
    RETURN, CLAIM_AND_RETURN, KEEP_HIDDEN, DROP_EXPIRED
}

fun pendingInvitePeekDecision(
    savedAtMillis: Long,
    boundUserId: String,
    peekUserId: String,
    nowMillis: Long
): PendingInvitePeekDecision {
    if (savedAtMillis <= 0L ||
        savedAtMillis > nowMillis ||
        nowMillis - savedAtMillis > PendingInviteStore.PENDING_INVITE_TTL_MILLIS
    ) {
        return PendingInvitePeekDecision.DROP_EXPIRED
    }
    val bound = boundUserId.trim()
    val uid = peekUserId.trim()
    return when {
        bound.isNotEmpty() && bound != uid ->
            PendingInvitePeekDecision.KEEP_HIDDEN
        bound.isEmpty() && uid.isNotEmpty() ->
            PendingInvitePeekDecision.CLAIM_AND_RETURN
        else -> PendingInvitePeekDecision.RETURN
    }
}

fun shouldClearPendingInviteForAccount(
    storedCode: String?,
    expectedCode: String,
    boundUserId: String,
    clearUserId: String
): Boolean {
    if (storedCode == null ||
        storedCode != GroupLogic.normalizeInviteCode(expectedCode)
    ) {
        return false
    }
    val bound = boundUserId.trim()
    // Unbound (saved signed-out, never claimed) clears for
    // whoever completed the join; bound clears only for its
    // own account.
    return bound.isEmpty() || bound == clearUserId.trim()
}

/**
 * Persists a pending invite code across sign-in / setup / process
 * death: a link tapped while signed out (or before setup finishes)
 * must still join once the user reaches Home. Cleared only after the
 * join succeeds or the code proves definitively invalid (see
 * [shouldClearPendingInvite]) — a transient failure keeps it for the
 * next cold start. Also remembers a clipboard code the user said
 * "Not now" to, so the deferred prompt never nags twice for it.
 */
object PendingInviteStore {
    private const val PREFS = "pending_invite"
    private const val KEY_CODE = "pending_code"
    private const val KEY_SAVED_AT_MILLIS = "pending_saved_at_millis"
    private const val KEY_BOUND_USER_ID = "pending_bound_user_id"
    private const val KEY_DISMISSED_CLIPBOARD_CODE = "dismissed_clipboard_code"

    // Round 4 Area B P3: a persisted invite EXPIRES and is
    // ACCOUNT-BOUND. Before, a link tapped once (signed out, or
    // by account A with a transient failure) auto-joined whoever
    // signed in next on this phone, however much later. Seven
    // days covers install + sign-in + setup with room to spare;
    // after that the user taps the link again.
    const val PENDING_INVITE_TTL_MILLIS = 7L * 24L * 60L * 60L * 1000L

    fun save(
        context: Context,
        code: String,
        userId: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CODE, GroupLogic.normalizeInviteCode(code))
            .putLong(KEY_SAVED_AT_MILLIS, nowMillis)
            .putString(KEY_BOUND_USER_ID, userId.trim())
            .apply()
    }

    /**
     * The pending code for [userId], or null when there is none,
     * it expired, or it is bound to a different account (kept
     * until expiry in case that account returns). A code saved
     * signed-out is claimed by the first account that peeks with
     * a uid — that is the install/sign-in flow it exists for.
     * Legacy entries with no save stamp are dropped: their age
     * is unknowable and they may be months old. Round 5 P3:
     * see [pendingInvitePeekDecision] — a bound code is hidden
     * from a signed-out peek too, and a future save stamp
     * (skewed clock) expires instead of living forever.
     */
    fun peek(
        context: Context,
        userId: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ): String? {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val code = prefs.getString(KEY_CODE, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val savedAt = prefs.getLong(KEY_SAVED_AT_MILLIS, 0L)
        val boundUserId = prefs.getString(KEY_BOUND_USER_ID, "").orEmpty()
        return when (
            pendingInvitePeekDecision(savedAt, boundUserId, userId, nowMillis)
        ) {
            PendingInvitePeekDecision.DROP_EXPIRED -> {
                prefs.edit()
                    .remove(KEY_CODE)
                    .remove(KEY_SAVED_AT_MILLIS)
                    .remove(KEY_BOUND_USER_ID)
                    .apply()
                null
            }
            PendingInvitePeekDecision.KEEP_HIDDEN -> null
            PendingInvitePeekDecision.CLAIM_AND_RETURN -> {
                prefs.edit().putString(KEY_BOUND_USER_ID, userId.trim()).apply()
                code
            }
            PendingInvitePeekDecision.RETURN -> code
        }
    }

    /**
     * Round 2 Area B P2-8: clear ONLY the code that was actually
     * joined / proven invalid. A newer invite link tapped while an
     * older join was still in flight overwrites the persisted code;
     * the older join's callback clearing unconditionally destroyed
     * the newer code before it ever ran.
     * Round 5 Area B P3: also account-bound — [userId] must be
     * the account the code is bound to (or the code unbound),
     * so one account's join callback cannot clear the same
     * code another account just re-saved for itself.
     */
    fun clear(context: Context, expectedCode: String, userId: String = "") {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val boundUserId = prefs.getString(KEY_BOUND_USER_ID, "").orEmpty()
        if (shouldClearPendingInviteForAccount(
                prefs.getString(KEY_CODE, null), expectedCode, boundUserId, userId
            )
        ) {
            prefs.edit()
                .remove(KEY_CODE)
                .remove(KEY_SAVED_AT_MILLIS)
                .remove(KEY_BOUND_USER_ID)
                .apply()
        }
    }

    fun markClipboardDismissed(context: Context, code: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DISMISSED_CLIPBOARD_CODE, GroupLogic.normalizeInviteCode(code))
            .apply()
    }

    fun isClipboardDismissed(context: Context, code: String): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DISMISSED_CLIPBOARD_CODE, null) ==
            GroupLogic.normalizeInviteCode(code)
}
