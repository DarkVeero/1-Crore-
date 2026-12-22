package com.example.groups

import android.content.Context
import com.example.MAX_PADDED_ID_CHARS
import com.example.boundedIsBlank
import com.example.boundedTrimmedOrNull
import com.example.preserveCorruptRaw
import com.example.rawPrefValue
import com.example.removeCorruptRaw
import com.example.safeGetLongPreserving
import com.example.safeGetStringPreserving
import com.example.safeGetStringSetPreserving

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
        // Round 42 Area B N3: normalizeInviteCode
        // length-judges first — a mega code builds
        // ".../join/" (non-aliasing), never a mega
        // link or a prefix posing as another code.
        // The exact/padded-short production code is
        // byte-identical: the FULL link, always.
        "https://$HOST/join/${GroupLogic.normalizeInviteCode(inviteCode)}"

    // Round 6 Area B P3 (URI parse strict): a code is EXACTLY
    // six alphanumeric characters (the rules shape). The old
    // normalize-then-accept stripped punctuation and accepted
    // 4..10 chars, so /join/ABC-234, /join/ABCD and a query
    // code buried in a malformed path all silently became a
    // different (or invented) code.
    // Round 42 Area B N2: raw length before trim —
    // a mega code/padding is rejected without
    // scanning it; padded-short codes trim as before.
    internal const val MAX_PADDED_CODE_CHARS = 64

    private fun validCode(raw: String?): String? {
        val value = boundedTrimmedOrNull(
            raw, MAX_PADDED_CODE_CHARS
        ).orEmpty()
        // Round 9 Area B P3: ASCII only — Char.isLetterOrDigit
        // accepted É/ß, which then failed the join (rules and
        // the landing page are [A-Za-z0-9]{6}).
        if (value.length != 6 ||
            !value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }
        ) {
            return null
        }
        return value.uppercase(java.util.Locale.US)
    }

    internal fun isValidInviteCode(raw: String?): Boolean = validCode(raw) != null

    /**
     * Round 19 Area B P2-3: the EXACT stored shape the
     * Firestore rules require (^[A-Z0-9]{6}$). A stored
     * abc234 / ABC-234 normalizes to a valid-looking
     * ABC234, but invite publish compares the stored
     * group code to the invite doc id with exact
     * equality, so the normalized code is dead until an
     * owner regenerates (or a full-set write heals the
     * stored value to the exact form). Adopt/share
     * decisions must use this, never normalize-then-check.
     */
    internal fun isExactInviteCode(raw: String?): Boolean =
        raw != null && raw.length == 6 &&
            raw.all { it in 'A'..'Z' || it in '0'..'9' }

    /**
     * Extracts the invite code from a deep-link URI string, or null.
     * Accepts only our https host /join/CODE, onecrore://join/CODE and
     * a ?code=CODE query on those. Anything else (verify-email links,
     * foreign hosts) returns null so auth links are never hijacked.
     */
    // Round 42 Area B N2: a real invite URI is ~61
    // chars (query form a little more). A mega URI
    // is rejected on raw length BEFORE trim /
    // whitespace scan / substring / lowercase /
    // split walk it whole.
    internal const val MAX_INVITE_URI_CHARS = 512

    fun extractCodeFromUri(uriString: String?): String? {
        if (uriString == null ||
            uriString.length > MAX_INVITE_URI_CHARS
        ) {
            return null
        }
        val uri = uriString.trim()
        if (uri.isEmpty() || uri.any { it.isWhitespace() }) return null
        // Strict shape (Round 6 P3): scheme + host exact, path
        // exactly /join/CODE (https) or /CODE under the join
        // host (custom scheme), no extra segments, no userinfo,
        // no port, no percent-escapes smuggling a separator.
        // The old prefix check accepted /joinXYZ, /join/CODE/
        // extra and ?code= on any /join* path.
        val noFragment = uri.substringBefore('#')
        val pathPart = noFragment.substringBefore('?')
        val query = noFragment.substringAfter('?', "")
        val lowerPath = pathPart.lowercase(java.util.Locale.US)
        val httpsPrefix = "https://$HOST"
        val schemePrefix = "$SCHEME://join"
        // Round 9 Area B P3: empty segments are NOT filtered —
        // /join/ABC234/ and /join//ABC234 are malformed, exactly
        // as the landing page's strict path regex treats them.
        // The old filter silently accepted both as /join/ABC234.
        val segments: List<String> = when {
            lowerPath == httpsPrefix || lowerPath.startsWith("$httpsPrefix/") ->
                pathPart.removePrefix(pathPart.substring(0, httpsPrefix.length))
                    .removePrefix("/").split('/')
            lowerPath == schemePrefix || lowerPath.startsWith("$schemePrefix/") ->
                listOf("join") + pathPart
                    .removePrefix(pathPart.substring(0, schemePrefix.length))
                    .removePrefix("/").split('/')
            else -> return null
        }
        // Round 10 Area B P3-13: the join segment is
        // case-insensitive in the app and on the landing
        // page alike (/JOIN/CODE, /Join/CODE) — the scheme
        // form already accepted it, the https form did not.
        // The path-code form needs a non-empty code
        // segment: /join/ alone is the query form's
        // trailing slash (/join/?code= below), not a
        // path code — returning validCode("") here
        // made that query arm dead code.
        if (segments.size == 2 &&
            segments[0].equals("join", ignoreCase = true) &&
            segments[1].isNotEmpty()
        ) {
            return validCode(segments[1])
        }
        // /join?code= and /join/?code= (the landing page accepts
        // both); a trailing slash after a CODE stays rejected.
        if (((segments.size == 1 &&
                segments[0].equals("join", ignoreCase = true)) ||
                (segments.size == 2 &&
                    segments[0].equals("join", ignoreCase = true) &&
                    segments[1].isEmpty())) &&
            query.isNotEmpty()
        ) {
            val codeValues = query.split('&').mapNotNull { pair ->
                pair.substringAfter("code=", "").takeIf { pair.startsWith("code=") }
            }
            if (codeValues.size != 1) return null
            return validCode(codeValues.single())
        }
        return null
    }

    /**
     * Deferred join after install (Drive APK path): the landing page
     * copies the invite link to the clipboard when Download is tapped.
     * On first open the app may find that link (or a bare code the user
     * copied) on the clipboard. Only an exact invite link or a bare
     * 6-char code counts — random clipboard text never matches, and the
     * caller still asks the user to confirm before joining.
     */
    // Round 38 Area B F5: exact invite shapes are
    // short (full link ~61 chars, bare code 6). A
    // clipboard longer than this cannot be exactly an
    // invite, so it is rejected on length BEFORE any
    // trim/scan of the whole text on cold start.
    internal const val MAX_CLIPBOARD_INVITE_CHARS = 512

    /**
     * Round 39 Area B N6: only a text-backed clip item
     * within the invite bound may be materialized. The
     * caller passes ClipData.Item.text (never
     * coerceToText): a null-text URI/HTML/intent item
     * coerced unbounded before the 512-char extract
     * ever saw it, so a mega-clip was built in memory
     * on cold start. The landing page copies plain
     * text, so refusing non-text items loses no real
     * invite. Pure for tests.
     */
    fun boundedClipboardInviteText(text: CharSequence?): String? =
        text?.takeIf { it.length <= MAX_CLIPBOARD_INVITE_CHARS }
            ?.toString()

    fun extractCodeFromClipboardText(text: String?): String? {
        if (text == null ||
            text.length > MAX_CLIPBOARD_INVITE_CHARS
        ) {
            return null
        }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        extractCodeFromUri(trimmed)?.let { return it }
        // Bare code only when the whole clipboard is the code.
        return validCode(trimmed)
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
 * Round 42 Area B N2: bounded uid judge for the
 * pending-invite decisions. A real uid is <=128
 * chars; padded-short trims as before. A mega
 * BOUND uid reads as the corrupt-binding sentinel
 * (bound to someone else, hidden until expiry —
 * the Round 34 treatment); a mega ACTOR uid reads
 * as blank (it is not a real account, so it can
 * neither claim nor clear another account's code,
 * and is never stored). Length judged before trim.
 */
internal const val MAX_DISMISSAL_EXAMINED = 262_144

/**
 * Round 46 Area B F1: corrupt-binding / corrupt-owner
 * sentinels are NUL-prefixed. The old " corrupt-bound"
 * / " corrupt-owner" forms were TRIMMED by every uid
 * judge, so an actor whose uid literally is
 * "corrupt-bound" matched the sentinel bound (peek /
 * claim / clear another account's pending invite) and
 * actor "corrupt-owner" consumed the sentinel-hidden
 * kept notice. A NUL can never ride a real uid through
 * the judges: actor/stored judges REJECT a NUL span,
 * bound/owner judges PRESERVE it as the sentinel, and
 * the old padded sentinel shapes migrate to it (a
 * stored exact "corrupt-bound" / "corrupt-owner" is a
 * real uid and stays one — the writers always stored
 * the trimmed form, so only the padded shape was ever
 * the sentinel).
 */
internal const val CORRUPT_BOUND_SENTINEL =
    "\u0000corrupt-bound"
internal const val CORRUPT_OWNER_SENTINEL =
    "\u0000corrupt-owner"

/**
 * Round 50 Area B F3: one uid shape for every
 * Area B judge — the trimmed value must be
 * 1..128 of [A-Za-z0-9_-] (the Round 49 Area A
 * widget shape; a real Firebase uid fits it).
 * The bound/stored/actor judges below rejected
 * only '|' / newline / CR / NUL, so a phantom
 * uid like "a/b", "a@b", "a b" or one carrying
 * a control character claimed/bound an unbound
 * pending invite, consumed/cleared a kept
 * notice and matched a dismissal — an identity
 * no account owns. Pure for tests.
 */
internal fun isBoundedUidShape(trimmed: String): Boolean =
    trimmed.length in 1..128 && trimmed.all {
        it in 'a'..'z' || it in 'A'..'Z' ||
            it in '0'..'9' || it == '_' || it == '-'
    }

internal fun boundedPendingBoundUid(raw: String): String {
    val trimmed = boundedTrimmedOrNull(
        raw, MAX_PADDED_ID_CHARS
    ) ?: return CORRUPT_BOUND_SENTINEL
    // Round 50 Area B F3: a non-blank bound that
    // is not uid-shaped is corrupt — sentinel-
    // hidden until expiry, never claimable by a
    // phantom actor of the same shape. The NUL
    // sentinel itself fails the shape and is
    // preserved; the old padded sentinel shape
    // migrates; exact "corrupt-bound" fits the
    // shape and stays a real uid (Round 46).
    return when {
        trimmed.isEmpty() -> ""
        trimmed == "corrupt-bound" && raw != trimmed ->
            CORRUPT_BOUND_SENTINEL
        isBoundedUidShape(trimmed) -> trimmed
        else -> CORRUPT_BOUND_SENTINEL
    }
}

internal fun boundedPendingActorUid(raw: String): String {
    val trimmed = boundedTrimmedOrNull(
        raw, MAX_PADDED_ID_CHARS
    ).orEmpty()
    // Round 46 Area B F1: a NUL-carrying actor is no
    // account — it reads blank and can never equal a
    // sentinel bound/owner.
    // Round 47 Area B F2: the judge stopped there —
    // a 129..256-char actor, or one carrying the
    // entry separator ("a|b", a newline), passed as
    // a real account at every gate the kept-write /
    // dismissal writers already refused it at: it
    // consumed/cleared an UNBOUND kept notice (not
    // the signed-out claimer), claimed and bound a
    // pending invite to itself, and a save stored
    // it as the binding. The actor shape is now
    // the stored shape — trimmed span <= 128, no
    // separator / NUL — judged in this one place,
    // so peek claim/bind, save binding, kept
    // consume/clear and dismissal all agree. A
    // non-blank actor reading blank here is invalid,
    // never signed out (the Round 46 gate checks).
    // Round 50 Area B F3: that shape is the one
    // uid shape (isBoundedUidShape) — "a/b",
    // "a@b", "a b" and control-carrying actors
    // read blank-invalid exactly like the
    // separator actors above.
    return if (isBoundedUidShape(trimmed)) {
        trimmed
    } else {
        ""
    }
}

/**
 * Round 48 Area B F2: the signed-out actor judge.
 * The gates that tell "signed out" from "invalid
 * actor" (kept consume/clear, dismissal match,
 * save notice replace/clear) read the RAW actor
 * with isBlank() — a 257-space actor is blank raw
 * yet past the 256 padded-id bound, so the actor
 * judge above reads it blank-as-invalid while
 * isBlank aliased it to signed out: it consumed
 * and cleared the UNBOUND kept notice, matched
 * the unbound dismissal, and its save replaced /
 * cleared unbound notices. A mega-whitespace
 * actor was also blank-scanned whole. Signed out
 * is now bounded blank — raw at or under the
 * 256 padded-id bound and blank (length judged
 * first, so a mega actor is never scanned);
 * anything larger is an invalid actor, never
 * the signed-out owner. Pure for tests.
 */
internal fun boundedActorIsSignedOut(raw: String): Boolean =
    raw.length <= MAX_PADDED_ID_CHARS && raw.isBlank()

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
    val bound = boundedPendingBoundUid(boundUserId)
    val uid = boundedPendingActorUid(peekUserId)
    return when {
        bound.isNotEmpty() && bound != uid ->
            PendingInvitePeekDecision.KEEP_HIDDEN
        bound.isEmpty() && uid.isNotEmpty() ->
            PendingInvitePeekDecision.CLAIM_AND_RETURN
        else -> PendingInvitePeekDecision.RETURN
    }
}

/**
 * Round 43 Area B F3: bounded canonical key for a
 * stored/expected invite code — padded-short and
 * lowercase forms (which peek accepts and the join
 * succeeds on) canonicalize to the exact uppercase
 * code; anything else (mega, punctuated, non-ASCII,
 * wrong length) is no key and never matches. Raw
 * length is judged before trim (boundedTrimmed-
 * OrNull), and only ASCII alphanumerics survive,
 * so uppercasing can never manufacture a code
 * (ß -> SS). Pure for tests.
 */
internal fun boundedPendingCodeKey(raw: String?): String? {
    val trimmed = boundedTrimmedOrNull(
        raw, InviteLink.MAX_PADDED_CODE_CHARS
    ) ?: return null
    if (trimmed.length != 6 ||
        !trimmed.all {
            it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9'
        }
    ) {
        return null
    }
    return trimmed.uppercase(java.util.Locale.US)
}

/**
 * Round 44 Area B F2: canonical uid from a STORED
 * entry part ("CODE|uid|stamp"), or null when it
 * cannot be a real uid. The trimmed length is
 * judged (a real uid is <= 128; padding around it
 * is not part of the uid), matching the kept-
 * notice owner gate. Span-judged: the raw part is
 * length-capped first (entry parts are already
 * <= 256), the whitespace span is walked from both
 * ends, and only a span that passes is copied out
 * — a mega part is never trim-copied whole. Pure
 * for tests.
 * Round 45 Area B P3: a span carrying the entry
 * separator '|' (or a newline, the beyond-scan
 * preservation separator) is no uid either — it
 * can never round-trip a "CODE|uid|stamp" entry
 * (split reads 4 parts, never active, prune drops
 * it), so every write judge below stores nothing
 * for it and the legacy owner reads sentinel-
 * hidden instead of encoding a doomed entry whose
 * legacy keys the next write removes.
 */
internal fun boundedStoredUidOrNull(raw: String): String? {
    if (raw.length > MAX_PADDED_ID_CHARS) return null
    var start = 0
    var end = raw.length
    while (start < end && raw[start].isWhitespace()) start++
    while (end > start && raw[end - 1].isWhitespace()) end--
    if (end - start > 128) return null
    for (i in start until end) {
        val c = raw[i]
        // Round 46 Area B F1: a NUL in the span is the
        // sentinel shape, never a stored real uid.
        // Round 50 Area B F3: the span must be the
        // one uid shape — "a/b", "a@b", "a b" and
        // control-carrying spans are no stored uid
        // (blank span stays the unbound owner "").
        if (!(c in 'a'..'z' || c in 'A'..'Z' ||
                c in '0'..'9' || c == '_' || c == '-')
        ) {
            return null
        }
    }
    return raw.substring(start, end)
}

fun shouldClearPendingInviteForAccount(
    storedCode: String?,
    expectedCode: String,
    boundUserId: String,
    clearUserId: String
): Boolean {
    // Round 43 Area B F3: normalize BOTH sides. The
    // stored code was compared verbatim against the
    // normalized expected code, so a padded/lowercase
    // stored code (accepted by peek, joined fine)
    // never cleared — every cold start re-joined and
    // re-navigated until the 7-day TTL.
    val storedKey = boundedPendingCodeKey(storedCode)
    if (storedKey == null ||
        storedKey != boundedPendingCodeKey(expectedCode)
    ) {
        return false
    }
    val bound = boundedPendingBoundUid(boundUserId)
    // Unbound (saved signed-out, never claimed) clears for
    // whoever completed the join; bound clears only for its
    // own account.
    return bound.isEmpty() ||
        bound == boundedPendingActorUid(clearUserId)
}

/**
 * Round 6 Area B P3: whether a fresh link tap may REPLACE the
 * stored pending invite. A code bound to account A is never
 * clobbered by a tap under account B (or signed out) — the old
 * save overwrote code + binding unconditionally, so B's tap
 * (or a signed-out recreation) destroyed A's still-owed join
 * and handed A's slot to whoever signed in next. An expired
 * stored code, an unbound code, or the same account's own
 * code may be replaced.
 */
fun shouldSavePendingInvite(
    existingCode: String?,
    existingSavedAtMillis: Long,
    existingBoundUserId: String,
    newUserId: String,
    nowMillis: Long
): Boolean {
    // Round 42 Area B N2: bounded blank — a mega
    // stored code is present corrupt bulk, not blank.
    if (boundedIsBlank(existingCode)) return true
    if (existingSavedAtMillis <= 0L ||
        existingSavedAtMillis > nowMillis ||
        nowMillis - existingSavedAtMillis > PendingInviteStore.PENDING_INVITE_TTL_MILLIS
    ) {
        return true
    }
    val bound = boundedPendingBoundUid(existingBoundUserId)
    return bound.isEmpty() ||
        bound == boundedPendingActorUid(newUserId)
}

/**
 * Round 35 Area B F2: an unrecoverable pending-invite
 * slot must be reapable, or it bricks the slot
 * forever — peek returned null before any expiry
 * judgement and save treated the slot as another
 * account's bound invite permanently, so every
 * future tap was KEPT_OTHER_ACCOUNT with a manual
 * toast. Expiry is judged from the stamp even when
 * the code itself is unreadable: a stamp proving
 * expiry (past TTL, or future/skewed) reaps any
 * slot, corrupt binding included; an unrecoverable
 * code whose stamp is absent/unreadable (reads
 * <= 0) reaps at once, since no join can ever
 * execute from it. A recoverable code with an
 * unreadable stamp is NOT reapable here — peek
 * re-stamps it and the TTL runs from there — and a
 * fresh-stamped unrecoverable code keeps the
 * other-account protection until its TTL ends.
 * Pure for tests.
 */
fun pendingInviteSlotReapable(
    existingCode: String?,
    codePresent: Boolean,
    existingSavedAtMillis: Long,
    nowMillis: Long
): Boolean {
    val stampProvesExpired = existingSavedAtMillis > 0L &&
        (existingSavedAtMillis > nowMillis ||
            nowMillis - existingSavedAtMillis >
            PendingInviteStore.PENDING_INVITE_TTL_MILLIS)
    if (stampProvesExpired) return true
    val codeUnrecoverable = codePresent &&
        (boundedIsBlank(existingCode) ||
            !InviteLink.isValidInviteCode(existingCode))
    return codeUnrecoverable && existingSavedAtMillis <= 0L
}

/**
 * Round 6 Area B P3: clipboard-dismissal entries are per user
 * and expire. Entry shape "CODE|userId|dismissedAtMillis";
 * a dismissal by account A never suppresses the prompt for
 * account B, and a stale dismissal (past the pending-invite
 * TTL, or stamped in the future) asks again instead of
 * suppressing the code forever.
 */
fun isClipboardDismissalActive(
    entries: Set<String>,
    code: String,
    userId: String,
    nowMillis: Long
): Boolean {
    val normalized = GroupLogic.normalizeInviteCode(code)
    // Round 42 Area B N2/N4: mega code normalizes
    // to "" (never matches a stored dismissal);
    // a mega uid is not a real account. The set
    // scan is examined-bounded — a dismissal past
    // the bound simply re-asks, never erases.
    // Round 47 Area B F2: the actor is judged by
    // the one actor judge (<= 128 trimmed, no
    // separator/NUL) — an invalid non-blank actor
    // matches nothing, not even an unbound (blank
    // owner) dismissal its blank reading would
    // otherwise equal.
    if (normalized.isEmpty()) return false
    val uid = boundedPendingActorUid(userId)
    if (!boundedActorIsSignedOut(userId) &&
        uid.isEmpty()
    ) {
        return false
    }
    var examined = 0
    for (entry in entries) {
        if (++examined > MAX_DISMISSAL_EXAMINED) break
        if (entry.length > 256) continue
        val parts = entry.split("|")
        if (parts.size != 3) continue
        val dismissedAt = parts[2].toLongOrNull() ?: continue
        // Round 43 Area B F3: a lowercase/padded stored
        // entry canonicalizes the same way (bounded —
        // the entry is already length-capped above);
        // verbatim compare never matched it, so the
        // clipboard prompt re-asked forever. The entry
        // uid trims like the actor uid.
        // Round 44 Area B F2: the entry uid is judged
        // by its trimmed span (<= 128, kept-notice
        // parity) — the same judge the prune uses, so
        // an entry active here also survives a prune.
        if (boundedPendingCodeKey(parts[0]) == normalized &&
            boundedStoredUidOrNull(parts[1]) == uid &&
            dismissedAt > 0L && dismissedAt <= nowMillis &&
            nowMillis - dismissedAt <=
            PendingInviteStore.PENDING_INVITE_TTL_MILLIS
        ) {
            return true
        }
    }
    return false
}

/**
 * Owner rule (16 Dec 2026): an invite link handled ONCE —
 * joined, dismissed, or already a member — must never raise
 * the join prompt again on later app opens. The clipboard
 * dismissal above expires after the pending-invite TTL and
 * was only ever marked by the clipboard prompt itself, so a
 * link joined via deep link / manual code (or copied to
 * share, leaving it on the clipboard) re-prompted on every
 * cold start for a group already joined. Handled entries
 * ("CODE|userId|handledAtMillis") therefore persist with NO
 * expiry and are marked on every settle path. They only
 * suppress AUTOMATIC prompts: an explicit fresh link tap or
 * manual code entry still joins (e.g. rejoining after
 * leaving), because those never consult this store.
 * Pure for tests.
 */
fun isHandledInviteActive(
    entries: Set<String>,
    code: String,
    userId: String
): Boolean {
    val normalized = boundedPendingCodeKey(code) ?: return false
    val uid = boundedPendingActorUid(userId)
    if (!boundedActorIsSignedOut(userId) && uid.isEmpty()) {
        return false
    }
    var examined = 0
    for (entry in entries) {
        if (++examined > MAX_DISMISSAL_EXAMINED) break
        if (entry.length > 256) continue
        val parts = entry.split("|")
        if (parts.size != 3) continue
        if (parts[2].toLongOrNull() == null) continue
        val entryUid = boundedStoredUidOrNull(parts[1]) ?: continue
        // A handled mark made signed-out (blank uid) or
        // checked before auth restores (blank actor) still
        // suppresses — that timing gap re-prompted forever.
        // Two different real accounts never suppress each
        // other.
        if (boundedPendingCodeKey(parts[0]) == normalized &&
            (entryUid.isEmpty() || uid.isEmpty() || entryUid == uid)
        ) {
            return true
        }
    }
    return false
}

/**
 * Well-shaped handled entries only, deduped per (code, uid)
 * keeping the newest, capped newest-first. NO expiry prune:
 * handled means handled for good (owner rule above).
 * Pure for tests.
 */
internal fun prunedHandledInviteEntries(
    entries: Set<String>,
    cap: Int = PendingInviteStore.MAX_CLIPBOARD_DISMISSALS
): Set<String> {
    val newestByKey =
        LinkedHashMap<Pair<String, String>, Pair<String, Long>>()
    var examined = 0
    for (entry in entries) {
        if (++examined > MAX_DISMISSAL_EXAMINED) break
        if (entry.length > 256) continue
        val parts = entry.split("|")
        if (parts.size != 3) continue
        val canonicalCode = boundedPendingCodeKey(parts[0]) ?: continue
        val owner = boundedStoredUidOrNull(parts[1]) ?: continue
        val at = parts[2].toLongOrNull() ?: continue
        val key = canonicalCode to owner
        val existing = newestByKey[key]
        if (existing == null || at > existing.second) {
            newestByKey[key] = "$canonicalCode|$owner|$at" to at
        }
    }
    return newestByKey.values
        .sortedByDescending { it.second }
        .take(cap)
        .mapTo(mutableSetOf()) { it.first }
}

/**
 * True when [code] is the invite code of a group the user
 * already belongs to — the prompt must never show for it.
 * Both sides canonicalize the bounded way, so a lowercase /
 * padded stored group code still matches. Pure for tests.
 */
fun isInviteCodeForJoinedGroup(
    code: String,
    joinedInviteCodes: Collection<String>
): Boolean {
    val normalized = boundedPendingCodeKey(code) ?: return false
    return joinedInviteCodes.any {
        boundedPendingCodeKey(it) == normalized
    }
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
/** Round 13 Area B P3: what a fresh invite tap did. */
enum class PendingInviteSaveResult {
    /** Stored (or replaced this account's own / an unbound code). */
    SAVED,
    /**
     * Kept the stored code: it is bound to a DIFFERENT account
     * and must not be clobbered. The tapped code is NOT lost
     * silently — a notice is stored for the tapping account
     * (see PendingInviteStore.consumeKeptInviteNotice) and the
     * caller surfaces it at once.
     */
    KEPT_OTHER_ACCOUNT,
    /** Not a well-formed code; nothing stored. */
    INVALID
}

object PendingInviteStore {
    private const val PREFS = "pending_invite"
    private const val KEY_CODE = "pending_code"
    private const val KEY_SAVED_AT_MILLIS = "pending_saved_at_millis"
    private const val KEY_BOUND_USER_ID = "pending_bound_user_id"
    // Round 13 P3: the tapped code that could not replace
    // another account's bound invite, kept as a one-shot
    // notice for the tapping account (blank = tapped signed
    // out; shown to whoever signs in next) instead of being
    // silently dropped.
    private const val KEY_KEPT_NOTICE_CODE = "kept_notice_code"
    private const val KEY_KEPT_NOTICE_USER_ID = "kept_notice_user_id"
    private const val KEY_KEPT_NOTICE_AT_MILLIS = "kept_notice_at_millis"
    // Round 14 Area B P3-4: kept notices are PER-ACCOUNT
    // entries "code|userId|atMillis" (blank userId = tapped
    // signed out). The old single global slot let account
    // B's kept tap overwrite account A's notice, and a
    // successful save by anyone cleared everyone's. The
    // legacy slot migrates into the set on first touch.
    private const val KEY_KEPT_NOTICE_ENTRIES = "kept_notice_entries"

    // Round 38 Area B F5: kept-notice bounds (see
    // readKeptNotices / boundedKeptNotices).
    // Round 39 Area B N1: the scan bound is far above
    // the keep bound (64) and counts DISTINCT valid
    // notices — 512 invalid/duplicate/expired entries
    // in arbitrary set order used to crowd a live
    // notice past the scan, and the next whole-set
    // write erased it silently. Entries past the
    // examined bound are preserved aside (bounded)
    // before any write can erase them.
    private const val MAX_KEPT_NOTICE_SCAN = 65_536
    private const val MAX_KEPT_NOTICE_EXAMINED = 262_144
    private const val MAX_KEPT_NOTICE_ENTRY_CHARS = 256
    private const val MAX_KEPT_NOTICES_PER_OWNER = 4
    private const val MAX_KEPT_NOTICES_TOTAL = 64

    // Round 45 Area B audit: the only separator-
    // joined stores here are this kept-notice entry
    // and the clipboard-dismissal entry (both
    // "CODE|uid|stamp"), plus the beyond-scan
    // preservation text joined by "\n". Code is
    // canonical [A-Z0-9]{6} and stamp a Long at
    // every encode site, so neither can carry a
    // separator; the uid/owner is separator-judged
    // at every write/read judge (boundedStoredUid-
    // OrNull, mark/kept write, legacy sentinel).
    // The pending slot itself is separate keys, so
    // a bound uid there is never joined or split.
    private data class KeptNotice(
        val code: String,
        val owner: String,
        val atMillis: Long
    ) {
        fun encode(): String = code + "|" + owner + "|" + atMillis
    }

    private fun readKeptNotices(
        prefs: android.content.SharedPreferences,
        nowMillis: Long = System.currentTimeMillis()
    ): MutableList<KeptNotice> {
        val notices = mutableListOf<KeptNotice>()
        // Round 34 Area B F1: corrupt-typed stores read
        // recovered-or-absent (raw preserved aside),
        // never crash; the next writeKeptNotices would
        // otherwise silently drop the owed notices.
        // Round 35 Area B F4: a corrupt/unreadable
        // notice stamp must not silently drop the
        // notice — it read as epoch 0 (or the entry
        // was skipped) and the next write erased it
        // as expired. An unparseable / non-positive /
        // future stamp is treated as fresh (now); the
        // next writeKeptNotices persists that stamp,
        // so the TTL runs from the first readable
        // touch instead of the notice dying unseen.
        // Round 38 Area B F5: bounded scan — the whole
        // set was walked with no cap, no dedupe, and
        // unbounded entry/owner shapes. Entries are
        // "CODE|owner|stamp" (owner <= 128), so an
        // over-long entry cannot be a stored notice.
        var examined = 0
        val newestByOwnerCode =
            LinkedHashMap<Pair<String, String>, KeptNotice>()
        val beyondScan = mutableListOf<String>()
        var beyondChars = 0
        var beyondExamined = 0
        for (entry in prefs
            .safeGetStringSetPreserving(KEY_KEPT_NOTICE_ENTRIES)
        ) {
            if (++examined > MAX_KEPT_NOTICE_EXAMINED ||
                newestByOwnerCode.size >= MAX_KEPT_NOTICE_SCAN
            ) {
                // Beyond-scan entries: preserve a bounded
                // verbatim copy aside so the next
                // whole-set write cannot silently erase
                // a live notice this read never reached.
                if (entry.length <= MAX_KEPT_NOTICE_ENTRY_CHARS &&
                    beyondChars < 65_536
                ) {
                    beyondScan += entry
                    beyondChars += entry.length + 1
                }
                if (++beyondExamined >= 1_024) break
                continue
            }
            if (entry.length > MAX_KEPT_NOTICE_ENTRY_CHARS) continue
            val parts = entry.split("|")
            if (parts.size != 3) continue
            // Round 44 Area B F1: canonicalize on read.
            // The code was validated (lowercase/padded
            // accepted) but stored verbatim, so the
            // exact compares in save-clear / clearKept
            // missed it (stale toast after join), abc234
            // + ABC234 deduped as two cap slots, and
            // consume handed the padded form to the
            // toast. Owner span-judged the same way.
            val canonicalCode =
                boundedPendingCodeKey(parts[0]) ?: continue
            // Round 46 Area B F1: a sentinel owner part
            // (new NUL form, or the old padded
            // " corrupt-owner" encode) is PRESERVED as
            // the sentinel — hidden until expiry, never
            // trimmed into an actor-matchable uid and
            // never dropped as corrupt. An exact
            // "corrupt-owner" part is a real owner.
            val ownerPart = parts[1]
            val owner = if ('\u0000' in ownerPart ||
                (ownerPart.trim() == "corrupt-owner" &&
                    ownerPart != ownerPart.trim())
            ) {
                CORRUPT_OWNER_SENTINEL
            } else {
                boundedStoredUidOrNull(ownerPart) ?: continue
            }
            val parsedAt = parts[2].toLongOrNull()
            val at = if (parsedAt == null ||
                parsedAt <= 0L || parsedAt > nowMillis
            ) {
                nowMillis
            } else {
                parsedAt
            }
            // Dedupe during the scan, newest per
            // (owner, code) — duplicates never crowd
            // distinct live notices out of the bound.
            val notice = KeptNotice(canonicalCode, owner, at)
            val key = notice.owner to notice.code
            val existing = newestByOwnerCode[key]
            if (existing == null || at > existing.atMillis) {
                newestByOwnerCode[key] = notice
            }
        }
        if (beyondScan.isNotEmpty()) {
            prefs.preserveCorruptRaw(
                KEY_KEPT_NOTICE_ENTRIES,
                beyondScan.joinToString("\n")
            )
        }
        notices += newestByOwnerCode.values
        // Legacy single slot migrates in.
        // Round 44 Area B F1: canonicalized like the
        // set entries — a verbatim legacy abc234 /
        // padded code missed the same exact clears
        // and reached the toast verbatim.
        val legacyCode = boundedPendingCodeKey(
            prefs.safeGetStringPreserving(KEY_KEPT_NOTICE_CODE, null)
        )
        if (legacyCode != null) {
            // Round 42 Area B N2: mega legacy owner
            // length-judged before trim; it reads as
            // the corrupt-owner sentinel below.
            val recoveredOwnerRaw = prefs
                .safeGetStringPreserving(KEY_KEPT_NOTICE_USER_ID, "")
                .orEmpty()
            val recoveredOwner = boundedTrimmedOrNull(
                recoveredOwnerRaw, MAX_PADDED_ID_CHARS
            ).orEmpty()
            // Round 35 Area B F4: a present-but-corrupt
            // owner is not a signed-out (unbound) notice
            // the next account may claim — hide it
            // behind a sentinel owner until it expires,
            // like the pending-invite binding.
            val rawOwner = prefs.rawPrefValue(KEY_KEPT_NOTICE_USER_ID)
            // Round 44 Area B audit: a trimmed owner
            // past the real-uid bound (128) is corrupt
            // the same way — the set read would drop
            // its encoded entry on the next touch, so
            // hide it behind the sentinel instead of
            // writing a doomed entry that can crowd
            // the notice caps first.
            // Round 45 Area B P3: an owner carrying
            // '|' (or a newline) is the same doomed
            // encode ("CODE|a|b|stamp" splits in 4,
            // read drops it, and writeKeptNotices
            // removes the legacy keys) — sentinel-
            // hidden until expiry, never claimable
            // as an unbound notice.
            // Round 50 Area B F3: any non-blank
            // legacy owner outside the one uid
            // shape ("a/b", "a@b", "a b", control)
            // is the same doomed encode — the set
            // read's stored judge would drop it —
            // so it sentinel-hides like the
            // separator owner above.
            val legacyOwner = if ((rawOwner != null &&
                    rawOwner !is String &&
                    recoveredOwner.isBlank()) ||
                recoveredOwnerRaw.length > MAX_PADDED_ID_CHARS ||
                (recoveredOwner.isNotEmpty() &&
                    !isBoundedUidShape(recoveredOwner)) ||
                // Round 46 Area B F1: the old padded
                // sentinel shape migrates; an exact
                // "corrupt-owner" legacy owner is real.
                (recoveredOwner == "corrupt-owner" &&
                    recoveredOwnerRaw != recoveredOwner)
            ) {
                CORRUPT_OWNER_SENTINEL
            } else {
                recoveredOwner
            }
            // Round 38 Area B F5: the legacy notice is
            // superseded only by the SAME owner+code —
            // the old any-notice-for-this-owner check
            // dropped a legacy notice whenever a
            // different code's notice existed. Dedupe
            // below keeps the newest of the pair.
            val recoveredAt = prefs
                .safeGetLongPreserving(KEY_KEPT_NOTICE_AT_MILLIS, 0L)
            val at = if (recoveredAt <= 0L ||
                recoveredAt > nowMillis
            ) {
                nowMillis
            } else {
                recoveredAt
            }
            notices += KeptNotice(legacyCode, legacyOwner, at)
        }
        return boundedKeptNotices(notices).toMutableList()
    }

    /**
     * Round 38 Area B F5: dedupe per (owner, code)
     * keeping the newest, cap per owner and in total
     * (newest survive). A real store holds at most
     * one notice per account; the caps only bound a
     * corrupt set so it cannot crowd out or bury a
     * live notice.
     */
    private fun boundedKeptNotices(
        notices: List<KeptNotice>
    ): List<KeptNotice> {
        val newestByOwnerCode =
            LinkedHashMap<Pair<String, String>, KeptNotice>()
        for (notice in notices) {
            val key = notice.owner to notice.code
            val existing = newestByOwnerCode[key]
            if (existing == null ||
                notice.atMillis > existing.atMillis
            ) {
                newestByOwnerCode[key] = notice
            }
        }
        val perOwner = newestByOwnerCode.values
            .groupBy { it.owner }
            .values
            .flatMap { owned ->
                owned.sortedByDescending { it.atMillis }
                    .take(MAX_KEPT_NOTICES_PER_OWNER)
            }
        return perOwner
            .sortedByDescending { it.atMillis }
            .take(MAX_KEPT_NOTICES_TOTAL)
    }

    private fun writeKeptNotices(
        editor: android.content.SharedPreferences.Editor,
        notices: List<KeptNotice>
    ): android.content.SharedPreferences.Editor {
        val bounded = boundedKeptNotices(notices)
        editor.remove(KEY_KEPT_NOTICE_CODE)
            .remove(KEY_KEPT_NOTICE_USER_ID)
            .remove(KEY_KEPT_NOTICE_AT_MILLIS)
        if (bounded.isEmpty()) {
            editor.remove(KEY_KEPT_NOTICE_ENTRIES)
        } else {
            editor.putStringSet(
                KEY_KEPT_NOTICE_ENTRIES,
                bounded.map { it.encode() }.toSet()
            )
        }
        return editor
    }

    /** Clears the pending-invite slot and its preserved raws. */
    private fun clearPendingInviteSlot(
        prefs: android.content.SharedPreferences
    ) {
        prefs.edit()
            .remove(KEY_CODE)
            .remove(KEY_SAVED_AT_MILLIS)
            .remove(KEY_BOUND_USER_ID)
            .removeCorruptRaw(KEY_CODE)
            .removeCorruptRaw(KEY_SAVED_AT_MILLIS)
            .removeCorruptRaw(KEY_BOUND_USER_ID)
            .commit()
    }
    private const val KEY_DISMISSED_CLIPBOARD_CODE = "dismissed_clipboard_code"
    // Round 6 P3: per-user, expiring dismissals (see
    // isClipboardDismissalActive). The legacy single-code key
    // above is dropped on first use — its owner is unknown.
    private const val KEY_DISMISSED_CLIPBOARD_ENTRIES = "dismissed_clipboard_entries"
    // Owner rule (16 Dec 2026): handled invite codes
    // ("CODE|userId|handledAtMillis"), no expiry — see
    // isHandledInviteActive. Marked on join / dismiss /
    // already-member so the prompt never repeats per code.
    private const val KEY_HANDLED_INVITE_ENTRIES = "handled_invite_entries"

    // Round 4 Area B P3: a persisted invite EXPIRES and is
    // ACCOUNT-BOUND. Before, a link tapped once (signed out, or
    // by account A with a transient failure) auto-joined whoever
    // signed in next on this phone, however much later. Seven
    // days covers install + sign-in + setup with room to spare;
    // after that the user taps the link again.
    const val PENDING_INVITE_TTL_MILLIS = 7L * 24L * 60L * 60L * 1000L

    // Round 17 Area B P3-1: every write below COMMITs,
    // never apply() — the pending invite / kept notice /
    // clipboard dismissal exist exactly to survive
    // process death (install, sign-in, setup); an
    // apply() lost in the async flush window lost the
    // owed join the store was created to keep.
    fun save(
        context: Context,
        code: String,
        userId: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ): PendingInviteSaveResult {
        // Round 6 P2/P3: only a well-formed code is ever
        // persisted (a malformed pending code retried forever
        // and could never clear), and another account's bound
        // code is never clobbered (shouldSavePendingInvite).
        // Round 17 P3-11: validate the RAW shape first —
        // uppercasing first manufactured a valid code
        // from ß (-> SS: "ABC2ß" became "ABC2SS").
        // Round 42 Area B N2: length-judged code/uid
        // before any trim; a mega actor uid stores as
        // unbound, never as a mega binding.
        if (!InviteLink.isValidInviteCode(code)) {
            return PendingInviteSaveResult.INVALID
        }
        val normalized = boundedTrimmedOrNull(
            code, InviteLink.MAX_PADDED_CODE_CHARS
        ).orEmpty().uppercase(java.util.Locale.US)
        val actorUid = boundedPendingActorUid(userId)
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Round 34 Area B F1: corrupt-typed existing
        // invite reads recovered-or-absent (raw preserved
        // aside), never crash. A present-but-unrecoverable
        // code, or a live code whose stamp/binding is
        // unrecoverable, cannot be proven expired or
        // unbound — it is treated as another account's
        // bound invite (kept-notice path below) instead
        // of being clobbered on a default read.
        // Round 35 Area B F2: that protection is bounded
        // by the stamp (pendingInviteSlotReapable) — a
        // slot proven expired, or an unrecoverable code
        // with no readable stamp, is reaped by this save
        // instead of bricking every future tap forever.
        val existingCode =
            prefs.safeGetStringPreserving(KEY_CODE, null)
        val existingSavedAtMillis =
            prefs.safeGetLongPreserving(KEY_SAVED_AT_MILLIS, 0L)
        val existingBoundUserId = prefs
            .safeGetStringPreserving(KEY_BOUND_USER_ID, "")
            .orEmpty()
        val rawCode = prefs.rawPrefValue(KEY_CODE)
        val existingUnrecoverable =
            (rawCode != null && rawCode !is String &&
                boundedIsBlank(existingCode)) ||
                (!boundedIsBlank(existingCode) &&
                    ((prefs.rawPrefValue(KEY_SAVED_AT_MILLIS)
                        ?.let { it !is Long } == true &&
                        existingSavedAtMillis <= 0L) ||
                        (prefs.rawPrefValue(KEY_BOUND_USER_ID)
                            ?.let { it !is String } == true &&
                            boundedIsBlank(existingBoundUserId))))
        val slotReapable = pendingInviteSlotReapable(
            existingCode = existingCode,
            codePresent = rawCode != null,
            existingSavedAtMillis = existingSavedAtMillis,
            nowMillis = nowMillis
        )
        if (!slotReapable && (existingUnrecoverable ||
                !shouldSavePendingInvite(
                    existingCode = existingCode,
                    existingSavedAtMillis = existingSavedAtMillis,
                    existingBoundUserId = existingBoundUserId,
                    newUserId = userId,
                    nowMillis = nowMillis
                ))
        ) {
            // Round 13 P3: explicit feedback path — the bound
            // invite stays, and the tapped code is stored as a
            // one-shot notice for the tapping account so the
            // user learns why nothing joined and can still
            // enter the code manually. Never silent.
            // Per-account: replace only this account's own
            // notice; other accounts' notices survive.
            // Round 47 Area B F2: an invalid actor reads
            // blank at the judge but is not the signed-out
            // owner — its blank must not replace (erase)
            // the unbound notices either.
            val notices = readKeptNotices(prefs, nowMillis)
            notices.removeAll {
                it.owner == actorUid &&
                    (actorUid.isNotEmpty() ||
                        boundedActorIsSignedOut(userId))
            }
            // Round 44 Area B audit: an actor uid past
            // the real-uid bound (128 trimmed) can
            // never be read back as a notice owner
            // (read gate) — writing it only crowds the
            // notice caps before the next read drops
            // it. The KEPT result still surfaces.
            // Round 45 Area B P3: same for an actor
            // uid carrying '|' / a newline — its
            // encoded entry splits in 4 and the
            // notice is lost on the next read, so
            // store nothing for it.
            // Round 46 Area B F1: a non-blank actor the
            // judge reads blank (mega / NUL-carrying)
            // is NOT signed out — storing its notice
            // unbound handed it to the next account.
            // Store nothing for it, like the separator
            // actor above.
            if (actorUid.length <= 128 &&
                (actorUid.isNotEmpty() ||
                    boundedActorIsSignedOut(userId)) &&
                actorUid.none {
                    it == '|' || it == '\n' || it == '\r' ||
                        it == '\u0000'
                }
            ) {
                notices += KeptNotice(normalized, actorUid, nowMillis)
            }
            writeKeptNotices(prefs.edit(), notices).commit()
            return PendingInviteSaveResult.KEPT_OTHER_ACCOUNT
        }
        // Round 14 P3-4: a successful save clears only the
        // saver's own (or an unbound) notice for THIS code —
        // never another account's notice.
        // Round 47 Area B F2: an invalid actor (blank at
        // the judge, non-blank raw) clears neither its
        // "own" nor the unbound notice — only a real
        // account or a truly signed-out save does.
        val notices = readKeptNotices(prefs, nowMillis)
        notices.removeAll {
            it.code == normalized &&
                (actorUid.isNotEmpty() ||
                    boundedActorIsSignedOut(userId)) &&
                (it.owner == actorUid || it.owner.isEmpty())
        }
        writeKeptNotices(
            prefs.edit()
                .putString(KEY_CODE, normalized)
                .putLong(KEY_SAVED_AT_MILLIS, nowMillis)
                .putString(KEY_BOUND_USER_ID, actorUid),
            notices
        ).commit()
        return PendingInviteSaveResult.SAVED
    }

    /**
     * Round 13 P3: the one-shot kept-invite notice for
     * [userId] — the code they tapped while another account's
     * invite was bound on this phone. Consuming clears it.
     * A notice tapped signed-out (blank owner) is shown to
     * the next account that reaches the app; a notice owned
     * by a different account stays hidden. Expired notices
     * (same TTL as the invite itself) drop silently.
     */
    fun consumeKeptInviteNotice(
        context: Context,
        userId: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ): String? {
        // Round 46 Area B F1: a non-blank actor the
        // judge reads blank (mega / NUL-carrying) is
        // not the signed-out claimer — it must not
        // consume an unbound (or sentinel) notice.
        if (!boundedActorIsSignedOut(userId) &&
            boundedPendingActorUid(userId).isEmpty()
        ) {
            return null
        }
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val notices = readKeptNotices(prefs, nowMillis)
        if (notices.isEmpty()) return null
        // Expired notices (same TTL as the invite itself)
        // drop silently — per entry, so one account's
        // expired notice never hides another's live one.
        val live = notices.filter {
            it.atMillis > 0L && it.atMillis <= nowMillis &&
                nowMillis - it.atMillis <= PENDING_INVITE_TTL_MILLIS
        }.toMutableList()
        val me = boundedPendingActorUid(userId)
        val mine = live.firstOrNull { it.owner == me && me.isNotEmpty() }
            ?: live.firstOrNull { it.owner.isEmpty() }
        if (mine != null) live.remove(mine)
        if (live.size != notices.size || mine != null ||
            prefs.contains(KEY_KEPT_NOTICE_CODE)
        ) {
            writeKeptNotices(prefs.edit(), live).commit()
        }
        return mine?.code
    }

    /**
     * Round 14 Area B P3-4: a MANUAL join (success or a
     * definitive invalid code) resolves this account's kept
     * notice for the code — the old global slot surfaced
     * later as a stale "enter this code manually" prompt
     * for a group already joined. Clears the actor's entry
     * and any unbound entry for the code; other accounts'
     * notices stay.
     */
    fun clearKeptInviteNotice(
        context: Context,
        code: String,
        userId: String = ""
    ) {
        if (!InviteLink.isValidInviteCode(code)) return
        val normalized = boundedTrimmedOrNull(
            code, InviteLink.MAX_PADDED_CODE_CHARS
        ).orEmpty().uppercase(java.util.Locale.US)
        val actorUid = boundedPendingActorUid(userId)
        // Round 46 Area B F1: as consume — an invalid
        // non-blank actor clears nothing, not even an
        // unbound notice.
        if (!boundedActorIsSignedOut(userId) &&
            actorUid.isEmpty()
        ) return
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val notices = readKeptNotices(prefs)
        val kept = notices.filterNot {
            it.code == normalized &&
                (it.owner == actorUid || it.owner.isEmpty())
        }
        if (kept.size != notices.size ||
            prefs.contains(KEY_KEPT_NOTICE_CODE)
        ) {
            writeKeptNotices(prefs.edit(), kept).commit()
        }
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
        // Round 34 Area B F1: peek runs on cold start
        // (MainActivity.onCreate) — a corrupt-typed
        // pending invite must read recovered-or-absent
        // (raw preserved aside), never crash the launch.
        val recoveredCode = prefs
            .safeGetStringPreserving(KEY_CODE, null)
            ?.takeIf { !boundedIsBlank(it) }
        if (recoveredCode == null) {
            // Round 35 Area B F2: a present-but-
            // unrecoverable code used to return null
            // here before any expiry judgement, so the
            // slot was never reaped and blocked every
            // future save forever. Judge expiry from
            // the stamp even though the code is
            // unreadable; reap when reapable, keep the
            // bounded protection window otherwise.
            val rawCode = prefs.rawPrefValue(KEY_CODE)
            if (rawCode != null && pendingInviteSlotReapable(
                    existingCode = null,
                    codePresent = true,
                    existingSavedAtMillis = prefs
                        .safeGetLongPreserving(
                            KEY_SAVED_AT_MILLIS, 0L
                        ),
                    nowMillis = nowMillis
                )
            ) {
                clearPendingInviteSlot(prefs)
            }
            return null
        }
        // Round 6 P2: a malformed stored code (legacy save,
        // tampered prefs) can never join — drop it instead of
        // retrying it on every cold start forever.
        // Round 44 Area B audit: peek returns the
        // CANONICAL code, never the verbatim stored
        // form — callers compare it exactly (re-peek
        // equality, settled-vs-clipboard), and a
        // padded/lowercase return mismatched the
        // canonical clipboard code, re-prompting for
        // a group already joined.
        val code = boundedPendingCodeKey(recoveredCode)
        if (code == null) {
            clearPendingInviteSlot(prefs)
            return null
        }
        var savedAt = prefs.safeGetLongPreserving(KEY_SAVED_AT_MILLIS, 0L)
        // Round 34 Area B F1: a present-but-unrecoverable
        // save stamp is not a legacy no-stamp entry — the
        // code is live and owed, its age merely unreadable
        // (raw preserved aside). Re-stamp now so the TTL
        // runs from the first readable peek instead of
        // dropping the owed join as expired.
        val rawSavedAt = prefs.rawPrefValue(KEY_SAVED_AT_MILLIS)
        if (rawSavedAt != null && rawSavedAt !is Long &&
            savedAt <= 0L
        ) {
            savedAt = nowMillis
            prefs.edit()
                .putLong(KEY_SAVED_AT_MILLIS, nowMillis)
                .commit()
        }
        val boundUserId = prefs
            .safeGetStringPreserving(KEY_BOUND_USER_ID, "")
            .orEmpty()
        // Round 34 Area B F1: a present-but-unrecoverable
        // binding cannot be proven unbound — judge it as
        // bound to someone else (hidden, kept until
        // expiry) rather than letting the next account
        // claim another account's invite. Expiry is
        // still judged first inside the decision.
        val rawBound = prefs.rawPrefValue(KEY_BOUND_USER_ID)
        val boundForDecision = if (rawBound != null &&
            rawBound !is String && boundedIsBlank(boundUserId)
        ) {
            CORRUPT_BOUND_SENTINEL
        } else {
            boundUserId
        }
        return when (
            pendingInvitePeekDecision(savedAt, boundForDecision, userId, nowMillis)
        ) {
            PendingInvitePeekDecision.DROP_EXPIRED -> {
                clearPendingInviteSlot(prefs)
                null
            }
            PendingInvitePeekDecision.KEEP_HIDDEN -> null
            PendingInvitePeekDecision.CLAIM_AND_RETURN -> {
                prefs.edit().putString(
                    KEY_BOUND_USER_ID,
                    boundedPendingActorUid(userId)
                ).commit()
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
        // Round 34 Area B F1: corrupt-typed reads
        // recovered-or-absent; an unrecoverable code
        // never matches the expected code, so nothing
        // is cleared on a guess.
        val boundUserId = prefs
            .safeGetStringPreserving(KEY_BOUND_USER_ID, "")
            .orEmpty()
        // Round 36 Area B F3: a present-but-corrupt
        // binding is not unbound — peek/save already
        // sentinel-protect it, but clear read it as
        // blank, so another account's manual join of
        // the same code cleared account A's pending
        // slot. Same sentinel treatment here: the
        // slot survives until expiry/reap.
        val rawBound = prefs.rawPrefValue(KEY_BOUND_USER_ID)
        val boundForDecision = if (rawBound != null &&
            rawBound !is String && boundedIsBlank(boundUserId)
        ) {
            CORRUPT_BOUND_SENTINEL
        } else {
            boundUserId
        }
        if (shouldClearPendingInviteForAccount(
                prefs.safeGetStringPreserving(KEY_CODE, null),
                expectedCode, boundForDecision, userId
            )
        ) {
            clearPendingInviteSlot(prefs)
        }
    }

    // Round 39 Area B N5: dismissal set bound. The
    // old mark pruned only expired entries — a corrupt
    // set of live-shaped entries grew without cap and
    // was scanned whole on every cold start.
    internal const val MAX_CLIPBOARD_DISMISSALS = 256

    // Round 42 Area B N4: examined/distinct scan caps
    // (kept-notice pattern). The whole corrupt set
    // was walked with no examined cap, and the
    // whole-set write then erased anything a capped
    // scan would not have reached.
    internal const val MAX_DISMISSAL_SCAN = 65_536
    internal const val MAX_DISMISSAL_EXAMINED = 262_144

    /**
     * Live, well-shaped dismissals only, deduped per
     * (code, uid) keeping the newest, capped newest-
     * first. Pure for tests.
     */
    internal fun prunedClipboardDismissals(
        entries: Set<String>,
        nowMillis: Long
    ): Set<String> =
        prunedClipboardDismissalsWithOverflow(
            entries, nowMillis
        ).first

    /**
     * Round 42 Area B N4: [prunedClipboardDismissals]
     * plus the beyond-scan entries preserved aside
     * (bounded verbatim text, or null) so a caller's
     * whole-set write cannot silently erase a live
     * dismissal this scan never reached.
     */
    internal fun prunedClipboardDismissalsWithOverflow(
        entries: Set<String>,
        nowMillis: Long
    ): Pair<Set<String>, String?> {
        val newestByKey =
            LinkedHashMap<Pair<String, String>, Pair<String, Long>>()
        val beyondScan = mutableListOf<String>()
        var beyondChars = 0
        var beyondExamined = 0
        var examined = 0
        for (entry in entries) {
            if (++examined > MAX_DISMISSAL_EXAMINED ||
                newestByKey.size >= MAX_DISMISSAL_SCAN
            ) {
                if (entry.length <= MAX_KEPT_NOTICE_ENTRY_CHARS &&
                    beyondChars < 65_536
                ) {
                    beyondScan += entry
                    beyondChars += entry.length + 1
                }
                if (++beyondExamined >= 1_024) break
                continue
            }
            if (entry.length > MAX_KEPT_NOTICE_ENTRY_CHARS) continue
            val parts = entry.split("|")
            if (parts.size != 3) continue
            // Round 44 Area B F2: judge the uid by its
            // trimmed span (<= 128, kept-notice parity),
            // not its raw padded length. The raw gate
            // erased an entry isClipboardDismissal-
            // Active had just matched (padded uid), so
            // the next mark/read-prune whole-set write
            // dropped it and the prompt repeated.
            // Span-judged — no mega trim copy.
            val canonicalCode =
                boundedPendingCodeKey(parts[0]) ?: continue
            val owner =
                boundedStoredUidOrNull(parts[1]) ?: continue
            val at = parts[2].toLongOrNull() ?: continue
            if (at <= 0L || at > nowMillis ||
                nowMillis - at > PENDING_INVITE_TTL_MILLIS
            ) {
                continue
            }
            // Round 43 Area B F3: dedupe on the
            // canonical code + trimmed uid, so a
            // lowercase and an uppercase entry for the
            // same dismissal are one, not two cap slots.
            // Round 44 Area B audit: the retained entry
            // is re-encoded canonical (code + uid), so
            // the healed store compares exact everywhere
            // instead of carrying the verbatim form on.
            val key = canonicalCode to owner
            val existing = newestByKey[key]
            if (existing == null || at > existing.second) {
                newestByKey[key] =
                    "$canonicalCode|$owner|$at" to at
            }
        }
        val pruned = newestByKey.values
            .sortedByDescending { it.second }
            .take(MAX_CLIPBOARD_DISMISSALS)
            .mapTo(mutableSetOf()) { it.first }
        return pruned to beyondScan
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n")
    }
    fun markClipboardDismissed(
        context: Context,
        code: String,
        userId: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Round 42 Area B N2: only a well-formed code
        // for a real (bounded) uid is ever stored —
        // a mega code/uid stored garbage entries.
        if (!InviteLink.isValidInviteCode(code)) {
            return
        }
        val normalized = boundedTrimmedOrNull(
            code, InviteLink.MAX_PADDED_CODE_CHARS
        ).orEmpty().uppercase(java.util.Locale.US)
        // Round 44 Area B audit: a trimmed uid past
        // the real-uid bound (128) can never survive
        // the prune/read gates — storing it wrote a
        // doomed entry (and pruned the whole set for
        // nothing). Parity with the stored judge.
        // Round 45 Area B P3: same for a uid
        // carrying '|' / a newline — the stored
        // "CODE|a|b|now" splits in 4, is never
        // active, and the prune drops it. Store
        // nothing, touch nothing.
        // Round 50 Area B F3: the writer judges by
        // the one actor judge — a phantom-shaped
        // uid ("a/b", "a@b", "a b", control) stores
        // nothing, and only a truly signed-out
        // actor stores the unbound dismissal.
        val uid = boundedPendingActorUid(userId)
        if (!boundedActorIsSignedOut(userId) &&
            uid.isEmpty()
        ) {
            return
        }
        // Prune expired/corrupt entries and cap on
        // write so the set stays bounded (N5).
        // Round 42 Area B N4: beyond-scan entries are
        // preserved aside before the whole-set write.
        val (pruned, overflow) =
            prunedClipboardDismissalsWithOverflow(
                prefs.safeGetStringSetPreserving(
                    KEY_DISMISSED_CLIPBOARD_ENTRIES
                ),
                nowMillis
            )
        if (overflow != null) {
            prefs.preserveCorruptRaw(
                KEY_DISMISSED_CLIPBOARD_ENTRIES, overflow
            )
        }
        val kept = pruned.filterNot { entry ->
            val parts = entry.split("|")
            // Round 43 Area B F3: replace a lowercase/
            // padded entry for this code too, not only
            // the exact-uppercase form.
            parts.size == 3 &&
                boundedPendingCodeKey(parts[0]) == normalized &&
                boundedStoredUidOrNull(parts[1]) == uid
        }.toMutableSet()
        kept.add("$normalized|$uid|$nowMillis")
        prefs.edit()
            .putStringSet(
                KEY_DISMISSED_CLIPBOARD_ENTRIES,
                prunedClipboardDismissals(kept, nowMillis)
            )
            .remove(KEY_DISMISSED_CLIPBOARD_CODE)
            .commit()
    }

    fun isClipboardDismissed(
        context: Context,
        code: String,
        userId: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val entries = prefs
            .safeGetStringSetPreserving(KEY_DISMISSED_CLIPBOARD_ENTRIES)
        // Round 39 Area B N5: an oversized corrupt set
        // is pruned back to the cap on read, not just
        // on the next mark — the cold-start check must
        // not scan it whole forever.
        val bounded = if (entries.size > MAX_CLIPBOARD_DISMISSALS) {
            val (pruned, overflow) =
                prunedClipboardDismissalsWithOverflow(
                    entries, nowMillis
                )
            // Round 42 Area B N4: preserve beyond-scan
            // entries aside before the whole-set write
            // erases them.
            if (overflow != null) {
                prefs.preserveCorruptRaw(
                    KEY_DISMISSED_CLIPBOARD_ENTRIES, overflow
                )
            }
            pruned.also {
                prefs.edit()
                    .putStringSet(KEY_DISMISSED_CLIPBOARD_ENTRIES, it)
                    .apply()
            }
        } else {
            entries
        }
        return isClipboardDismissalActive(bounded, code, userId, nowMillis)
    }

    /**
     * Owner rule (16 Dec 2026): persist that this invite
     * code was handled (joined / dismissed / already a
     * member) so no automatic join prompt ever repeats for
     * it on later app opens. Commit, never apply — it must
     * survive process death exactly like the dismissal.
     */
    // Synchronized: the join processor thread and the UI
    // clipboard path can mark two codes at once; an unlocked
    // read-modify-write lost one mark and the prompt repeated.
    @Synchronized
    fun markInviteHandled(
        context: Context,
        code: String,
        userId: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ) {
        if (!InviteLink.isValidInviteCode(code)) return
        val normalized = boundedTrimmedOrNull(
            code, InviteLink.MAX_PADDED_CODE_CHARS
        ).orEmpty().uppercase(java.util.Locale.US)
        val uid = boundedPendingActorUid(userId)
        if (!boundedActorIsSignedOut(userId) && uid.isEmpty()) {
            return
        }
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val kept = prunedHandledInviteEntries(
            prefs.safeGetStringSetPreserving(KEY_HANDLED_INVITE_ENTRIES)
        ).filterNot { entry ->
            val parts = entry.split("|")
            parts.size == 3 &&
                boundedPendingCodeKey(parts[0]) == normalized &&
                boundedStoredUidOrNull(parts[1]) == uid
        }.toMutableSet()
        kept.add("$normalized|$uid|$nowMillis")
        prefs.edit()
            .putStringSet(
                KEY_HANDLED_INVITE_ENTRIES,
                prunedHandledInviteEntries(kept)
            )
            .commit()
    }

    fun isInviteHandled(
        context: Context,
        code: String,
        userId: String = ""
    ): Boolean {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return isHandledInviteActive(
            prefs.safeGetStringSetPreserving(KEY_HANDLED_INVITE_ENTRIES),
            code, userId
        )
    }
}
