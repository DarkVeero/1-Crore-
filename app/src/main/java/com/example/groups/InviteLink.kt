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
    private const val KEY_DISMISSED_CLIPBOARD_CODE = "dismissed_clipboard_code"

    fun save(context: Context, code: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_CODE, GroupLogic.normalizeInviteCode(code)).apply()
    }

    fun peek(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CODE, null)?.takeIf { it.isNotBlank() }

    /**
     * Round 2 Area B P2-8: clear ONLY the code that was actually
     * joined / proven invalid. A newer invite link tapped while an
     * older join was still in flight overwrites the persisted code;
     * the older join's callback clearing unconditionally destroyed
     * the newer code before it ever ran.
     */
    fun clear(context: Context, expectedCode: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_CODE, null) == GroupLogic.normalizeInviteCode(expectedCode)) {
            prefs.edit().remove(KEY_CODE).apply()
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
