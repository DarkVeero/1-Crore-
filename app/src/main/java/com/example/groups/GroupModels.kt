package com.example.groups

import com.example.MAX_NAME_STRIP_WINDOW_CHARS
import com.example.MAX_PADDED_WIRE_CHARS
import com.example.firstSpeakableNameIndex
import com.example.stripInvisibleNameChars
import com.example.boundedNameForDisplay
import com.example.boundedTrimmedOrNull
import com.example.capErrorDetailText
import com.example.data.DuroodRepository
import java.text.NumberFormat
import java.time.LocalDate
import java.time.temporal.WeekFields
import java.util.Locale

/** A group can have at most this many owners. The creator is owner #1. */
const val MAX_GROUP_OWNERS = 5

/** Round 14 Area B P3-6: field-stamp keys (see GroupItem). */
object GroupFieldStamps {
    const val NAME = "name"
    const val WEEKLY_TARGET = "weeklyTarget"
    const val TARGET_PERIOD = "targetPeriod"
    const val OWNERS = "owners"
    const val INVITE_CODE = "inviteCode"
    val ALL = listOf(NAME, WEEKLY_TARGET, TARGET_PERIOD, OWNERS, INVITE_CODE)
}

enum class GroupType(val wireValue: String, val displayLabel: String) {
    MAIN_DUROOD("main_durood", "For Durood"),
    CUSTOM_ZIKR("custom_zikr", "Other Zikr");

    companion object {
        fun fromWire(raw: String?): GroupType {
            // Round 42 Area B N1: raw length before
            // trim/lowercase — a mega wire value reads
            // as the default, never scanned whole.
            // Padded-short values trim as before.
            return when (
                boundedTrimmedOrNull(raw, MAX_PADDED_WIRE_CHARS)
                    ?.lowercase()
            ) {
                "custom_zikr", "zikr" -> CUSTOM_ZIKR
                else -> MAIN_DUROOD
            }
        }
    }
}

enum class GroupCelebrationType(val wireValue: String) {
    WEEKLY_TOP_3_GROUP("weekly_top_3_group"),
    WEEKLY_TOP_3_PRIVATE("weekly_top_3_private"),
    TARGET_1_LAKH("target_1_lakh"),
    TARGET_1_CRORE("target_1_crore"),
    // Fix 314 (6 Dec 2026): the group's weekly target (owner-set, repeats
    // every week). COMPLETE fires when the week's total reaches the target;
    // MISSED fires when a week closes below it. Both carry the group name
    // (members are in different groups) and show on app open, once per
    // week per group per member (seen-ids in GroupCelebrationStore).
    WEEKLY_TARGET_COMPLETE("weekly_target_complete"),
    WEEKLY_TARGET_MISSED("weekly_target_missed");

    companion object {
        fun fromWire(raw: String?): GroupCelebrationType {
            // Round 42 Area B N1: see GroupType.fromWire.
            val clean = boundedTrimmedOrNull(
                raw, MAX_PADDED_WIRE_CHARS
            )?.lowercase()
            return entries.firstOrNull {
                it.wireValue == clean
            } ?: WEEKLY_TOP_3_GROUP
        }
    }
}

data class GroupMemberProgress(
    val userId: String,
    val displayName: String,
    val todayCount: Long,
    val todayDateKey: String,
    val lifetimeTotalCount: Long,
    val weeklyCount: Long = 0L,
    val weeklyDateKey: String = "",
    val updatedAtMillis: Long = 0L,
    // Round 1 Area B P2-9: when this member joined (0 = unknown, legacy
    // rows). Days before the join date are never this member's group
    // history — the mirror push and the displays filter on it, so a
    // polluted member_history doc cleans itself on the next push.
    // Appended last so positional constructions keep compiling.
    val joinedAtMillis: Long = 0L,
    // Round 5 Area B P1: true when this row was SYNTHESIZED by
    // the parse reconcile (uid in memberIds, no members[] row
    // in the doc) — its zero counts are absence of data, not
    // proof the member read nothing. The history mirror must
    // never treat it as server-confirmed aggregates and cap
    // (wipe) the member's member_history doc to zero. Local
    // only: never written to Firestore; a real row written by
    // a stats/join push clears it.
    val statsRowSynthesized: Boolean = false,
    // Round 13 Area B P1: ids of the last stats pushes that
    // LANDED for this row (bounded, newest last). A push whose
    // commit outcome is ambiguous (timeout / denial after
    // commit / cancellation) is proven landed only by its id
    // appearing here on the server row, or by an exact counted-
    // field match — never by the server merely being at-or-
    // beyond the attempted values (an unchanged server is
    // beyond a REDUCTION, and a foreign push can be beyond a
    // positive delta that never landed). Written to Firestore
    // inside the member row; old clients ignore the key.
    val statsPushStamps: List<String> = emptyList(),
    // Round 20 Area B P2 (poison row): the VERBATIM cloud
    // members[] row this parsed row came from, when it came
    // from a cloud parse. A full-set write re-emits it
    // byte-identical while the parsed fields are unchanged,
    // so another member's drifted row (invalid date key,
    // W99, unchecked stamps, emoji name, +10min stamp) no
    // longer drifts through this phone's parse-sanitize and
    // bricks every honest write via the changed-row guard.
    // Only a row whose fields actually changed (the actor's
    // own row) is written canonical. Local-only: never
    // encoded to the registry JSON / backup.
    val rawFirestoreRow: Map<String, Any?>? = null
) {
    fun effectiveTodayCount(currentDateKey: String = LocalDate.now().toString()): Long {
        return if (todayDateKey == currentDateKey) todayCount.coerceAtLeast(0L) else 0L
    }

    fun effectiveWeeklyCount(currentWeekKey: String = GroupLogic.currentIsoWeekKey()): Long {
        return if (weeklyDateKey == currentWeekKey) weeklyCount.coerceAtLeast(0L) else 0L
    }
}

/**
 * Round 7 Area B P2: a server-confirmed read of one group —
 * when it was confirmed and the group version
 * (updatedAtMillis) that read actually saw. Celebration
 * freshness expires and never transfers to a newer local
 * version the server has not confirmed.
 */
data class GroupServerConfirmation(
    val atMillis: Long,
    val groupUpdatedAtMillis: Long
)

data class GroupCelebrationNotice(
    val id: String,
    val groupId: String,
    val groupName: String,
    val type: GroupCelebrationType,
    val title: String,
    val message: String,
    val targetUserId: String? = null,
    val topMemberNames: List<String> = emptyList(),
    val createdAtMillis: Long = 0L
)

// Fix 320 (9 Dec 2026, owner order — replaces Fix 313): one member's
// GROUP-ONLY Durood daily record inside a group, mirrored at
// groups/{groupId}/member_history/{userId}. The days map is dateKey ->
// count for counts added INSIDE this group only — the member's personal
// (main) Durood history NEVER enters it, so a group owner opening a
// member's history sees group counts only. Readable only by group
// members (rules).
data class MemberHistoryDoc(
    val userId: String = "",
    val displayName: String = "",
    val dailyTarget: Int = 0,
    val days: Map<String, Long> = emptyMap(),
    val updatedAtMillis: Long = 0L
)

data class GroupItem(
    val id: String,
    val name: String,
    val inviteCode: String,
    val type: GroupType,
    val zikrName: String? = null,
    val targetCount: Long = DuroodRepository.ONE_CRORE,
    val creatorUserId: String,
    /** Owner user ids (max MAX_GROUP_OWNERS). Empty on old data: see effectiveOwnerUserIds. */
    val ownerUserIds: List<String> = emptyList(),
    val members: List<GroupMemberProgress>,
    val serverTotalCount: Long? = null,
    val createdAtMillis: Long = 0L,
    val updatedAtMillis: Long = 0L,
    // Fix 314 (6 Dec 2026): the group's WEEKLY target (owner-set, repeats
    // every week automatically). null = no target set. Appended last so
    // existing positional GroupItem(...) calls keep compiling.
    val weeklyTargetCount: Long? = null,
    // Fix 324 Item 5 (G1): the target's period kind + the custom range.
    // WEEK repeats every ISO week; MONTH repeats every calendar month;
    // CUSTOM is the inclusive start..end range in the date keys below.
    // Default WEEK so old groups (no field) keep the weekly meaning.
    // Appended last so existing positional GroupItem(...) calls keep
    // compiling.
    val targetPeriodKind: GroupPeriodKind = GroupPeriodKind.WEEK,
    /** Inclusive custom-range start ("yyyy-MM-dd"); only for CUSTOM. */
    val targetPeriodStartDateKey: String = "",
    /** Inclusive custom-range end ("yyyy-MM-dd"); only for CUSTOM. */
    val targetPeriodEndDateKey: String = "",
    // Round 14 Area B P3-6: LOCAL-ONLY per-field stamps
    // (field key -> millis the field last changed on this
    // phone / was adopted from the cloud). The single
    // group updatedAtMillis bumps on every tap, so it
    // cannot tell a stale local name/target/owners from a
    // fresh one in a merge. Never written to Firestore
    // (the rules whitelist would deny it); rides the
    // local registry JSON and the backup encoding only.
    val fieldUpdatedAtMillis: Map<String, Long> = emptyMap(),
    // Round 20 Area B P1 (removed-member revocation): uids
    // an owner REMOVED from this group. Written to Firestore
    // as removedUserIds; the rules deny a removed uid the
    // group get (so a regenerated invite code cannot be read
    // back) and the self-join arm, until an owner clears the
    // list to re-invite. Self-leave never adds to it. Legacy
    // docs without the field parse as empty.
    val removedUserIds: List<String> = emptyList(),
    // Round 20 Area B P2 (poison row): verbatim cloud
    // members[] entries the parse reconcile dropped (ghost
    // rows, duplicate losers, non-map garbage). A full-set
    // write re-emits them (capacity permitting) instead of
    // dropping them all at once, so a mass-ghost doc does
    // not exceed the rules' changed-row diff cap and brick
    // stats/join/leave/rename/remove. Local-only.
    val rawExtraMemberRows: List<Any?> = emptyList()
) {
    /** Stamp for [field], 0 when never stamped locally. */
    fun fieldStamp(field: String): Long =
        fieldUpdatedAtMillis[field] ?: 0L

    /** Copy with [fields] stamped at [atMillis] (max wins). */
    fun withFieldStamps(atMillis: Long, vararg fields: String): GroupItem {
        if (fields.isEmpty() || atMillis <= 0L) return this
        val next = fieldUpdatedAtMillis.toMutableMap()
        var changed = false
        for (field in fields) {
            if (atMillis > (next[field] ?: 0L)) {
                next[field] = atMillis
                changed = true
            }
        }
        return if (changed) copy(fieldUpdatedAtMillis = next) else this
    }
    val memberCount: Int
        get() = members.size

    // C-P3-6: a group whose creatorUserId is blank (legacy/corrupt data) had
    // NO owner at all — nobody could delete or rename it, and the UI showed
    // the buttons to nobody. The earliest member is the effective owner.
    fun effectiveCreatorUserId(): String =
        creatorUserId.ifBlank { members.firstOrNull()?.userId ?: "" }

    // Multi-owner groups (max MAX_GROUP_OWNERS): the stored list wins; old
    // groups without it fall back to the single creator (or the earliest
    // member when even that is blank).
    // Round 2 Area B P1-4: departed owners heal EVERYWHERE — the
    // effective list is always a subset of the current members. A
    // stored owner who left / was removed (legacy doc, or a removal
    // whose owner list never updated) used to stay "owner" forever:
    // isOwner() said yes, owner-only UI showed, and every tx write
    // carrying the stale list was denied by the rules (owners must
    // be members). Round 3 Area B P1-1: if every stored owner
    // departed, ONLY the earliest member becomes sole owner — the
    // rules heal arm installs memberIds[0] and nothing else, so a
    // creator-preferring local fallback would write an owner list
    // the rules deny (and let a demoted creator reclaim ownership
    // by outliving the owners).
    fun effectiveOwnerUserIds(): List<String> {
        val memberIds = members.mapTo(mutableSetOf()) { it.userId }
        val stored = ownerUserIds
            .filter { it.isNotBlank() && it in memberIds }
            .distinct()
        if (stored.isNotEmpty()) return stored.take(MAX_GROUP_OWNERS)
        val fallback = members.firstOrNull()?.userId ?: ""
        return if (fallback.isNotBlank()) listOf(fallback) else emptyList()
    }

    fun isOwner(userId: String): Boolean =
        userId.isNotBlank() && effectiveOwnerUserIds().contains(userId)

    val effectiveZikrName: String
        get() = if (type == GroupType.CUSTOM_ZIKR) {
            // Round 41 Area B F1 (audit): bound
            // BEFORE trim — the old isNullOrBlank +
            // trim scanned / copied a corrupt mega
            // zikr name whole before the render
            // sites bounded it. Padded legit names
            // trim to the same label; blank mega
            // reads Durood.
            boundedNameForDisplay(zikrName, "Durood").trim()
        } else {
            "Durood"
        }

    val summedMemberTotal: Long
        get() = members.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }

    // Round 3 Area B P2-11: ALWAYS recompute from members[]. The
    // stored serverTotalCount is a client-written field the rules
    // can only bound approximately (they cannot iterate members[]
    // to sum lifetimes) — trusting it let one inflated write fake
    // the group total, progress and milestone celebrations. The
    // field still rides in the doc (recomputed on every write)
    // for old clients, but nothing here reads it.
    val effectiveGroupTotal: Long
        get() = summedMemberTotal

    val progressFraction: Float
        get() = if (targetCount <= 0L) {
            0f
        } else {
            (effectiveGroupTotal.toDouble() / targetCount.toDouble()).toFloat().coerceIn(0f, 1f)
        }

    // Adversarial trace fix (15 Dec 2026): ONE target basis for the
    // hub card and the detail screen. The detail bar/% already used
    // the weekly target when set (Fix 324 Item 6: all-time total
    // against the CURRENT target amount), while the hub card still
    // divided by the lifetime targetCount — the same group showed
    // two different progresses. Both screens now read these.
    val effectiveTargetCount: Long
        get() = if (type == GroupType.MAIN_DUROOD &&
            weeklyTargetCount != null && weeklyTargetCount > 0L
        ) {
            weeklyTargetCount
        } else {
            targetCount
        }

    val targetProgressFraction: Float
        get() = if (effectiveTargetCount <= 0L) {
            0f
        } else {
            (effectiveGroupTotal.toDouble() / effectiveTargetCount.toDouble())
                .toFloat().coerceIn(0f, 1f)
        }

    val progressPercentFormatted: String
        get() = String.format(Locale.US, "%.2f%%", progressFraction * 100f)

    fun rankedMembers(currentDateKey: String = LocalDate.now().toString()): List<GroupMemberProgress> {
        // Round 42 Area B N6: sort keys precomputed
        // ONCE per member — the selector form
        // recomputed the bounded name key (and the
        // today count) on every comparison.
        data class Ranked(
            val member: GroupMemberProgress,
            val lifetime: Long,
            val today: Long,
            val nameKey: String
        )
        return members.map { member ->
            Ranked(
                member,
                member.lifetimeTotalCount.coerceAtLeast(0L),
                member.effectiveTodayCount(currentDateKey),
                boundedNameForDisplay(member.displayName, "")
                    .lowercase(Locale.US)
            )
        }.sortedWith(
            compareByDescending<Ranked> { it.lifetime }
                .thenByDescending { it.today }
                .thenBy { it.nameKey }
                .thenBy { it.member.userId }
        ).map { it.member }
    }

    fun weeklyTopThree(): List<GroupMemberProgress> {
        // Round 42 Area B N6: keys precomputed once
        // (see rankedMembers).
        data class Ranked(
            val member: GroupMemberProgress,
            val weekly: Long,
            val lifetime: Long,
            val nameKey: String
        )
        return members
            .map { member ->
                Ranked(
                    member,
                    member.effectiveWeeklyCount(),
                    // Round 57 Area B: a corrupt
                    // negative lifetime tie-breaks
                    // as 0, exactly as
                    // rankedMembers already judged
                    // it — never below a real 0.
                    member.lifetimeTotalCount
                        .coerceAtLeast(0L),
                    boundedNameForDisplay(member.displayName, "")
                        .lowercase(Locale.US)
                )
            }
            .filter { it.weekly > 0L }
            .sortedWith(
                compareByDescending<Ranked> { it.weekly }
                    .thenByDescending { it.lifetime }
                    .thenBy { it.nameKey }
                    .thenBy { it.member.userId }
            )
            .take(3)
            .map { it.member }
    }
}

/**
 * Round 1 Area B P1-3: owners + creator after [removedUserId] leaves
 * or is removed. The creator slot transfers whenever the CREATOR is
 * the one going — even when other owners remain and even when the
 * creator had been demoted to a plain member. The old branches kept
 * creatorUserId pointing at the departed member whenever owners
 * remained, and firestore.rules (groupSelfLeave /
 * groupOwnerRemoveMember) require the incoming creator to be in
 * memberIds — so a demoted creator could never leave or be removed:
 * every cloud write was denied and the pending flag retried forever.
 * New creator = earliest remaining member. Owners: drop the removed
 * user; if none remain, the earliest remaining member becomes sole
 * owner; a group with no owners at all heals the same way.
 */
fun resolveOwnersAndCreatorAfterRemoval(
    remainingMembers: List<GroupMemberProgress>,
    currentOwners: List<String>,
    currentCreatorUserId: String,
    removedUserId: String
): Pair<List<String>, String> {
    val firstRemaining = remainingMembers.firstOrNull()?.userId ?: currentCreatorUserId
    val remainingOwners = currentOwners.filterNot { it == removedUserId }
    val nextOwners = remainingOwners.ifEmpty { listOf(firstRemaining) }
    val nextCreator = when {
        currentCreatorUserId == removedUserId -> firstRemaining
        currentCreatorUserId.isBlank() -> firstRemaining
        remainingMembers.none { it.userId == currentCreatorUserId } -> firstRemaining
        else -> currentCreatorUserId
    }
    return nextOwners to nextCreator
}

/** P1-3: creator for a write derived from [group] — heals a legacy
 * doc whose creator is no longer a member to the earliest member. */
fun healedCreatorUserId(group: GroupItem): String =
    group.creatorUserId.takeIf { creator -> group.members.any { it.userId == creator } }
        ?: group.members.firstOrNull()?.userId
        ?: group.creatorUserId

object GroupLogic {
    const val MAX_GROUPS_PER_USER = 5
    const val GROUP_SYNC_INTERVAL_MILLIS = 5L * 60L * 1000L
    const val DEFAULT_UNIFIED_GROUP_TARGET = 100_000L
    const val TARGET_ONE_LAKH = 100_000L
    const val TARGET_ONE_CRORE = 10_000_000L
    private const val INVITE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    // P3 (allocation): precompiled once — normalize/extract run on
    // every join-box keystroke and every registry scan.
    private val NON_ASCII_CODE_CHARS = Regex("[^A-Za-z0-9]")
    // Round 6 Area B P3 (URI parse strict): only OUR invite
    // host resolves a pasted link — the old any-host pattern
    // extracted a "code" from any site's /join/ path.
    // Round 9 Area B Share P3: the boundary also rejects a
    // hyphen or extra path segment — /join/ABC234-XYZ and
    // /join/ABC234/extra are not this group's link (the old
    // lookahead accepted the ABC234 prefix of both).
    // Round 58 Area B F6: the boundary set was
    // still short — @ ! | \ ' " < ` ^ $ * ( [
    // , ) = and 。 · – … after the six chars
    // extracted the ABC234 prefix in the join
    // box while the landing page / InviteLink
    // reject the whole value. Context-split:
    // value-internal marks (@ | \ ^ $ * ( [ { =,
    // plus & on a path and ? in a query value)
    // reject outright; sentence / closing marks
    // (! ' " < > ` , ) ] } 。 · • – — …) reject
    // only when another alphanumeric segment
    // rides straight after them, so a pasted
    // "(link)", "link, join karo" or a closing
    // quote still extracts. #frag / ?query on a
    // path and &param / #frag on a query stay
    // legit suffixes, exactly as both parsers
    // judge them.
    // Round 59 Area B F6: the boundary set
    // was still short — unicode / fullwidth
    // punctuation after the six chars
    // (ABC234§extra, ABC234！extra,
    // ABC234【extra】, ABC234．json and kin)
    // extracted the ABC234 prefix in the
    // join box. Same context-split as
    // Round 58: value-internal marks (§ ¶ †
    // ‡ ‰ ※ ⁄ ‖ ‐ ‑ ‒ and the opening
    // brackets 【 〔 〈 《 「 『, fullwidth
    // ＄ ％ ＊ ＋ － ． ／ ： ； ＝ ＠ ［ ＼ ＾
    // ＿ ｀ ｛ ｜ ～ （) reject outright;
    // sentence / closing marks (′ ″ ‹ › ‼
    // ⁇ ⁉ « » ¡ ¿ „ “ ” ‘ ’ ‚ ― and the
    // closing brackets 】 〕 〉 》 」 』,
    // fullwidth ！ ＂ ＇ ） ， ＜ ＞ ｝ ］)
    // reject only when another alphanumeric
    // segment (ASCII or fullwidth) rides
    // straight after them, so "【link】" or
    // a trailing ！ still extracts. The
    // fullwidth ＃ ？ ＆ keep the ASCII
    // context: ＃frag / ？query on a path
    // and ＆param / ＃frag on a query stay
    // legit suffixes, ＆ on a path and ？
    // in a query value reject, and all
    // three reject before a segment after
    // a label.
    // Round 61 Area B F10: the boundary
    // set was still short — Arabic /
    // Devanagari / Armenian / Ethiopic /
    // Tibetan / Myanmar / Khmer sentence
    // marks, halfwidth ｡､･, the small
    // forms ﹐﹑﹒﹔﹕﹖﹗︰, the vertical
    // presentation forms ︳︴︐︑ and
    // ⸮ ⁈ after the six chars extracted
    // the ABC234 prefix in the join box
    // (ABC234؟extra). Same context-split
    // as Rounds 58/59: a trailing mark
    // alone (or before a space) still
    // extracts, a mark with another
    // alphanumeric segment straight
    // after it rejects.
    // Round 62 Area B F7: ‽ ⸘ ꞉ ˸ ⠒
    // ︓ ։ ፥ join the soft marks — a
    // trailing mark alone extracts, a
    // mark with another alphanumeric
    // segment straight after it
    // rejects, same context-split.
    // Round 63 Area B F5: U+2236 U+205A
    // U+02D0 U+A4FD U+FF1A join the soft
    // marks too - the fullwidth colon leaves
    // the hard marks, so a trailing mark
    // alone (label or link) extracts and a
    // mark with another alphanumeric segment
    // straight after it still rejects.
    private val INVITE_EXTRACT_SOFT_MARKS =
        """!'"<>`,)\]}。·•–—…′″‹›‼⁇⁉«»¡¿""" +
            """„“”‘’‚―】〕〉》」』！＂＇），＜＞｝］""" +
            """؟؛،۔٪؉؊؋؎؏।॥՝՞՟።፣፤།။၊។｡､･﹐﹑﹒﹔﹕﹖﹗︰︳︴︐︑⸮⁈""" +
            """‽⸘꞉˸⠒︓։፥∶⁚ːꓽ："""
    private val INVITE_EXTRACT_HARD_MARKS =
        """§¶†‡‰※⁄‖‐‑‒【〔〈《「『""" +
            """＄％＊＋－．／；＝＠［＼＾＿｀｛｜～（"""
    private val INVITE_EXTRACT_SOFT_BOUNDARY =
        """(?![${INVITE_EXTRACT_SOFT_MARKS}]+""" +
            """[A-Za-z0-9Ａ-Ｚａ-ｚ０-９])"""
    private val INVITE_EXTRACT_PATH_BOUNDARY =
        """(?![A-Za-z0-9\-/%;+._~:@|\\^$*(\[={&＆""" +
            INVITE_EXTRACT_HARD_MARKS + """])""" +
            INVITE_EXTRACT_SOFT_BOUNDARY
    private val INVITE_EXTRACT_QUERY_BOUNDARY =
        """(?![A-Za-z0-9\-/%;+._~:@|\\^$*(\[={?？""" +
            INVITE_EXTRACT_HARD_MARKS + """])""" +
            INVITE_EXTRACT_SOFT_BOUNDARY
    private val INVITE_EXTRACT_LABEL_BOUNDARY =
        """(?![A-Za-z0-9\-/%;+._~:@|\\^$*(\[={""" +
            INVITE_EXTRACT_HARD_MARKS + """])""" +
            """(?![${INVITE_EXTRACT_SOFT_MARKS}?#&？＃＆]+""" +
            """[A-Za-z0-9Ａ-Ｚａ-ｚ０-９])"""
    // Owner report 22 Dec 2026: pasting the FULL invite
    // link into the join box answered "Invalid code"
    // while the bare code worked. The exact link
    // extracted, but the forms a phone actually pastes
    // did not: a trailing slash after the code (browser
    // address-bar copy), the .web.app host (Firebase's
    // other default domain for the same site), http://,
    // and a sentence dot after the code. All four are
    // the same genuine invite link, so the path forms
    // accept them; /extra, .json and -XYZ tails still
    // reject via the boundary (the optional slash/dot
    // only consume when no alphanumeric follows them).
    private val INVITE_LINK_TAIL =
        """(?:/(?![A-Za-z0-9]))?(?:\.(?![A-Za-z0-9]))?"""
    private val HTTPS_JOIN_LINK =
        Regex("""(?i)https?://gen-lang-client-0318050933\.(?:firebaseapp\.com|web\.app)/join/([A-Za-z0-9]{6})""" +
            INVITE_LINK_TAIL + INVITE_EXTRACT_PATH_BOUNDARY)
    private val SCHEME_JOIN_LINK =
        Regex("""(?i)onecrore://join/([A-Za-z0-9]{6})""" +
            INVITE_LINK_TAIL + INVITE_EXTRACT_PATH_BOUNDARY)
    // Round 11 Area B P3-2: the query form the landing page
    // and InviteLink already accept — /join?code=CODE (and
    // /join/?code=CODE) pasted into the manual join box used
    // to extract nothing. Param name stays exact "code"
    // (InviteLink/landing parity); a second code= param
    // rejects the match, exactly as both of those do.
    // Round 12 Area B P3-1: code= need not be the FIRST
    // param (?x=1&code=CODE resolves, as InviteLink and the
    // landing URLSearchParams parse do), and a path tail
    // after the value (?code=ABC234/extra) rejects — the
    // value there is not exactly six chars in either of
    // those parsers. The lookaheads reject a duplicate
    // code= on EITHER side of the matched one.
    private val HTTPS_JOIN_QUERY_LINK =
        Regex("""(?i)https?://gen-lang-client-0318050933\.(?:firebaseapp\.com|web\.app)/join/?\?(?!(?:[^&\s]*&)*?(?-i:code)=[^&\s]*&(?:[^&\s]*&)*?(?-i:code)=)(?:[^&\s]*&)*?(?-i:code)=([A-Za-z0-9]{6})""" +
            INVITE_EXTRACT_QUERY_BOUNDARY)
    private val SCHEME_JOIN_QUERY_LINK =
        Regex("""(?i)onecrore://join/?\?(?!(?:[^&\s]*&)*?(?-i:code)=[^&\s]*&(?:[^&\s]*&)*?(?-i:code)=)(?:[^&\s]*&)*?(?-i:code)=([A-Za-z0-9]{6})""" +
            INVITE_EXTRACT_QUERY_BOUNDARY)
    // Round 13 Area B P3 (parser parity): percent-escapes
    // never decode a code into validity (%41BC234,
    // ABC234%2Fextra), a semicolon is not a query separator
    // (?code=ABC234;x=1 and ?x=1;code=ABC234 reject, exactly
    // as InviteLink and the landing page parse them), and a
    // label code followed by /extra is not this code.
    // Round 57 Area B: the boundary set was still
    // short — . _ ~ : after the six chars
    // (ABC234.json, ABC234_extra, ABC234~extra,
    // ABC234:extra, and the label twins) extracted
    // the ABC234 prefix in the join box while the
    // landing page and InviteLink reject the whole
    // value as not exactly six chars. The full
    // . ; + _ ~ : set now rejects on path, query,
    // scheme and label alike (;extra / +extra
    // already did); a genuine code at end / space /
    // &param / #frag still extracts.
    // Exactly six alphanumeric characters after "Invite Code:"
    // — a hyphenated ABC-234 no longer normalizes into a valid
    // code here (the link/landing shape is strict; a bare
    // hand-typed code still normalizes below).
    // Round 61 Area B F9: a pasted label
    // takes punctuation around it and
    // between it and the code — "Code |
    // ABC234", "Code / ABC234", "Code >
    // ABC234", "Code » ABC234", "Code →
    // ABC234", "Code ... ABC234", "Code
    // — ABC234" and the ~ # @ * + _ . ,
    // ; ! ? & % $ ^ \ < twins, a wrapped
    // label ("(Code) ABC234", "[Code]
    // ABC234", quoted) and a wrapped
    // code ("Code (ABC234)", "Code
    // [ABC234]", "Code {ABC234}",
    // quoted) all normalized to
    // CODEABC234 garbage and the join
    // failed. One shared tail: a
    // punctuation separator, a wrapped
    // label or a wrapped code takes the
    // code in any case (like the colon
    // form always did); the plain space
    // form stays upper-only, a tight
    // "?code=" param is still no label,
    // a glued word ("blink:") is still
    // no label and a hyphen-split
    // ABC-234 still rejects. The code's
    // closing bracket / quote rides the
    // soft boundary, so "(ABC234)extra"
    // rejects and "(ABC234)" extracts.
    private val INVITE_EXTRACT_LABEL_OPEN =
        """(?:[(\[{<"'“‘«]\s*)?"""
    private val INVITE_EXTRACT_LABEL_CLOSE =
        """(?:\s*[)\]}>"'”’»])?"""
    private val INVITE_EXTRACT_LABEL_CLOSE_REQ =
        """\s*[)\]}>"'”’»]"""
    // The underscore separator rides
    // spaced only ("Code _ ABC234") — a
    // tight underscore is an identifier
    // ("main_durood" extracts nothing),
    // exactly as the share label guard
    // judges it.
    // Round 62 Area B F7: the small /
    // vertical / modifier colons and
    // kin (﹕ ։ ፥ ⸮ ‽ ⁈ ⁇ ⁉ ‼ ⸘ ꞉ ˸
    // ⠒ ︓ ﹔) ride the separator too —
    // "Code ﹕ ABC234" extracts like
    // the colon form.
    // Round 63 Area B F5: U+2236 U+205A
    // U+02D0 U+A4FD U+FF1A ride the
    // separator too, like the colon form.
    private val INVITE_EXTRACT_PUNCT_SEP =
        """(?:\s*[:=\-|/>»→—–~#@*+.,;!?&%$^\\<…﹕։፥⸮‽⁈⁇⁉‼⸘꞉˸⠒︓﹔∶⁚ːꓽ：]+\s*""" +
            """|\s+_\s*|\s*_\s+)"""
    private val INVITE_EXTRACT_CODE_OPEN =
        """[(\[{"'“‘«]?\s*"""
    private val INVITE_EXTRACT_CODE_OPEN_REQ =
        """[(\[{"'“‘«]\s*"""
    private val INVITE_EXTRACT_LABEL_TAIL =
        """(?:""" + INVITE_EXTRACT_LABEL_CLOSE +
            INVITE_EXTRACT_PUNCT_SEP +
            INVITE_EXTRACT_CODE_OPEN +
            """([A-Za-z0-9]{6})""" +
            """|""" + INVITE_EXTRACT_LABEL_CLOSE_REQ +
            """\s+""" + INVITE_EXTRACT_CODE_OPEN +
            """([A-Za-z0-9]{6})""" +
            """|\s+""" + INVITE_EXTRACT_CODE_OPEN_REQ +
            """([A-Za-z0-9]{6})""" +
            """|\s+(?-i:([A-Z0-9]{6})))"""
    private val INVITE_CODE_LABEL =
        Regex("""(?i)""" + INVITE_EXTRACT_LABEL_OPEN +
            """invite\s*code""" +
            INVITE_EXTRACT_LABEL_TAIL +
            INVITE_EXTRACT_LABEL_BOUNDARY)
    // Round 58 Area B F6: legit label pastes
    // ("Code: ABC234", "Kod: ABC234", "Group
    // code: ABC234", "Invite link: ABC234",
    // "Join: ABC234") normalized to CODEABC234
    // garbage and the join failed — only the
    // "Invite Code:" label extracted. The
    // neighbouring labels extract under the
    // same boundary and the same last-match
    // competition, so a fake label in a group
    // name still loses to the genuine link /
    // label below it. A tight "?code=" param
    // is no label (param-guarded lookbehind),
    // a glued word ("decode:") is no label,
    // and a hyphen-split ABC-234 still rejects.
    // Round 59 Area B F6: the neighbouring
    // legit labels extract too — "Link:
    // ABC234", "Token: ABC234", "URL:
    // ABC234" and "Key: ABC234" normalized
    // to LINKABC234 garbage and the join
    // failed. Same boundary, same
    // last-match competition, same guards:
    // a tight "?link=" param is no label,
    // a glued word ("blink:") is no label,
    // and the space form stays upper-only.
    private val INVITE_LABEL_EXTRACT =
        Regex("""(?i)(?<![A-Za-z0-9?&#;/])""" +
            INVITE_EXTRACT_LABEL_OPEN +
            """(?:(?:invite|join|group)\s*(?:code|kod|link)|code|kod|join)""" +
            INVITE_EXTRACT_LABEL_TAIL +
            INVITE_EXTRACT_LABEL_BOUNDARY)
    // The bare Link / Token / URL / Key
    // labels carry the param guard too:
    // "?auth-token=ABC234" and
    // "?invite-link=ABC234" are params,
    // not labels, so a hyphen / underscore
    // glued in front refuses the match.
    // Round 60 Area B F8: every bare
    // label of F1 and its neighbours
    // (Member(s) / Admin / Owner / VIP /
    // Guest / Premium / Free / Official /
    // Private / Hidden / Direct /
    // Instant / Quick / Fast / Easy /
    // Simple / Public / Main / Primary /
    // Final / Real / Actual / Valid /
    // Active / Live / Current / Working /
    // Ready / Pro / Plus / Extra /
    // Another / Second / Other /
    // Alternate / Backup / Reserve /
    // Emergency / Temporary / Temp /
    // Permanent / Lifetime / Limited /
    // Unlimited / Restricted / Protected /
    // Locked / Secure / Safe / Trusted /
    // Verified / Approved / Authorized /
    // Invitation / Invitee / Promo /
    // Login / Signup / Register /
    // Subscribe / Follow / Account /
    // Profile / Dashboard / Home and
    // Secret / Pass / OTP / PIN / QR /
    // Scan / Access / Entry / Membership /
    // Joining / Referral / Registration /
    // Activation / Security / Portal /
    // Door / Shortcut / Redirect /
    // Address / Handle / App / Download /
    // Open / Tap / Click / Press / Enter /
    // Start / Go / Come / Room / Chat /
    // Channel / Community / Gate /
    // Session / Auth / Credential /
    // Voucher / Ticket / Coupon / Number /
    // ID / Welcome / Share / Connect /
    // Group / Join us / Add me / Let me
    // in) extracts in the join box too —
    // "Member: ABC234" normalized to
    // MEMBERABC234 garbage and the join
    // failed. Same boundary, same
    // last-match competition, same guards:
    // a tight "?member=" param is no
    // label, a glued word ("blink:") is
    // no label, the space form stays
    // upper-only and a hyphen-split
    // ABC-234 still rejects. Long forms
    // ride before the prefixes they
    // start with.
    // Round 61 Area B F1: the bare
    // Leader / Chief / Boss / Head /
    // Captain / Moderator / Mod / Staff
    // / Crew / Support / Helper /
    // Volunteer / Subscriber / Follower
    // / Viewer / Audience / Participant
    // / Attendee / Player / User /
    // Customer / Client / Partner /
    // Sponsor / Donor / Patron /
    // Benefactor / Contributor /
    // Organizer / Coordinator / Manager
    // / Supervisor / Director /
    // President / Chairman / Secretary /
    // Treasurer / Founder / Creator /
    // Author / Editor / Publisher /
    // Host / Speaker / Newcomer /
    // Beginner / Starter / Regular /
    // Loyal / Elite / Royal / Gold /
    // Silver / Diamond / Platinum /
    // Bronze / Star / Super / Mega /
    // Ultra / Prime / Max / King /
    // Prince / Hero / Legend / Champion
    // / Winner / Top / Best / First /
    // Closed / Sealed / Guarded /
    // Shielded / Encrypted / Coded /
    // Masked / Anonymous / Unknown /
    // Unlisted / Invisible / Silent /
    // Quiet / Inside / Inner / Internal
    // / External / Individual / Solo /
    // Single / Double / Triple / Full /
    // Complete / Total / Whole / Entire
    // / Ultimate / Supreme / Perfect /
    // True / Genuine / Original /
    // Authentic / Certified / Licensed /
    // Registered / Enrolled / Listed /
    // Known / Famous / Popular /
    // Trending / Hot / Cool / Username /
    // Signin / Badge / Card / Keycard /
    // Stamp / Seal / Signature /
    // Permission / Grant / Approval /
    // Verification / Confirmation /
    // Enrollment / Subscription /
    // Leaders / Admins / Owners /
    // Guests / Visitors labels and
    // Passcode / Password / Passphrase
    // extract in the join box too —
    // "Leader: ABC234" normalized to
    // LEADERABC234 garbage and the join
    // failed. Same boundary, same
    // last-match competition, same
    // guards as every bare label: a
    // tight "?leader=" param is no
    // label, a glued word is no label,
    // the space form stays upper-only
    // and a hyphen-split ABC-234 still
    // rejects. Long forms ride before
    // the prefixes they start with.
    // Round 62 Area B F1/F2/F4: the
    // plurals Chiefs / Bosses / Heads
    // / Captains / Moderators / Mods /
    // Crews / Helpers / Volunteers /
    // Subscribers / Followers /
    // Viewers / Audiences /
    // Participants / Attendees /
    // Players / Users / Customers /
    // Clients / Partners / Sponsors /
    // Donors / Patrons / Benefactors
    // / Contributors / Organizers /
    // Coordinators / Managers /
    // Supervisors / Directors /
    // Presidents / Chairmen /
    // Secretaries / Treasurers /
    // Founders / Creators / Authors /
    // Editors / Publishers / Hosts /
    // Speakers / Newcomers /
    // Beginners / Starters / Regulars
    // / Kings / Princes / Heroes /
    // Legends / Champions / Winners /
    // Usernames / Badges / Cards /
    // Keycards / Stamps / Seals /
    // Signatures / Permissions /
    // Grants / Approvals /
    // Verifications / Confirmations /
    // Enrollments / Subscriptions /
    // Passcodes / Passwords /
    // Passphrases, the titles
    // Commander / Warden / Officer /
    // Marshal / Lieutenant / Colonel /
    // Major / Sergeant / Inspector /
    // Constable / Elder / Guardian /
    // Custodian / Trustee / Keeper /
    // Holder / Bearer / Proprietor /
    // Landlord / Headman / Convener /
    // Judge / Justice / Queen /
    // Princess / Emperor / Sultan /
    // Nawab / Raja / Rani and bare
    // Exclusive / Personal / Unique /
    // Special / New / Fresh / Latest
    // / Updated / Changed / License /
    // Licence / Certificate / Diploma
    // / Degree / Visa / Passport /
    // Identity / Permit extract in
    // the join box too, under the
    // same guards as every bare
    // label: a tight "?label=" param
    // is no label, a glued word is no
    // label, the space form stays
    // upper-only and a hyphen-split
    // ABC-234 still rejects. Society /
    // Imam and kin community /
    // religious words stay
    // owner-decision separate — not
    // added here.
    // Round 63 Area B F1/F3: the plurals
    // Commanders .. Ranis / Licenses ..
    // Permits and Admiral / Corporal /
    // Governor / Mayor / Senator / Minister
    // / Ambassador / Chancellor / Principal
    // / Dean / Professor / Doctor / Teacher
    // / Student / Scholar extract in the
    // join box too, under the same guards as
    // every bare label. Community /
    // religious words stay owner-decision
    // separate.
    private val INVITE_BARE_LABEL_EXTRACT =
        Regex("""(?i)(?<![A-Za-z0-9?&#;/_\-])""" +
            INVITE_EXTRACT_LABEL_OPEN +
            """(?:certificates|lieutenants|proprietors""" +
            """|ambassador|chancellor|commanders|constables""" +
            """|custodians|identities|inspectors|princesses""" +
            """|conveners|guardians|landlords|passports""" +
            """|principal|professor|sergeants|colonels""" +
            """|corporal|diplomas|emperors|governor|justices""" +
            """|licences|licenses|marshals|minister|officers""" +
            """|trustees|admiral|bearers|degrees|headmen""" +
            """|holders|keepers|permits|scholar|senator""" +
            """|student|sultans|teacher|wardens|doctor|elders""" +
            """|judges|majors|nawabs|queens|mayor|rajas|ranis""" +
            """|visas|dean""" +
            """|confirmations|subscriptions|verifications|contributors""" +
            """|coordinators|participants|benefactors|certificate""" +
            """|enrollments|passphrases|permissions|secretaries""" +
            """|subscribers|supervisors|lieutenant|moderators""" +
            """|organizers|presidents|proprietor|publishers""" +
            """|signatures|treasurers|volunteers|approvals""" +
            """|attendees|audiences|beginners|champions""" +
            """|commander|constable|custodian|customers""" +
            """|directors|exclusive|followers|inspector""" +
            """|newcomers|passcodes|passwords|usernames""" +
            """|captains|chairmen|convener|creators""" +
            """|founders|guardian|identity|keycards""" +
            """|landlord|managers|partners|passport""" +
            """|personal|princess|regulars|sergeant""" +
            """|speakers|sponsors|starters|authors""" +
            """|changed|clients|colonel|diploma""" +
            """|editors|emperor|headman|helpers""" +
            """|justice|legends|licence|license""" +
            """|marshal|officer|patrons|players""" +
            """|princes|special|trustee|updated""" +
            """|viewers|winners|badges|bearer""" +
            """|bosses|chiefs|degree|donors""" +
            """|grants|heroes|holder|keeper""" +
            """|latest|permit|stamps|sultan""" +
            """|unique|warden|cards|crews""" +
            """|elder|fresh|heads|hosts""" +
            """|judge|kings|major|nawab""" +
            """|queen|seals|users|mods""" +
            """|raja|rani|visa|new""" +
            """|confirmation|subscription""" +
            """|verification|contributor""" +
            """|coordinator|participant|benefactor""" +
            """|enrollment|individual|passphrase""" +
            """|permission|registered|subscriber""" +
            """|supervisor|anonymous|authentic""" +
            """|certified|encrypted|invisible""" +
            """|moderator|organizer|president""" +
            """|publisher|secretary|signature""" +
            """|treasurer|volunteer|approval""" +
            """|attendee|audience|beginner|chairman""" +
            """|champion|complete|customer|director""" +
            """|enrolled|external|follower|internal""" +
            """|licensed|newcomer|original|passcode""" +
            """|password|platinum|shielded|trending""" +
            """|ultimate|unlisted|username|visitors""" +
            """|captain|creator|diamond|founder""" +
            """|genuine|guarded|keycard|leaders""" +
            """|manager|partner|perfect|popular""" +
            """|regular|speaker|sponsor|starter""" +
            """|support|supreme|unknown|admins""" +
            """|author|bronze|client|closed|double""" +
            """|editor|entire|famous|guests|helper""" +
            """|inside|leader|legend|listed|masked""" +
            """|owners|patron|player|prince|sealed""" +
            """|signin|silent|silver|single|triple""" +
            """|viewer|winner|badge|chief|coded""" +
            """|donor|elite|first|grant|inner|known""" +
            """|loyal|prime|quiet|royal|staff|stamp""" +
            """|super|total|ultra|whole|best|boss""" +
            """|card|cool|crew|full|gold|head|hero""" +
            """|host|king|mega|seal|solo|star|true""" +
            """|user|hot|max|mod|top""" +
            """|join\s+us|add\s+me|let\s+me\s+in|registration|invitation|membership|authorized|restricted|unlimited|temporary|emergency|permanent|credential|activation|dashboard|subscribe|alternate|protected|community|referral|shortcut|redirect|download|security|lifetime|verified|approved|joining|profile|account|members|invitee|premium|official|private|instant|primary|current|working|another|trusted|limited|reserve|welcome|connect|channel|session|address|handle|voucher|ticket|coupon|number|portal|signup|follow|member|admin|owner|guest|hidden|direct|public|actual|active|second|backup|locked|secure|simple|access|entry|secret|share|group|register|login|promo|quick|final|valid|ready|extra|other|start|press|enter|click|open|home|main|real|live|plus|free|safe|fast|easy|temp|chat|room|gate|auth|scan|pass|come|links?|token|url|key|vip|otp|pin|app|tap|door|pro|id|qr|go)""" +
            INVITE_EXTRACT_LABEL_TAIL +
            INVITE_EXTRACT_LABEL_BOUNDARY)

    // Round 42 Area B N1/N3: a real code is 6 chars;
    // padded/hyphenated-short forms stay well inside
    // this. A mega raw value is rejected on length
    // BEFORE trim/regex/uppercase scan it whole, and
    // reads as "" — never a bounded prefix, which
    // could alias a different group's code.
    internal const val MAX_NORMALIZE_CODE_CHARS = 512

    fun normalizeInviteCode(raw: String): String {
        if (raw.length > MAX_NORMALIZE_CODE_CHARS) return ""
        // Round 17 Area B P3-11: strip to ASCII BEFORE
        // uppercasing. Uppercase first manufactures code
        // characters from non-ASCII letters (ß -> SS,
        // ﬀ -> FF, ſ -> S), so a typed/pasted string
        // containing them normalized into a DIFFERENT
        // valid-looking code instead of losing those
        // characters. Only [A-Za-z0-9] ever survives.
        return raw.trim()
            .replace(NON_ASCII_CODE_CHARS, "")
            .uppercase(Locale.US)
    }

    /**
     * Round 41 Area B F1: exact-or-bounded invite
     * code for DISPLAY / TalkBack only. An exact
     * stored code (^[A-Z0-9]{6}$) and a short legacy
     * form (lowercase / padded, at most the old
     * 4..10 local shape) render verbatim — never
     * normalized, since a normalized code can be a
     * different, dead code (Round 19 P2-3). A corrupt
     * mega code caps at 10 chars with an ellipsis
     * instead of rendering / speaking whole. The raw
     * code stays the identity for copy / share /
     * join actions, untouched. Pure for tests.
     */
    fun boundedInviteCodeForDisplay(raw: String): String =
        if (InviteLink.isExactInviteCode(raw)) {
            raw
        } else {
            capErrorDetailText(raw, MAX_DISPLAY_INVITE_CODE_CHARS)
        }

    internal const val MAX_DISPLAY_INVITE_CODE_CHARS = 10

    /**
     * Round 17 Area B P3-9: Arabic-Indic (٠١٢٣), Extended
     * Arabic-Indic / Urdu (۰۱۲۳) and fullwidth digits from
     * a localized keyboard normalize to ASCII before any
     * length check, chip comparison or parse — the raw
     * forms displayed inconsistently, never matched the
     * preset chips, and mixed forms parsed differently
     * per call site.
     *
     * Round 53 Area A (F2): EVERY decimal digit (Nd),
     * not only those three blocks. The fields filter
     * with Char.isDigit() — which admits all Nd — so a
     * pasted Devanagari/Bengali/Thai number survived
     * the filter verbatim, then toLongOrNull (ASCII
     * only) failed and the field sat in a stuck error
     * the user could not type past. Code-point loop,
     * so supplementary-plane Nd (mathematical digits)
     * folds too; after the fold every digit a field
     * keeps is ASCII. Non-Nd numerals (superscripts,
     * fractions) are untouched, exactly as before.
     */
    fun normalizeDigitInput(raw: String): String =
        buildString(raw.length) {
            var index = 0
            while (index < raw.length) {
                val codePoint =
                    Character.codePointAt(raw, index)
                index += Character.charCount(codePoint)
                if (Character.getType(codePoint) ==
                    Character.DECIMAL_DIGIT_NUMBER
                        .toInt()
                ) {
                    append(
                        '0' + Character.digit(
                            codePoint, 10
                        )
                    )
                } else {
                    appendCodePoint(codePoint)
                }
            }
        }

    /** [normalizeDigitInput] then parse; null when not a number. */
    fun parseDigitInput(raw: String): Long? =
        normalizeDigitInput(raw).trim().toLongOrNull()

    /**
     * Round 60 Area A F4: ONE integer-field
     * input judge for every amount / target /
     * count field. The fields filtered digits
     * out of the raw paste, so "-100" landed
     * as 100 and "1.5" as 15 — an invented
     * amount the user never typed. Now a sign
     * (ASCII or unicode minus), a decimal
     * separator (dot / Arabic decimal /
     * fullwidth dot / middle dot), an
     * exponent or any letter refuses the edit
     * WHOLE (null — the caller keeps the
     * previous value and its touched/error
     * state). Digits (any Nd, folded) and
     * well-formed grouping separators
     * (comma / apostrophe / space / NBSP /
     * underscore / fullwidth comma, singly
     * between digits) read as the plain
     * digits; blank clears. [maxDigits] caps
     * the digit count exactly as the old
     * take() did. Pure for tests.
     */
    fun integerInputOrNull(
        raw: String,
        maxDigits: Int,
        refuseOverMax: Boolean = false
    ): String? {
        val normalized = normalizeDigitInput(raw)
            // Round 63 Area A F5: Unicode-space
            // padding (NBSP / ideographic)
            // trims like ASCII — trim() misses
            // it and the grouping judge then
            // refused the whole paste.
            .trim {
                it.isWhitespace() ||
                    it == '\u00A0' ||
                    it == '\u202F' ||
                    it == '\u3000'
            }
        if (normalized.isEmpty()) return ""
        // Grouping judge with NO sign allowed:
        // stripGroupingSeparatorsOrNull keeps a
        // leading sign, so refuse it first.
        if (normalized[0] == '+' ||
            normalized[0] == '-' ||
            normalized[0] == '\u2212' ||
            normalized[0] == '\uFF0D'
        ) {
            return null
        }
        val digits = com.example.data.BackupCodec
            .stripGroupingSeparatorsOrNull(normalized)
            ?: return null
        if (refuseOverMax &&
            digits.length > maxDigits
        ) {
            return null
        }
        return digits.take(maxDigits)
    }

    // Round 42 Area B N1: the pasted share message /
    // link / bare code is a few hundred chars. A mega
    // paste is rejected on length before trim and the
    // link/label regexes scan it whole; searching
    // only a prefix could extract an early fake link
    // ahead of a genuine one past the cut.
    internal const val MAX_EXTRACT_CODE_INPUT_CHARS = 4_096

    fun extractInviteCodeInput(raw: String): String {
        if (raw.length > MAX_EXTRACT_CODE_INPUT_CHARS) {
            return ""
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        // Invite link pasted into the manual join box (or anywhere in a
        // pasted share message) resolves to its code. Round 9
        // Share P3: the LAST match wins — the share message
        // starts with the group NAME, and a name containing a
        // fake link / "Invite Code:" line used to extract the
        // fake code ahead of the genuine one below it.
        // P3-2: path and query forms compete on position —
        // the LAST invite link in the pasted text wins,
        // whichever form it takes.
        // Round 12 Area B P3-1: the "Invite Code:" label
        // competes on position too — a label AFTER a link
        // (the share message's own layout is link then
        // label) wins over an earlier fake link in a group
        // name, and a link after a label wins over it. The
        // old link-first order let an early link beat the
        // genuine label below it.
        val candidates = listOf(
            HTTPS_JOIN_LINK, SCHEME_JOIN_LINK,
            HTTPS_JOIN_QUERY_LINK, SCHEME_JOIN_QUERY_LINK,
            INVITE_CODE_LABEL, INVITE_LABEL_EXTRACT,
            INVITE_BARE_LABEL_EXTRACT
        ).flatMap { it.findAll(trimmed) }
            .mapNotNull { match ->
                match.groupValues.drop(1)
                    .firstOrNull { it.isNotEmpty() }
                    ?.let(::normalizeInviteCode)
                    ?.takeIf { it.length == 6 }
                    ?.let { match.range.first to it }
            }
        candidates.maxByOrNull { it.first }?.second?.let { return it }
        return normalizeInviteCode(trimmed)
    }

    fun generateInviteCode(seedRandom: java.security.SecureRandom = java.security.SecureRandom()): String {
        val sb = StringBuilder(6)
        repeat(6) {
            val idx = seedRandom.nextInt(INVITE_ALPHABET.length)
            sb.append(INVITE_ALPHABET[idx])
        }
        return sb.toString()
    }

    fun formatCount(value: Long): String = NumberFormat.getNumberInstance(Locale.US).format(value)

    /**
     * Round 2 Area B P2-14: which groups count toward the max-5
     * limit. The old union (every local membership + every cloud
     * membership) counted groups already on their way out — a
     * pending delete still in the cloud list, a pending leave still
     * in the local registry — and stale local copies (removed
     * elsewhere, absent from the cloud, no pending create/join to
     * explain the absence), so a user with a free slot was blocked.
     * With a cloud list: cloud memberships count, plus local groups
     * whose create/join has not landed yet (they will count once it
     * does); stale local copies do not. Without a cloud list
     * (offline): local memberships count, minus pending
     * deletes/leaves. [excludeGroupId] (the group being
     * created/joined/retried) never counts against itself.
     */
    fun groupIdsCountingTowardLimit(
        localMemberGroupIds: Set<String>,
        cloudGroupIds: Set<String>?,
        pendingCreateOrJoinGroupIds: Set<String>,
        pendingDeleteGroupIds: Set<String>,
        pendingLeaveGroupIds: Set<String>,
        excludeGroupId: String = ""
    ): Set<String> {
        val base = if (cloudGroupIds != null) {
            cloudGroupIds + (localMemberGroupIds intersect pendingCreateOrJoinGroupIds)
        } else {
            localMemberGroupIds
        }
        return base - pendingDeleteGroupIds - pendingLeaveGroupIds - excludeGroupId
    }

    /**
     * Round 2 Area B P2-15: MONTH / CUSTOM target completion, judged
     * from the period histories on detail open (the app-open path
     * only has members[] weekly totals and must never guess a
     * month/custom total from the week — Round 1 P2-11). The caller
     * passes the authoritative period total summed from every
     * member's history doc; only a complete load may judge (a
     * partial load could understate, never overstate, so a complete
     * judgement from partial data would still be safe — but the
     * caller gates on a clean load anyway). Complete only: a MISSED
     * judgement would need every member's doc synced past the period
     * end, which a lagging member can falsify. The id is
     * deterministic per (group, period), so the seen-ids store
     * shows it once.
     */
    fun periodTargetCompleteNotice(
        group: GroupItem,
        periodTotal: Long,
        today: LocalDate = LocalDate.now(),
        nowMillis: Long = System.currentTimeMillis()
    ): GroupCelebrationNotice? {
        val target = group.weeklyTargetCount ?: return null
        if (target <= 0L || group.type != GroupType.MAIN_DUROOD) return null
        if (periodTotal < target) return null
        val (periodKey, periodLabel) = when (group.targetPeriodKind) {
            GroupPeriodKind.MONTH ->
                "%04d-%02d".format(Locale.US, today.year, today.monthValue) to "monthly"
            GroupPeriodKind.CUSTOM ->
                "${group.targetPeriodStartDateKey}_${group.targetPeriodEndDateKey}" to "custom"
            GroupPeriodKind.WEEK -> return null
        }
        // Round 18 Area B P3-3: owner-controlled name in a
        // message — one line only, like share/Top 3.
        val cleanGroupName =
            sanitizeNameForMessage(group.name, "1 Crore Group")
        return GroupCelebrationNotice(
            id = "${group.id}_period_target_${group.targetPeriodKind.wireValue}_${periodKey}_complete",
            groupId = group.id,
            groupName = cleanGroupName,
            type = GroupCelebrationType.WEEKLY_TARGET_COMPLETE,
            title = "مَاشَاءَ اللّٰهُ",
            message = "Congratulations! Your group $cleanGroupName completed its $periodLabel target of ${formatCount(target)} Durood Shareef!",
            createdAtMillis = nowMillis
        )
    }

    fun currentIsoWeekKey(today: LocalDate = LocalDate.now()): String {
        val weekFields = WeekFields.ISO
        val week = today.get(weekFields.weekOfWeekBasedYear())
        val year = today.get(weekFields.weekBasedYear())
        return String.format(Locale.US, "%04d-W%02d", year, week)
    }

    /**
     * Round 16 Area B P3-8: a group name is owner-controlled
     * text riding in a line-structured share message. A name
     * carrying newlines could inject fake "Join: <link>" /
     * "Invite Code: <code>" lines above the real ones and
     * send invitees to another group. Strip every control /
     * line-separator / bidi-format character and collapse
     * whitespace to single spaces, so the name can only ever
     * occupy its own single line.
     */
    fun sanitizeShareGroupName(name: String): String {
        // Round 46 Area B F4: one line was not enough
        // — a name like "Join https://…/join/FAKE12"
        // or "Invite Code: FAKE12" rode the share
        // message's name line and WhatsApp linkified
        // the fake invite above the real Join line.
        // Strip invite-URL and Invite Code label
        // patterns from the SHARE name only (member /
        // celebration names keep sanitizeNameForMessage
        // verbatim). Runs on the already-bounded
        // sanitized form, so no mega scan; a name
        // that was only the fake pattern falls back.
        val clean = sanitizeNameForMessage(
            name, "1 Crore Group"
        )
        // Round 52 Area B F1: the label match
        // runs on a folded VIEW of the name
        // (airaab / tatweel / ZWNJ / ZWSP
        // dropped, fullwidth folded to ASCII,
        // Arabic-script letter variants folded
        // to one spelling), and the matched
        // spans are cut from the ORIGINAL text
        // — a label disguised with airaab,
        // tatweel, ZWNJ, fullwidth letters or
        // a ZWSP inside the word reads as
        // the plain label it is, while every
        // untouched character of a legit name
        // stays byte-identical.
        val urlStripped =
            clean.replace(INVITE_URL_IN_NAME, " ")
        val labelStripped =
            stripInviteCodeLabels(urlStripped)
        // No fake pattern: the legit name is
        // byte-identical to before.
        if (urlStripped == clean &&
            labelStripped == null
        ) {
            return clean
        }
        val stripped = (labelStripped ?: urlStripped)
            .replace(Regex(" +"), " ")
            // Leftover edge punctuation from the
            // stripped pattern ("#code: …",
            // "… FAKE12.") goes too; internal
            // punctuation / emoji is untouched,
            // and a name with no fake pattern
            // never reaches here.
            .trim { !it.isLetterOrDigit() }
        return stripped.ifBlank { "1 Crore Group" }
    }

    /**
     * Round 52 Area B F1: cut every invite-code
     * label match from [text], matching on the
     * folded view (see [foldInviteLabelChar])
     * and mapping each match span back to the
     * original characters, so disguised labels
     * (airaab, tatweel, ZWNJ/ZWSP inside the
     * label word, fullwidth letters, Arabic /
     * Pashto / Sindhi letter variants) strip
     * whole while the rest of the name is
     * untouched. Null when no label matches —
     * the caller then keeps the name verbatim.
     */
    private fun stripInviteCodeLabels(
        text: String
    ): String? {
        val folded = StringBuilder(text.length)
        // Origin index of each folded char.
        // Round 56 Area B F4: the loop is
        // code-point based — a mathematical
        // bold letter is a surrogate PAIR, and
        // originEnd keeps the pair whole when
        // its folded char is cut from the
        // original (the old +1 left the low
        // surrogate standing). Round 57 Area
        // B: a circled number folds to TWO
        // chars (⑫ -> 12, so FAKE⑫ reads
        // FAKE12), so the origin arrays size
        // for two folded chars per input
        // char; every other fold is at most
        // one, and both chars of the pair
        // carry the same origin span, so a
        // cut through either cuts the glyph
        // whole.
        // Round 61 Area B F8: ⅿ folds to
        // four chars (1000), so the
        // origin arrays size for four
        // folded chars per input char.
        val origin = IntArray(text.length * 4)
        val originEnd = IntArray(text.length * 4)
        var foldedLength = 0
        var i = 0
        while (i < text.length) {
            val codePoint =
                Character.codePointAt(text, i)
            val width =
                Character.charCount(codePoint)
            val mapped =
                foldInviteLabelCodePoint(codePoint)
            if (mapped != null) {
                for (mappedChar in mapped) {
                    folded.append(mappedChar)
                    origin[foldedLength] = i
                    originEnd[foldedLength] =
                        i + width
                    foldedLength++
                }
            }
            i += width
        }
        // Round 59 Area B F4: a lookalike
        // glyph can impersonate more than
        // one Latin letter (Coptic ⲃ reads
        // b in member and v in voucher, ⲏ
        // reads h / e / n, Cherokee Ꮑ reads
        // H / N, a Canadian ᐌ reads w / e).
        // One folded view cannot carry both
        // readings, so every ambiguous glyph
        // type present also rides variant
        // views with its other readings —
        // base, each single-type flip and
        // each pair, capped — and the match
        // spans union. Same length, same
        // origin map; a name with no
        // ambiguous glyph scans exactly as
        // before, and a legit foreign name
        // with no label match stays
        // byte-identical.
        val foldedText = folded.toString()
        val ambiguous =
            linkedMapOf<Char, List<Char>>()
        for (pos in 0 until foldedLength) {
            if (originEnd[pos] - origin[pos] == 1) {
                val original = text[origin[pos]]
                foldInviteLabelAlternatives(original)
                    ?.let { ambiguous[original] = it }
            }
        }
        val views = linkedSetOf(foldedText)
        if (ambiguous.isNotEmpty()) {
            val types = ambiguous.keys.toList()
            fun addView(
                choices: Map<Char, Char>
            ) {
                if (views.size >= 256) return
                val chars = foldedText.toCharArray()
                for (pos in 0 until foldedLength) {
                    if (originEnd[pos] -
                        origin[pos] == 1
                    ) {
                        choices[text[origin[pos]]]
                            ?.let { chars[pos] = it }
                    }
                }
                views.add(String(chars))
            }
            for (type in types) {
                for (choice in ambiguous.getValue(type)) {
                    addView(mapOf(type to choice))
                }
            }
            for (a in types.indices) {
                for (b in a + 1 until types.size) {
                    for (choiceA in
                        ambiguous.getValue(types[a])) {
                        for (choiceB in
                            ambiguous.getValue(types[b])) {
                            addView(
                                mapOf(
                                    types[a] to choiceA,
                                    types[b] to choiceB
                                )
                            )
                        }
                    }
                }
            }
        }
        val matches = views.flatMap { view ->
            INVITE_CODE_LABEL_IN_NAME
                .findAll(view).toList()
        }.distinctBy { it.range }
            .sortedBy { it.range.first }
        if (matches.isEmpty()) return null
        val out = StringBuilder(text.length)
        var cursor = 0
        for (match in matches) {
            val start = origin[match.range.first]
            val end = originEnd[match.range.last]
            if (start < cursor) continue
            out.append(text, cursor, start).append(' ')
            cursor = end
        }
        out.append(text, cursor, text.length)
        return out.toString()
    }

    /**
     * Round 56 Area B F4: one code point of
     * the label-matching view. Mathematical
     * alphanumeric letters (bold / italic /
     * sans / monospace and kin — the styles
     * sit 52 code points apart, capitals
     * then smalls, from U+1D400) fold to the
     * ASCII letter, and EVERY decimal digit
     * (Nd: Arabic-Indic, Devanagari, the
     * mathematical digits, supplementary Nd)
     * folds to its ASCII digit, so a token
     * disguised as FAKE١٢ / FAKE१२ / math
     * bold reads as the FAKE12 it is. Case
     * is preserved, exactly as the BMP fold
     * below; a name with no label match
     * stays byte-identical. Round 57 Area
     * B: squared / negative-circled /
     * negative-squared / regional-indicator
     * letters (🄲🄾🄳🄴, 🅲🅾🅳🅴, 🇨🇴🇩🇪)
     * fold to the capital they picture,
     * and a circled / parenthesized /
     * full-stop / negative-circled /
     * double-circled NUMBER folds to its
     * digits (⑫ -> 12), so a FAKE⑫ token
     * reads FAKE12 whole.
     */
    private fun foldInviteLabelCodePoint(
        codePoint: Int
    ): String? {
        if (codePoint in 0x1D400..0x1D6A3) {
            val offset = (codePoint - 0x1D400) % 52
            return if (offset < 26) {
                ('A' + offset).toString()
            } else {
                ('a' + (offset - 26)).toString()
            }
        }
        if (codePoint in 0x1F130..0x1F149) {
            return ('A' +
                (codePoint - 0x1F130)).toString()
        }
        if (codePoint in 0x1F150..0x1F169) {
            return ('A' +
                (codePoint - 0x1F150)).toString()
        }
        if (codePoint in 0x1F170..0x1F189) {
            return ('A' +
                (codePoint - 0x1F170)).toString()
        }
        if (codePoint in 0x1F1E6..0x1F1FF) {
            return ('A' +
                (codePoint - 0x1F1E6)).toString()
        }
        // Round 58 Area B F4: parenthesized
        // supplementary letters (🄒🄞🄓🄔)
        // and full-stop supplementary digits
        // (FAKE🄁🄂) fold to the letter / digit
        // they picture.
        if (codePoint in 0x1F110..0x1F129) {
            return ('A' +
                (codePoint - 0x1F110)).toString()
        }
        if (codePoint in 0x1F100..0x1F109) {
            return ('0' +
                (codePoint - 0x1F100)).toString()
        }
        if (Character.getType(codePoint) ==
            Character.DECIMAL_DIGIT_NUMBER.toInt()
        ) {
            return ('0' +
                Character.digit(codePoint, 10))
                .toString()
        }
        // Circled-number glyphs (BMP, but the
        // fold is two chars for 10..20, so
        // they ride here, not in the Char
        // fold below): ①..⑳, ⑴..⒇, ⒈..⒛,
        // ❶..❿, ⓵..⓾ and ⓿.
        val circledNumber = when (codePoint) {
            in 0x2460..0x2473 -> codePoint - 0x245F
            in 0x2474..0x2487 -> codePoint - 0x2473
            in 0x2488..0x249B -> codePoint - 0x2487
            in 0x2776..0x277F -> codePoint - 0x2775
            // Round 58 Area B F4: dingbat
            // digits (FAKE➀➁, ➊..➓), the
            // other circled-11 block
            // (FAKE⓫, ⓬..⓴) and Roman
            // numerals (FAKEⅫ, ⅰ..ⅻ) fold
            // to their digits whole.
            in 0x2780..0x2793 -> codePoint - 0x277F
            in 0x24EB..0x24F4 -> codePoint - 0x24E0
            in 0x2160..0x216B -> codePoint - 0x215F
            in 0x2170..0x217B -> codePoint - 0x216F
            // Round 61 Area B F8: the small
            // Roman numerals past ⅻ — ⅼ /
            // ⅽ / ⅾ / ⅿ fold to 50 / 100 /
            // 500 / 1000 whole, so a
            // FAKEⅼ / FAKⅽ / FAKⅾ / FAⅿ
            // token reads as the six digits
            // it pictures.
            0x217C -> 50
            0x217D -> 100
            0x217E -> 500
            0x217F -> 1000
            in 0x24F5..0x24FE -> codePoint - 0x24F4
            0x24FF -> 0
            else -> -1
        }
        if (circledNumber >= 0) {
            return circledNumber.toString()
        }
        // Round 58 Area B F4: Arabic
        // presentation forms (ﻛﻮﺩ) fold
        // through NFKC to the standard
        // letters, then through the same
        // variant fold, so the disguised
        // label reads کود. Only a one- or
        // two-char expansion folds (the
        // origin arrays hold two folded
        // chars per glyph); a long ligature
        // expansion stands as itself.
        if (codePoint in 0xFB50..0xFDFF ||
            codePoint in 0xFE80..0xFEFF
        ) {
            val normalized = java.text.Normalizer
                .normalize(
                    String(Character.toChars(codePoint)),
                    java.text.Normalizer.Form.NFKC
                )
            if (normalized.length in 1..2 &&
                normalized.codePointAt(0) != codePoint
            ) {
                val folded = StringBuilder()
                for (normalizedChar in normalized) {
                    foldInviteLabelChar(normalizedChar)
                        ?.let { folded.append(it) }
                }
                if (folded.isNotEmpty()) {
                    return folded.toString()
                }
            }
        }
        if (codePoint > 0xFFFF) {
            // Supplementary and not folded
            // above: the high surrogate
            // stands for the pair in the
            // view (a Cs separator, as the
            // pair was to the old char
            // loop) and the origin span
            // cuts the pair whole.
            return Character
                .highSurrogate(codePoint)
                .toString()
        }
        return foldInviteLabelChar(
            codePoint.toChar()
        )?.toString()
    }

    /**
     * Round 52 Area B F1: one char of the
     * label-matching view. Dropped (null):
     * airaab and kin — Mn marks of the Arabic /
     * Hebrew / combining-diacritic blocks only,
     * never Indic vowel signs (Punjabi ੋ and
     * Telugu ో are Mn too, and dropping them
     * would mangle ਕੋਡ / కోడ్) — tatweel, and
     * format controls generally (ZWNJ, ZWJ,
     * ZWSP and the rest of the Cf class).
     * Folded: fullwidth ASCII letters/digits
     * and the label/param punctuation
     * (：＝？＃＆；／) to ASCII, and the
     * Arabic-script spelling variants of the
     * label letters to one form (ك/ڪ to ک,
     * ڈ/ڊ/ډ to د, ي/ى to ی, ة/ھ/ه to ہ,
     * أ/إ/آ to ا, ؤ to و), so کوڈ / كود /
     * کوډ / ڪوڊ all read کود in the view.
     * Case is preserved: the space-only
     * guard still tells FAKE12 from fake12.
     * Unicode dots are NOT folded — a 。 in
     * a name stays a 。, never a dot segment.
     * Round 53 Area B F3: the Devanagari
     * nukta (U+093C) drops in this view
     * only, so क़ोड reads कोड; Indic vowel
     * signs still stay. F2: ۓ folds to ے,
     * so براۓ reads براے (the برائے /
     * براے spellings both sit in the table).
     */
    private fun foldInviteLabelChar(ch: Char): Char? {
        val code = ch.code
        if (code == 0x0640) return null
        if (code == 0x093C) return null
        // Round 57 Area B: variation
        // selectors and the keycap mark
        // drop in this view only, so
        // 🅲️🅾️🅳️🅴 and FAKE1️⃣2️⃣ read
        // CODE / FAKE12 plain.
        if (code == 0xFE0E || code == 0xFE0F ||
            code == 0x20E3
        ) {
            return null
        }
        if (ch.category == CharCategory.FORMAT) {
            return null
        }
        if (ch.category ==
            CharCategory.NON_SPACING_MARK &&
            (code in 0x0300..0x036F ||
                code in 0x0483..0x0489 ||
                code in 0x0591..0x05BD ||
                code == 0x05BF ||
                code in 0x05C1..0x05C2 ||
                code in 0x05C4..0x05C7 ||
                code in 0x0610..0x061A ||
                code in 0x064B..0x065F ||
                code == 0x0670 ||
                code in 0x06D6..0x06DC ||
                code in 0x06DF..0x06E4 ||
                code in 0x06E7..0x06E8 ||
                code in 0x06EA..0x06ED ||
                code == 0x0711 ||
                code in 0x0730..0x074A ||
                code in 0x07A6..0x07B0 ||
                code in 0x07EB..0x07F3 ||
                code in 0x0816..0x0819 ||
                code in 0x081B..0x0823 ||
                code in 0x0825..0x0827 ||
                code in 0x0829..0x082D ||
                code in 0x0859..0x085B ||
                code in 0x08D3..0x08FF)
        ) {
            return null
        }
        // Round 56 Area B F4: circled and
        // parenthesized letters / circled
        // digits fold to ASCII (Ⓒⓞⓓⓔ and
        // a ⒻⒶⓀⒺ①② token read plain),
        // case preserved.
        if (code in 0x24B6..0x24CF) {
            return 'A' + (code - 0x24B6)
        }
        if (code in 0x24D0..0x24E9) {
            return 'a' + (code - 0x24D0)
        }
        if (code in 0x249C..0x24B5) {
            return 'a' + (code - 0x249C)
        }
        if (code == 0x24EA) return '0'
        // Round 58 Area B F4: halfwidth
        // katakana (ｺｰﾄﾞ) folds to the
        // fullwidth kana; the halfwidth
        // dakuten / handakuten marks drop
        // in this view, so ｸﾞﾙｰﾌﾟｺｰﾄﾞ
        // reads with the base kana the
        // label table judges (グル-プコ-ト
        // shapes ride the table too).
        if (code == 0xFF9E || code == 0xFF9F) {
            return null
        }
        if (code in 0xFF61..0xFF9D) {
            return ("。「」、・ヲァィゥェォャュョッー" +
                "アイウエオカキクケコサシスセソ" +
                "タチツテトナニヌネノハヒフヘホ" +
                "マミムメモヤユヨラリルレロワン"
                )[code - 0xFF61]
        }
        // Circled numbers ①..⑳ ride
        // foldInviteLabelCodePoint above
        // (⑫ folds to two chars).
        // Round 56 Area B F4: an accented
        // Latin letter folds to its base
        // (ċöó / codë read code) — NFD
        // decomposition judged whole: an
        // ASCII letter plus marks only,
        // never a digraph or a letter
        // whose decomposition is not
        // ASCII (ø / đ / ł sit in the
        // table below instead). Round 58
        // Area B F4: Latin Extended
        // Additional rides the same fold
        // (coḍe / codẹ / invite lịnk).
        if (code in 0x00C0..0x024F ||
            code in 0x1E00..0x1EFF
        ) {
            val decomposed = java.text.Normalizer
                .normalize(
                    ch.toString(),
                    java.text.Normalizer.Form.NFD
                )
            if (decomposed.length > 1 &&
                (decomposed[0] in 'A'..'Z' ||
                    decomposed[0] in 'a'..'z')
            ) {
                if (decomposed.drop(1).all {
                        it.category ==
                            CharCategory
                                .NON_SPACING_MARK
                    }
                ) {
                    return decomposed[0]
                }
            }
        }
        // Round 59 Area B F4: Canadian
        // syllabics ᐃ-ᐧ fold to the vowel /
        // w they carry (ᐃ i, ᐅ o, ᐈ e, ᐊ a,
        // ᐌ-ᐛ w, finals to their mark);
        // the other readings ride the
        // variant views below.
        if (code in 0x1403..0x1427) {
            return when (code) {
                0x1403, 0x1404, 0x1409 -> 'i'
                0x1405, 0x1406, 0x1407 -> 'o'
                0x1408 -> 'e'
                0x140A, 0x140B, 0x141C -> 'a'
                in 0x140C..0x141B, 0x141D -> 'w'
                0x141E, 0x141F -> '\''
                0x1420 -> '`'
                0x1421 -> 'u'
                0x1422 -> '^'
                0x1423 -> 'c'
                0x1424 -> 'o'
                0x1425 -> '"'
                0x1426 -> 'h'
                else -> '·'
            }
        }
        if (code in 0xFF10..0xFF19 ||
            code in 0xFF21..0xFF3A ||
            code in 0xFF41..0xFF5A ||
            code == 0xFF03 || code == 0xFF06 ||
            code == 0xFF0F || code == 0xFF1A ||
            code == 0xFF1B || code == 0xFF1D ||
            code == 0xFF1F
        ) {
            return (code - 0xFEE0).toChar()
        }
        return when (ch) {
            'ك', 'ڪ' -> 'ک'
            'ڈ', 'ڊ', 'ډ' -> 'د'
            'ي', 'ى' -> 'ی'
            'ة', 'ھ', 'ه' -> 'ہ'
            'أ', 'إ', 'آ' -> 'ا'
            'ؤ' -> 'و'
            'ۓ' -> 'ے'
            // Round 55 Area B F6: Cyrillic /
            // Greek homoglyphs fold to the
            // Latin letter they impersonate
            // in this view only — Сode,
            // cοde and jοin read as the
            // plain label; a name with no
            // label match stays untouched.
            'С' -> 'C'
            'с' -> 'c'
            'О', 'Ο' -> 'O'
            'о', 'ο' -> 'o'
            'Е', 'Ε' -> 'E'
            'е', 'ε' -> 'e'
            'А', 'Α' -> 'A'
            'а', 'α' -> 'a'
            'В', 'Β' -> 'B'
            'К', 'Κ' -> 'K'
            'к', 'κ' -> 'k'
            'М', 'Μ' -> 'M'
            'Н', 'Η' -> 'H'
            'Р', 'Ρ' -> 'P'
            'р', 'ρ' -> 'p'
            'Т', 'Τ' -> 'T'
            'τ' -> 't'
            'Х', 'Χ' -> 'X'
            'х', 'χ' -> 'x'
            'у', 'υ' -> 'u'
            'Ι', 'І' -> 'I'
            'ι', 'і' -> 'i'
            'Ј' -> 'J'
            'ј' -> 'j'
            'Ν' -> 'N'
            'ν' -> 'v'
            'Ζ' -> 'Z'
            'ω' -> 'w'
            // Round 56 Area B F4: U+0501
            // (ԁ, the d lookalike in coԁe)
            // and its capital, the Latin
            // letters NFD cannot split
            // (ø / đ / ł), and small caps
            // (ᴄᴏᴅᴇ / ᴋod read code / kod;
            // small caps fold lowercase, so
            // a space-only small-caps token
            // keeps the lowercase guard).
            'Ԁ' -> 'D'
            'ԁ' -> 'd'
            'Ø' -> 'O'
            'ø' -> 'o'
            'Đ' -> 'D'
            'đ' -> 'd'
            'Ł' -> 'L'
            'ł' -> 'l'
            'ᴀ' -> 'a'
            'ʙ' -> 'b'
            'ᴄ' -> 'c'
            'ᴅ' -> 'd'
            'ᴇ' -> 'e'
            'ꜰ' -> 'f'
            'ɢ' -> 'g'
            'ʜ' -> 'h'
            'ɪ' -> 'i'
            'ᴊ' -> 'j'
            'ᴋ' -> 'k'
            'ʟ' -> 'l'
            'ᴍ' -> 'm'
            'ɴ' -> 'n'
            'ᴏ' -> 'o'
            'ᴘ' -> 'p'
            'ꞯ' -> 'q'
            'ʀ' -> 'r'
            'ꜱ' -> 's'
            'ᴛ' -> 't'
            'ᴜ' -> 'u'
            'ᴠ' -> 'v'
            'ᴡ' -> 'w'
            'ʏ' -> 'y'
            'ᴢ' -> 'z'
            // Round 57 Area B: modifier /
            // superscript / subscript letters
            // and digits (ᶜᵒᵈᵉ, ᶠᵃᵏᵉ¹²,
            // FAKE₁₂) and the letterlike
            // capitals (ℂode) fold to the
            // ASCII they picture, case as
            // pictured — a space-only
            // superscript token keeps the
            // lowercase guard, exactly as
            // small caps do above.
            'ᵃ' -> 'a'
            'ᵇ' -> 'b'
            'ᶜ' -> 'c'
            'ᵈ' -> 'd'
            'ᵉ' -> 'e'
            'ᶠ' -> 'f'
            'ᵍ' -> 'g'
            'ʰ' -> 'h'
            'ⁱ' -> 'i'
            'ʲ' -> 'j'
            'ᵏ' -> 'k'
            'ˡ' -> 'l'
            'ᵐ' -> 'm'
            'ⁿ' -> 'n'
            'ᵒ' -> 'o'
            'ᵖ' -> 'p'
            'ʳ' -> 'r'
            'ˢ' -> 's'
            'ᵗ' -> 't'
            'ᵘ' -> 'u'
            'ᵛ' -> 'v'
            'ʷ' -> 'w'
            'ˣ' -> 'x'
            'ʸ' -> 'y'
            'ᶻ' -> 'z'
            'ᴬ' -> 'A'
            'ᴮ' -> 'B'
            'ᴰ' -> 'D'
            'ᴱ' -> 'E'
            'ᴳ' -> 'G'
            'ᴴ' -> 'H'
            'ᴵ' -> 'I'
            'ᴶ' -> 'J'
            'ᴷ' -> 'K'
            'ᴸ' -> 'L'
            'ᴹ' -> 'M'
            'ᴺ' -> 'N'
            'ᴼ' -> 'O'
            'ᴾ' -> 'P'
            'ᴿ' -> 'R'
            'ᵀ' -> 'T'
            'ᵁ' -> 'U'
            'ⱽ' -> 'V'
            'ᵂ' -> 'W'
            '⁰' -> '0'
            '¹' -> '1'
            '²' -> '2'
            '³' -> '3'
            '⁴' -> '4'
            '⁵' -> '5'
            '⁶' -> '6'
            '⁷' -> '7'
            '⁸' -> '8'
            '⁹' -> '9'
            'ₐ' -> 'a'
            'ₑ' -> 'e'
            'ₕ' -> 'h'
            'ᵢ' -> 'i'
            'ⱼ' -> 'j'
            'ₖ' -> 'k'
            'ₗ' -> 'l'
            'ₘ' -> 'm'
            'ₙ' -> 'n'
            'ₒ' -> 'o'
            'ₚ' -> 'p'
            'ᵣ' -> 'r'
            'ₛ' -> 's'
            'ₜ' -> 't'
            'ᵤ' -> 'u'
            'ᵥ' -> 'v'
            'ₓ' -> 'x'
            '₀' -> '0'
            '₁' -> '1'
            '₂' -> '2'
            '₃' -> '3'
            '₄' -> '4'
            '₅' -> '5'
            '₆' -> '6'
            '₇' -> '7'
            '₈' -> '8'
            '₉' -> '9'
            'ℂ' -> 'C'
            'ℭ' -> 'C'
            'ℌ' -> 'H'
            'ℑ' -> 'I'
            'ℜ' -> 'R'
            'ℨ' -> 'Z'
            'ℍ' -> 'H'
            'ℕ' -> 'N'
            'ℙ' -> 'P'
            'ℚ' -> 'Q'
            'ℝ' -> 'R'
            'ℤ' -> 'Z'
            // Round 58 Area B F4: letterlike
            // script letters (Codℯ, Invite
            // ℒink), Kelvin Kod, long-s
            // ſhare (Java (?i) is ASCII-only,
            // so ſ never read as s), dotless
            // ı (invıte / lınk), eth coðe,
            // IPA ɡroup / ʃhare, lunate
            // sigma ϲode, Cyrillic ѕhare,
            // Armenian cօde / codե, Coptic
            // cⲟde / codⲉ and Cherokee Ꮯode
            // fold to the Latin letter they
            // impersonate in this view only.
            'ℯ' -> 'e'
            'ℒ' -> 'L'
            'ℓ' -> 'l'
            'ℴ' -> 'o'
            'ℊ' -> 'g'
            'ℎ' -> 'h'
            'K' -> 'K'
            'Å' -> 'A'
            'ſ' -> 's'
            'ı' -> 'i'
            'İ' -> 'I'
            'ð' -> 'd'
            'Ð' -> 'D'
            'ɡ' -> 'g'
            'ʃ' -> 's'
            'ϲ' -> 'c'
            'Ϲ' -> 'C'
            'ѕ' -> 's'
            'Ѕ' -> 'S'
            'һ' -> 'h'
            'Һ' -> 'H'
            'օ' -> 'o'
            'Օ' -> 'O'
            'ե' -> 'e'
            'Ե' -> 'E'
            'ⲟ' -> 'o'
            'Ⲟ' -> 'O'
            'ⲉ' -> 'e'
            'Ⲉ' -> 'E'
            'ⲁ' -> 'a'
            'Ⲁ' -> 'A'
            'ⲕ' -> 'k'
            'Ⲕ' -> 'K'
            'ⲥ' -> 'c'
            'Ⲥ' -> 'C'
            'ⲧ' -> 't'
            'Ⲧ' -> 'T'
            'ⲣ' -> 'p'
            'Ⲣ' -> 'P'
            'ⲭ' -> 'x'
            'Ⲭ' -> 'X'
            'Ꮯ' -> 'C'
            // Round 59 Area B F4: Coptic /
            // Armenian / Cherokee / Georgian
            // lookalikes fold to the Latin
            // letter they impersonate in this
            // view only (lⲓnk, joiⲛ, ⲗink,
            // ⲅroup, coⲇe, ⲙagic, groⲩp;
            // lինk, լink, liնk, linկ, գroup,
            // tickeտ, gրoup, սhare, վoucher,
            // eխclusive, aցcess, memբer,
            // մagic, պortal, sհare, ջoin,
            // ֆree, securitյ, doւnload;
            // codᎬ, Ꮝhare, Ꮭink, linᏦ,
            // Ꭻoin, Ꮐroup, gᏒoup, doᏬnload;
            // cოde, lიnk, mაgic, ლink, joiნ,
            // linკ, გroup, tickeტ, gრoup,
            // სhare, ვoucher, eხclusive,
            // aცcess, aწcess, aჭcess, ღroup,
            // ყr, შhare, ჩhat, ჯoin, sჰare).
            // Ambiguous glyphs (ⲃ b/v, ⲏ
            // h/e/n, ⲅ g/r, Ꮑ H/N, ძ d/z,
            // ჟ z/j and kin) carry their
            // other readings in the variant
            // views; capitals fold uppercase.
            'ⲓ' -> 'i'
            'Ⲓ' -> 'I'
            'ⲛ' -> 'n'
            'Ⲛ' -> 'N'
            'ⲗ' -> 'l'
            'Ⲗ' -> 'L'
            'ⲅ' -> 'g'
            'Ⲅ' -> 'G'
            'ⲇ' -> 'd'
            'Ⲇ' -> 'D'
            'ⲏ' -> 'h'
            'Ⲏ' -> 'H'
            'ⲙ' -> 'm'
            'Ⲙ' -> 'M'
            'ⲃ' -> 'b'
            'Ⲃ' -> 'B'
            'ⲩ' -> 'u'
            'Ⲩ' -> 'U'
            'ի' -> 'i'
            'Ի' -> 'I'
            'լ' -> 'l'
            'Լ' -> 'L'
            'ն' -> 'n'
            'Ն' -> 'N'
            'կ' -> 'k'
            'Կ' -> 'K'
            'գ' -> 'g'
            'Գ' -> 'G'
            'տ' -> 't'
            'Տ' -> 'T'
            'ր' -> 'r'
            'Ր' -> 'R'
            'ս' -> 's'
            'Ս' -> 'S'
            'վ' -> 'v'
            'Վ' -> 'V'
            'խ' -> 'x'
            'Խ' -> 'X'
            'ց' -> 'c'
            'Ց' -> 'C'
            'զ' -> 'z'
            'Զ' -> 'Z'
            'բ' -> 'b'
            'Բ' -> 'B'
            'մ' -> 'm'
            'Մ' -> 'M'
            'պ' -> 'p'
            'Պ' -> 'P'
            'հ' -> 'h'
            'Հ' -> 'H'
            'ջ' -> 'j'
            'Ջ' -> 'J'
            'ֆ' -> 'f'
            'Ֆ' -> 'F'
            'յ' -> 'y'
            'Յ' -> 'Y'
            'ւ' -> 'w'
            'Ւ' -> 'W'
            'Ꭼ' -> 'E'
            'Ꭵ' -> 'I'
            'Ꮑ' -> 'H'
            'Ꮙ' -> 'O'
            'Ꮦ' -> 'T'
            'Ꭷ' -> 'K'
            'Ꮻ' -> 'O'
            'Ꮝ' -> 'S'
            'Ꮭ' -> 'L'
            'Ꮶ' -> 'K'
            'Ꭻ' -> 'J'
            'Ꮐ' -> 'G'
            'Ꮢ' -> 'R'
            'Ꮼ' -> 'W'
            'Ꮲ' -> 'B'
            'ო' -> 'o'
            'ი' -> 'i'
            'ა' -> 'a'
            'ლ' -> 'l'
            'ნ' -> 'n'
            'კ' -> 'k'
            'გ' -> 'g'
            'ტ' -> 't'
            'რ' -> 'r'
            'ს' -> 's'
            'ვ' -> 'v'
            'ხ' -> 'x'
            'ც' -> 'c'
            'ძ' -> 'd'
            'წ' -> 'c'
            'ჭ' -> 'c'
            'ჟ' -> 'z'
            'ღ' -> 'g'
            'ყ' -> 'q'
            'შ' -> 's'
            'ჩ' -> 'c'
            'ჯ' -> 'j'
            'ჰ' -> 'h'
            // Round 60 Area B F7: the next
            // Georgian (ბდეზთმპუფქ), Armenian
            // (աոռփք), Coptic (ⲡⲍ), Greek (ϳ)
            // and Cyrillic (ҏԝԛ) lookalikes
            // fold to the Latin letter they
            // impersonate in this view only
            // (memბer, coდe, sეcret, priზe,
            // tickeთ, მagic, პortal, groუp,
            // ფree, linქ; աccess, cոde,
            // gրoup, փortal, քr; ⲡortal,
            // priⲍe; ϳoin; gҏoup, ԝelcome,
            // ԛr). Ambiguous glyphs (ზ z/3,
            // თ t/o, ფ p/f, ո o/u, փ p/f,
            // ք q/p/k, ϳ j/y/i, ҏ r/p, ԛ q/g)
            // carry their other readings in
            // the variant views; Armenian /
            // Coptic / Greek / Cyrillic
            // capitals fold uppercase.
            'ბ' -> 'b'
            'დ' -> 'd'
            'ე' -> 'e'
            'ზ' -> 'z'
            'თ' -> 't'
            'მ' -> 'm'
            'პ' -> 'p'
            'უ' -> 'u'
            'ფ' -> 'p'
            'ქ' -> 'k'
            'ա' -> 'a'
            'Ա' -> 'A'
            'ո' -> 'o'
            'Ո' -> 'O'
            'ռ' -> 'r'
            'Ռ' -> 'R'
            'փ' -> 'p'
            'Փ' -> 'P'
            'ք' -> 'q'
            'Ք' -> 'Q'
            'ⲡ' -> 'p'
            'Ⲡ' -> 'P'
            'ⲍ' -> 'z'
            'Ⲍ' -> 'Z'
            'ϳ' -> 'j'
            'Ϳ' -> 'J'
            'ҏ' -> 'r'
            'Ҏ' -> 'R'
            'ԝ' -> 'w'
            'Ԝ' -> 'W'
            'ԛ' -> 'q'
            'Ԛ' -> 'Q'
            // Round 61 Area B F8: IPA ɑ /
            // ə (ɑccess, codə), script ℘
            // (℘ortal), estimated ℮
            // (pri℮e link) and Ohm Ω
            // (Ωpen link) fold to the Latin
            // letter they impersonate in
            // this view only; the
            // parenthesized letters
            // ⒜-⒵ already fold above
            // (⒞⒪⒟⒠ reads code).
            'ɑ' -> 'a'
            'ə' -> 'e'
            '℘' -> 'P'
            '℮' -> 'e'
            'Ω' -> 'O'
            else -> ch
        }
    }

    /**
     * Round 59 Area B F4: the other Latin
     * readings of an ambiguous lookalike
     * glyph, base reading first — the
     * variant views in [stripInviteCodeLabels]
     * judge each reading whole, so ⲃoucher
     * and memⲃer, liⲏk and sⲏare and codⲏ,
     * ⲅroup and gⲅoup, Ꮑ in link and share,
     * a Canadian ᐌ in welcome and secret
     * all read as the plain label they
     * impersonate. Case twins ride too, so
     * a disguised token letter keeps the
     * space-only uppercase guard honest.
     * Null for an unambiguous glyph.
     */
    private fun foldInviteLabelAlternatives(
        ch: Char
    ): List<Char>? = when (ch) {
        'ⲓ' -> listOf('i', 'I')
        'ⲛ' -> listOf('n', 'N')
        'ⲗ' -> listOf('l', 'L')
        'ⲅ' -> listOf('g', 'G', 'r', 'R')
        'ⲇ' -> listOf('d', 'D')
        'ⲏ' -> listOf('h', 'H', 'e', 'E', 'n', 'N')
        'ⲙ' -> listOf('m', 'M')
        'ⲃ' -> listOf('b', 'B', 'v', 'V')
        'ⲩ' -> listOf('u', 'U', 'y', 'Y', 'v', 'V')
        'ի' -> listOf('i', 'I', 'h', 'H')
        'լ' -> listOf('l', 'L')
        'ն' -> listOf('n', 'N', 'u', 'U')
        'կ' -> listOf('k', 'K')
        'գ' -> listOf('g', 'G', 'q', 'Q')
        'տ' -> listOf('t', 'T', 'u', 'U')
        'ր' -> listOf('r', 'R', 'p', 'P')
        'ս' -> listOf('s', 'S', 'u', 'U')
        'վ' -> listOf('v', 'V', 'q', 'Q')
        'խ' -> listOf('x', 'X')
        'ց' -> listOf('c', 'C', 'g', 'G')
        'զ' -> listOf('z', 'Z')
        'բ' -> listOf('b', 'B')
        'մ' -> listOf('m', 'M')
        'պ' -> listOf('p', 'P')
        'հ' -> listOf('h', 'H')
        'ջ' -> listOf('j', 'J')
        'ֆ' -> listOf('f', 'F')
        'յ' -> listOf('y', 'Y', 'j', 'J')
        'ւ' -> listOf('w', 'W', 'v', 'V')
        'Ꭼ' -> listOf('E', 'e', 'G', 'g', 'V', 'v')
        'Ꭵ' -> listOf('I', 'i', 'V', 'v')
        'Ꮑ' -> listOf('H', 'h', 'N', 'n')
        'Ꮙ' -> listOf('O', 'o', 'Q', 'q', 'V', 'v')
        'Ꮦ' -> listOf('T', 't', 'E', 'e')
        'Ꭷ' -> listOf('K', 'k', 'D', 'd')
        'Ꮻ' -> listOf('O', 'o', 'W', 'w', 'I', 'i')
        'Ꮝ' -> listOf('S', 's')
        'Ꮭ' -> listOf('L', 'l', 'T', 't')
        'Ꮶ' -> listOf('K', 'k', 'T', 't')
        'Ꭻ' -> listOf('J', 'j', 'G', 'g', 'U', 'u')
        'Ꮐ' -> listOf('G', 'g', 'N', 'n', 'H', 'h')
        'Ꮢ' -> listOf('R', 'r', 'S', 's', 'V', 'v')
        'Ꮼ' -> listOf('W', 'w', 'O', 'o')
        'Ꮲ' -> listOf('B', 'b', 'P', 'p', 'L', 'l')
        'ო' -> listOf('o', 'O')
        'ი' -> listOf('i', 'I')
        'ა' -> listOf('a', 'A')
        'ლ' -> listOf('l', 'L')
        'ნ' -> listOf('n', 'N')
        'კ' -> listOf('k', 'K')
        'გ' -> listOf('g', 'G')
        'ტ' -> listOf('t', 'T')
        'რ' -> listOf('r', 'R')
        'ს' -> listOf('s', 'S')
        'ვ' -> listOf('v', 'V')
        'ხ' -> listOf('x', 'X', 'h', 'H')
        'ც' -> listOf('c', 'C')
        'ძ' -> listOf('d', 'D', 'z', 'Z', 'j', 'J')
        'წ' -> listOf('c', 'C', 't', 'T')
        'ჭ' -> listOf('c', 'C', 'h', 'H')
        'ჟ' -> listOf('z', 'Z', 'j', 'J')
        'ღ' -> listOf('g', 'G')
        'ყ' -> listOf('q', 'Q')
        'შ' -> listOf('s', 'S', 'h', 'H')
        'ჩ' -> listOf('c', 'C', 'h', 'H')
        'ჯ' -> listOf('j', 'J')
        'ჰ' -> listOf('h', 'H')
        // Round 60 Area B F7: the other
        // readings of the new glyphs.
        'ბ' -> listOf('b', 'B')
        'დ' -> listOf('d', 'D')
        'ე' -> listOf('e', 'E')
        'ზ' -> listOf('z', 'Z', '3')
        'თ' -> listOf('t', 'T', 'o', 'O')
        'მ' -> listOf('m', 'M')
        'პ' -> listOf('p', 'P')
        'უ' -> listOf('u', 'U')
        'ფ' -> listOf('p', 'P', 'f', 'F')
        'ქ' -> listOf('k', 'K')
        'ա' -> listOf('a', 'A')
        'ո' -> listOf('o', 'O', 'u', 'U')
        'ռ' -> listOf('r', 'R')
        'փ' -> listOf('p', 'P', 'f', 'F')
        'ք' -> listOf('q', 'Q', 'p', 'P', 'k', 'K')
        'ⲡ' -> listOf('p', 'P')
        'ⲍ' -> listOf('z', 'Z')
        'ϳ' -> listOf('j', 'J', 'y', 'Y', 'i', 'I')
        'ҏ' -> listOf('r', 'R', 'p', 'P')
        'ԝ' -> listOf('w', 'W')
        'ԛ' -> listOf('q', 'Q', 'g', 'G')
        // Round 61 Area B F8: the other
        // readings of the new glyphs.
        'ɑ' -> listOf('a', 'A')
        'ə' -> listOf('e', 'E')
        '℘' -> listOf('P', 'p')
        '℮' -> listOf('e', 'E')
        'Ω' -> listOf('O', 'o')
        'ᐃ', 'ᐄ', 'ᐉ' -> listOf('i', 'I')
        'ᐅ', 'ᐆ' -> listOf('o', 'O')
        'ᐇ' -> listOf('o', 'O', 'e', 'E')
        'ᐈ' -> listOf('e', 'E', 'i', 'I')
        'ᐊ', 'ᐋ' -> listOf('a', 'A')
        'ᐌ', 'ᐍ' -> listOf('w', 'W', 'e', 'E')
        'ᐎ', 'ᐏ', 'ᐐ', 'ᐑ' ->
            listOf('w', 'W', 'i', 'I')
        'ᐒ', 'ᐓ', 'ᐔ', 'ᐕ', 'ᐖ' ->
            listOf('w', 'W', 'o', 'O')
        'ᐗ', 'ᐘ', 'ᐙ', 'ᐚ', 'ᐛ' ->
            listOf('w', 'W', 'a', 'A')
        'ᐜ' -> listOf('a', 'A', 'i', 'I')
        'ᐝ' -> listOf('w', 'W')
        'ᐞ', 'ᐟ' -> listOf('\'', '`')
        'ᐠ' -> listOf('`', '\'')
        'ᐡ' -> listOf('u', 'U', 'c', 'C')
        'ᐢ' -> listOf('^', 'A')
        'ᐣ' -> listOf('c', 'C')
        'ᐤ' -> listOf('o', 'O', '0')
        'ᐥ' -> listOf('"', '\'')
        'ᐦ' -> listOf('h', 'H', '1')
        'ᐧ' -> listOf('·', '.')
        else -> null
    }

    // Round 46 Area B F4: an invite URL in a name —
    // our host (any path/query shape, scheme or
    // bare), the custom scheme, or any host's
    // /join/CODE (path or ?code= form), with an
    // optional "Join:" label glued in front. The
    // whole token goes: WhatsApp linkifies it whole.
    // Round 47 Area B F1: the query form escaped
    // on a BARE host ("evil.com/join?code=FAKE12",
    // "www.evil.com/join/?code=FAKE12" — the bare
    // alternative knew only /join/CODE) and on the
    // custom scheme ("onecrore://join?code=FAKE12"
    // — the lookbehind knew only join/CODE); the
    // scheme form also missed /join/?code=. Every
    // host/scheme form now takes path AND query
    // (/join?code=, /join/?code=, code among other
    // params), so no fake invite rides the name
    // line above the real Join line.
    // Round 48 Area B F1: a hyphen-split code in
    // the URL ("evil.com/join/FAKE-12",
    // "evil.com/join?code=FAKE-12") missed the
    // [a-z0-9]{6} token, yet WhatsApp linkifies
    // the whole URL and the landing normalize
    // strips the punctuation back to FAKE12 — a
    // working fake invite above the real Join
    // line. The URL code token now also takes
    // exactly six alphanumerics split by one
    // hyphen (any split point), never a longer
    // hyphenated word ("evil.com/join/well-known"
    // is no code shape and stays): the split
    // form may not run into more alphanumerics
    // or another hyphen segment, while the
    // plain form keeps its old whole-token
    // swallow.
    // Round 49 Area B F1: the separator list was
    // still incomplete — normalizeInviteCode
    // strips EVERY non-alphanumeric, so a URL
    // code split as FAKE_12 / FAKE.12 / FAKE/12 /
    // FAKE–12 / FAKE--12 / FAKE-1-2 (path, query,
    // https or onecrore) and a label code split
    // as FAKE:12 / FAKE,12 / FAKE|12 / FAKE\12 /
    // FAKE+12 / FAKE=12 / FAKE~12 / FAKE·12 /
    // FAKE•12 / FAKE：12 / FAKE 12 / FAKE--12 /
    // FAKE-1-2 all survived and normalize back
    // to FAKE12. One shared token now, the exact
    // inverse of normalize: exactly six ASCII
    // alphanumerics with any non-alphanumeric
    // run (single, repeated, mixed, space, or a
    // %XX URL escape) between any of them. It
    // may not run into a seventh alphanumeric
    // or another separated segment, so longer
    // words ("well-known", "well.known",
    // "my_group", "FAKE-12-34") stay; a space
    // after the sixth alphanumeric is a word
    // boundary ("Code: FAKE_12 Durood" still
    // strips), and in a URL a structural suffix
    // (/path, ?query, #frag, &param, .html)
    // still swallows whole. The join route
    // likewise takes repeated slashes and a
    // ?/# code param among &/; params.
    // Round 50 Area B F1/F2: the token unit is
    // one ASCII alphanumeric OR its %XX encoding
    // (%41 = A, %46 = F, %31 = 1) — a percent-
    // encoded letter inside the code segment
    // ("evil.com/join/F%41KE12") decoded back to
    // FAKE12 on the landing page yet survived.
    // Encodings of non-alphanumerics stay mere
    // separators, as before.
    private val INVITE_CODE_UNIT =
        """(?:[a-z0-9]|%(?:3[0-9]|[46][1-9a-f]|[57][0-9a]))"""

    private val INVITE_CODE_TOKEN_CORE =
        INVITE_CODE_UNIT +
            """(?:(?:%[0-9a-f]{2}|[^a-z0-9])*""" +
            INVITE_CODE_UNIT + """){5}"""

    // Round 50 Area B F2: a structural suffix
    // after the URL code swallows whole — any
    // .ext (".json", ".txt", ".tar.gz", not
    // only .html/.php/.aspx/.jsp), a ;matrix
    // param ("FAKE12;param") and a %XX form
    // ("FAKE12%2Fextra") all rode the name as
    // one linkified fake invite. A numeric
    // suffix ("FAKE12.34") is another separated
    // segment, not an extension, and stays.
    private val INVITE_URL_CODE_TOKEN =
        INVITE_CODE_TOKEN_CORE +
            """(?:\.[a-z][a-z0-9]*)*""" +
            """(?![a-z0-9])""" +
            """(?![^a-z0-9\s/?#&=%;]+[a-z0-9])"""

    private val INVITE_LABEL_CODE_TOKEN =
        INVITE_CODE_TOKEN_CORE +
            """(?![a-z0-9])""" +
            """(?![^a-z0-9\s]+[a-z0-9])"""

    // A label token whose unit separators may not
    // carry "=" (or its %3d encoding): after a
    // query / fragment / matrix introducer
    // ("join?t=about") the param name and value
    // are judged as a param by the URL table, and
    // must not be re-read as one separated token
    // spanning the "=" (t + about = six units).
    private val INVITE_LABEL_TOKEN_NO_EQUALS =
        INVITE_CODE_UNIT +
            """(?:(?:%(?!3d)[0-9a-f]{2}""" +
            """|[^a-z0-9=])*""" +
            INVITE_CODE_UNIT + """){5}""" +
            """(?![a-z0-9])""" +
            """(?![^a-z0-9\s]+[a-z0-9])"""

    // Round 50 Area B F1: a bare "Invite/Join"
    // (or bare "Code") + token strips only
    // when the token is exactly code-shaped
    // [A-Z0-9]{6} (separators / uppercase %XX
    // encodings allowed) — "Invite FAKE12",
    // "Join: FAKE12" and "Code FAKE12" go,
    // while legit "Join Durood Group",
    // "Invite circle" and "Durood Code
    // Circle" stay byte-identical.
    private val INVITE_UPPER_CODE_UNIT =
        """(?:[A-Z0-9]|%(?:3[0-9]|4[1-9A-Fa-f]|5[0-9Aa]))"""

    private val INVITE_UPPER_CODE_TOKEN =
        """(?-i:""" + INVITE_UPPER_CODE_UNIT +
            """(?:(?:%[0-9A-Fa-f]{2}|[^A-Za-z0-9])*""" +
            INVITE_UPPER_CODE_UNIT + """){5})""" +
            """(?![A-Za-z0-9])""" +
            """(?![^A-Za-z0-9\s]+[A-Za-z0-9])"""

    // Round 53 Area B F1: the bare join
    // route's path token takes the URL
    // structural suffix the host form
    // always did — "join;param/FAKE12/path"
    // (and plain "join/FAKE12/path") rode
    // whole because the label token's
    // separated-segment lookahead refused
    // the /path. Same [A-Z0-9]{6} guard,
    // same separated-segment refusal for
    // a hyphen tail ("join/FAKE12-34"
    // stays), only / ? # & = % ; suffixes
    // swallow like the host route.
    private val INVITE_UPPER_URL_CODE_TOKEN =
        """(?-i:""" + INVITE_UPPER_CODE_UNIT +
            """(?:(?:%[0-9A-Fa-f]{2}|[^A-Za-z0-9])*""" +
            INVITE_UPPER_CODE_UNIT + """){5})""" +
            """(?:\.[a-z][a-z0-9]*)*""" +
            """(?![A-Za-z0-9])""" +
            """(?![^A-Za-z0-9\s/?#&=%;]+[A-Za-z0-9])"""

    // Round 50 Area B F2: the join route segment
    // and the code param name take %XX-encoded
    // letters ("evil.com/%6aoin/FAKE12",
    // "?%63ode=FAKE12"), and dot segments ride
    // the route ("evil.com/./join/FAKE12",
    // "/join/./FAKE12") — browsers normalize
    // both back to the plain join route.
    // Round 53 Area B F1: a matrix param rides
    // the join segment itself —
    // "evil.com/join;param/FAKE12",
    // "join;jsessionid=xyz/FAKE12",
    // "join%3b/FAKE12", "join%3bparam/FAKE12",
    // "https://evil.com/join;param?code=FAKE12",
    // "onecrore://join;param/FAKE12" and the
    // bare "join;param/FAKE12" all survived:
    // the dot segment took a ;matrix tail
    // (Round 52) but the join segment did not,
    // and matrix-stripping servers route them
    // to the working fake. The join segment
    // now takes the same optional ;matrix /
    // %3b tail everywhere it rides (host path,
    // host query, scheme, bare), the value
    // ending at the next route separator or
    // query mark. A non-code tail still stays:
    // "example.com/join;param/about" is no
    // code shape, "join;param/FAKE123" is
    // seven alphanumerics, and a non-join
    // segment ("example.com/about;param/
    // FAKE12") is no route at all.
    // Round 54 Area B F4: the code param
    // also rides the join segment's matrix
    // tail itself — "join%3bcode=FAKE12",
    // "join;code%3dFAKE12", "join%3bcode
    // %3dFAKE12" — and the query equals
    // rides encoded too ("join?code%3d
    // FAKE12", "join;param?code%3dFAKE12"):
    // the matrix tail swallowed the whole
    // code param and the literal "=" never
    // matched its %3d form, so the fake
    // rode whole. The join letters split
    // out as a base so the matrix route
    // below can take the ; / %3b itself
    // instead of the tail swallowing it,
    // and one shared code-param-equals
    // takes "=" or %3d everywhere a code
    // param rides. A non-code value still
    // stays ("join;code=about", a seven-
    // alphanumeric FAKE123, a fullwidth
    // token on an encoded route).
    private val INVITE_JOIN_BASE =
        """(?:j|%6a|%4a|ј|Ј)""" +
            """(?:o|%6f|%4f|ο|Ο|о|О)""" +
            """(?:i|%69|%49|ι|Ι|і|І)""" +
            """(?:n|%6e|%4e)"""

    // Round 55 Area B F5: the route
    // segment is not only join —
    // invitation/FAKE12, join-group/
    // FAKE12, group/FAKE12 and enter/
    // FAKE12 ride the same route, and
    // the segment takes a file
    // extension (join.html?code=,
    // join.php?code=, lower token too
    // on the query form). A non-route
    // segment (about/FAKE12) and a
    // seven-alphanumeric tail stay.
    // Round 56 Area B F3: the route
    // segment list was still a list —
    // joining / membership / register /
    // signup / access / entry / gate /
    // room / chat / community / g / i /
    // r / ref / share / connect /
    // welcome rode the same route whole
    // (host, bare and query forms ride
    // this one base). Long words ride
    // before the single letters they
    // start with; about/FAKE12 and a
    // FAKE123 tail still stay.
    // Round 57 Area B: the neighbouring
    // route words rode whole the same
    // way — invite(s), join-us /
    // joinnow / join_now, sign-up /
    // sign_up, login / log-in,
    // onboarding, redeem, claim,
    // activate, verify, confirm, enrol /
    // enroll, admission, referral,
    // refer, member(s), the plurals
    // groups / rooms / chats / channels
    // / communities / gates / entries /
    // joins / joinings / invitations /
    // registers / signups / welcomes /
    // connects / shares / refs /
    // memberships, and pass / secret /
    // private / hidden / direct / magic
    // / deep / security / activation /
    // registration / enrolment /
    // voucher / ticket / promo / dawat /
    // halqa, host and bare alike. Long
    // forms ride before the prefixes
    // they start with; about/FAKE12, a
    // bare lowercase token and a
    // FAKE123 tail still stay.
    // Round 60 Area B F2: admin / owner /
    // auth / account / profile /
    // dashboard / main / public and the
    // glued mylink / getstarted /
    // startnow / joinfree / joinhere /
    // clickhere / taphere / openhere /
    // enterhere / comehere / gohere /
    // addnow / joinfast / quickjoin /
    // easyjoin / fastjoin / instantjoin /
    // directjoin / securejoin /
    // privatejoin / publicjoin /
    // officialjoin / premiumjoin /
    // freejoin / groupjoin / teamjoin /
    // familyjoin / circlejoin /
    // halqajoin / mehfiljoin /
    // sangatjoin / duroodjoin /
    // zikrjoin / salamjoin / majlisjoin /
    // jamaatjoin / friendsjoin /
    // welcomehere / welcomenow /
    // connectnow / sharenow / followme /
    // joinwithus / joinwithme / bewithus /
    // comealong / comejoin / letsjoin /
    // letjoin / getinside / stepin /
    // walkin / dropin / popin / checkin /
    // registernow / subscribenow /
    // followus / joinourgroup / joingroup /
    // joingroupnow / invitegroup rode the
    // same route whole, host and bare.
    // Glued forms ride before the
    // prefixes they start with; about /
    // home / page / site / help / info
    // routes, a bare lowercase token and
    // a FAKE123 tail still stay.
    // Round 61 Area B F2: leader / chief
    // / boss / mod / staff / crew /
    // support / faq / contact / details
    // / view / show / see / look /
    // watch / read / listen / play /
    // inner / gold / star / ready /
    // index / landing / web / grab /
    // accept / allow / permit / grant /
    // unlock / close / lock / true /
    // genuine / original / authentic /
    // certified and the glued joinin /
    // joinup / loginnow / comein /
    // comeinside / stepinside /
    // walkinside / dropby / popby /
    // clicknow / tapnow / pressnow /
    // opennow / startjoin / beginjoin /
    // letsgo / comeon / hurryup /
    // actnow / applynow / enrollnow /
    // registerme / addmein / countmein
    // / includeme / signmeup / hookmeup
    // / dontwait / lastchance rode the
    // same route whole, host and bare.
    // Glued forms ride before the
    // prefixes they start with; about /
    // home / page / site / help / info
    // routes, a bare lowercase token
    // and a FAKE123 tail still stay.
    // Round 62 Area B F3/F4:
    // commander / warden / officer /
    // marshal / lieutenant / colonel /
    // major / sergeant / inspector /
    // constable / elder / guardian /
    // custodian / trustee / keeper /
    // holder / bearer / proprietor /
    // landlord / headman / convener /
    // judge / justice / queen /
    // princess / emperor / sultan /
    // nawab / raja / rani, leaders /
    // chiefs / bosses / captains /
    // moderators / volunteers /
    // followers / owners / admins and
    // license / licence / certificate
    // / diploma / degree / visa /
    // passport / identity ride the
    // same route whole, host and
    // bare (permit already rode it).
    // about / home / page / site /
    // help / info routes, a bare
    // lowercase token and a FAKE123
    // tail still stay.
    // Round 63 Area B F1/F2/F3: the
    // Commanders .. Permits plurals, the
    // Heads .. Passphrases plurals and
    // Admiral .. Scholar ride the same route
    // whole, host and bare. about / home /
    // page / site / help / info routes, a
    // bare lowercase token and a FAKE123
    // tail still stay.
    // Round 64 Area B: the singular
    // community / religious words
    // Society .. Tester ride the
    // route whole, host and bare
    // (plurals out of scope). Bare
    // label strip / extract stays
    // owner-decision separate — not
    // added there. about / home /
    // page / site / help / info
    // routes, a bare lowercase token
    // and a FAKE123 tail still stay.
    private val INVITE_ROUTE_BASE =
        """(?:association|foundation""" +
            """|committee|madrasah|movement""" +
            """|anjuman|council|khanqah|madrasa""" +
            """|maulana|mission|muazzin|muezzin""" +
            """|murshid|network|society|allama""" +
            """|astana|buzurg|darbar|dargah""" +
            """|khadim|khatib|khwaja|masjid""" +
            """|molana|mosque|shaykh|sheikh""" +
            """|tester|ameer|forum|hafiz|jamia""" +
            """|mazar|mufti|nazim|trust|union""" +
            """|ustad|amir|baba|club|haji|imam""" +
            """|qari|syed|wali|pir""" +
            """|confirmations|subscriptions|verifications""" +
            """|certificates|contributors|coordinators""" +
            """|participants|benefactors|enrollments""" +
            """|lieutenants|passphrases|permissions""" +
            """|proprietors|secretaries|subscribers""" +
            """|supervisors|ambassador|chancellor|commanders""" +
            """|constables|custodians|identities|inspectors""" +
            """|organizers|presidents|princesses|publishers""" +
            """|signatures|treasurers|approvals|attendees""" +
            """|audiences|beginners|champions|conveners""" +
            """|customers|directors|guardians|landlords""" +
            """|newcomers|passcodes|passports|passwords""" +
            """|principal|professor|sergeants|usernames""" +
            """|chairmen|colonels|corporal|creators|diplomas""" +
            """|emperors|founders|governor|justices|keycards""" +
            """|licences|licenses|managers|marshals|minister""" +
            """|officers|partners|regulars|speakers|sponsors""" +
            """|starters|trustees|admiral|authors|bearers""" +
            """|clients|degrees|editors|headmen|helpers""" +
            """|holders|keepers|legends|patrons|permits""" +
            """|players|princes|scholar|senator|student""" +
            """|sultans|teacher|viewers|wardens|winners""" +
            """|badges|doctor|donors|elders|grants|heroes""" +
            """|judges|majors|nawabs|queens|stamps|cards""" +
            """|crews|heads|hosts|kings|mayor|rajas|ranis""" +
            """|seals|users|visas|dean|mods""" +
            """|certificate|lieutenant|moderators""" +
            """|proprietor|volunteers|commander|constable""" +
            """|custodian|followers|inspector|captains""" +
            """|convener|guardian|identity|landlord""" +
            """|passport|princess|sergeant|colonel""" +
            """|diploma|emperor|headman|justice""" +
            """|leaders|licence|license|marshal""" +
            """|officer|trustee|admins|bearer""" +
            """|bosses|chiefs|degree|holder""" +
            """|keeper|owners|sultan|warden""" +
            """|elder|judge|major|nawab""" +
            """|queen|raja|rani|visa""" +
            """|comeinside|lastchance|registerme""" +
            """|stepinside|walkinside|authentic""" +
            """|beginjoin|certified|countmein""" +
            """|enrollnow|includeme|startjoin""" +
            """|applynow|clicknow|dontwait|hookmeup""" +
            """|loginnow|original|pressnow|signmeup""" +
            """|addmein|contact|details|genuine""" +
            """|hurryup|landing|opennow|support""" +
            """|accept|actnow|comein|comeon|dropby""" +
            """|joinin|joinup|leader|letsgo|listen""" +
            """|permit|tapnow|unlock|allow|chief""" +
            """|close|grant|index|inner|popby|ready""" +
            """|staff|watch|boss|crew|gold|grab""" +
            """|lock|look|play|read|show|star|true""" +
            """|view|faq|mod|see|web""" +
            """|joinourgroup|joingroupnow""" +
            """|subscribenow|officialjoin""" +
            """|premiumjoin|privatejoin""" +
            """|instantjoin|directjoin""" +
            """|securejoin|publicjoin""" +
            """|welcomehere|registernow""" +
            """|joinwithus|joinwithme""" +
            """|invitegroup|friendsjoin""" +
            """|dashboard|getstarted""" +
            """|getinside|welcomenow""" +
            """|connectnow|familyjoin""" +
            """|circlejoin|halqajoin""" +
            """|mehfiljoin|sangatjoin""" +
            """|duroodjoin|majlisjoin""" +
            """|jamaatjoin|quickjoin""" +
            """|joingroup|groupjoin""" +
            """|teamjoin|zikrjoin|salamjoin""" +
            """|clickhere|enterhere""" +
            """|comealong|comehere|comejoin""" +
            """|easyjoin|fastjoin|freejoin""" +
            """|joinfree|joinhere|joinfast""" +
            """|letsjoin|sharenow|followme""" +
            """|followus|bewithus|startnow""" +
            """|account|profile|openhere""" +
            """|taphere|gohere|addnow|letjoin""" +
            """|stepin|walkin|dropin|popin""" +
            """|checkin|mylink|admin|owner""" +
            """|public|main|auth""" +
            """|invitations|invitation""" +
            """|invites|invite""" +
            """|joinings|joins|joining""" +
            """|memberships|membership""" +
            """|registers|register""" +
            """|signups|signup|sign[-_]up""" +
            """|log[-]?in|onboarding|redeem""" +
            """|claim|activation|activate""" +
            """|verify|confirm""" +
            """|enrolment|enrollment""" +
            """|enrol|enroll|admission""" +
            """|referral|refer""" +
            """|members|member|groups|group""" +
            """|rooms|room|chats|chat""" +
            """|channels|channel""" +
            """|communities|community""" +
            """|gates|gate|entries|entry""" +
            """|welcomes|welcome""" +
            """|connects|connect""" +
            """|shares|share|refs|ref""" +
            """|access|pass|secret|private""" +
            """|hidden|direct|magic|deep""" +
            """|security|registration""" +
            """|voucher|ticket|promo""" +
            """|dawat|halqa|enter""" +
            // Round 58 Area B F3: vip /
            // guest / visitor / exclusive /
            // personal / unique / special /
            // official / new / fresh /
            // latest / updated / changed /
            // coupon / qr / scan / tap /
            // open / start / download /
            // app / circle / team / majlis
            // / jamaat / durood / zikr /
            // salam / signin / sign-in /
            // joinus / joinme / join-team /
            // invite-me / get-started /
            // subscribe / premium /
            // instant / secure / verified /
            // active / live rode the same
            // route whole, host and bare.
            // Long forms ride before the
            // prefixes they start with;
            // about/FAKE12, a bare lowercase
            // token and a FAKE123 tail stay.
            """|exclusive|subscribe""" +
            """|download|personal|official""" +
            """|verified|premium|instant""" +
            """|visitor|special|changed""" +
            """|updated|jamaat|majlis|durood""" +
            """|circle|unique|latest|secure""" +
            """|active|coupon|salam|guest""" +
            """|fresh|start|zikr|team|open""" +
            """|scan|live|new|app|tap|vip|qr""" +
            """|sign[-]?in|get[-_]started""" +
            """|invite[-_]me|join[-_]team""" +
            """|join(?:us|me)""" +
            // Round 59 Area B F3: link / url /
            // token / key / id / go / in /
            // portal / door / shortcut / short
            // / redirect / forward / goto /
            // add / addme / add-me / letmein /
            // come / come-in / getin / get-in
            // / inside / enter-now / signupnow
            // / register-now / become /
            // member-now / golden / super /
            // best / top / first / prime /
            // elite / royal / shared / common
            // / general / regular / standard /
            // basic / gift / reward / bonus /
            // prize / offer / deal / promotion
            // / discount / free / click /
            // press / begin / launch / follow
            // / follow-me / get / getlink /
            // get-link / getcode / shortlink /
            // short-link / mehfil / sangat /
            // family / friends rode the same
            // route whole, host and bare.
            // Long forms ride before the
            // prefixes they start with;
            // about / home / page / site /
            // help / info routes, a bare
            // lowercase token and a FAKE123
            // tail still stay.
            """|promotion|discount|shortcut""" +
            """|credentials|credential""" +
            """|session|address|handle""" +
            """|number""" +
            """|redirect|letmein|shortlink""" +
            """|register[-_]now|member[-_]now""" +
            """|enter[-_]now|follow[-_]me""" +
            """|get[-_]link|short[-_]link""" +
            """|come[-_]in|get[-_]in""" +
            """|add[-_]me|signupnow|inside""" +
            """|portal|forward|shared|common""" +
            """|general|regular|standard""" +
            """|golden|reward|prize|offer""" +
            """|family|friends|mehfil|sangat""" +
            """|links|token|super|elite""" +
            """|royal|basic|bonus|click""" +
            """|press|begin|launch|follow""" +
            """|getlink|getcode|become""" +
            """|link|urls|door|short|goto""" +
            """|addme|come|getin|best|free""" +
            """|deal|gift|prime|first""" +
            """|url|key|add|get|top""" +
            """|id|go|in|""" +
            INVITE_JOIN_BASE +
            """(?:[-_](?:group|us)|now""" +
            """|[-_]now)?|g|i|r)"""

    private val INVITE_ROUTE_EXT =
        """(?:\.[a-z][a-z0-9]*)?"""

    private val INVITE_JOIN_SEGMENT =
        INVITE_ROUTE_BASE + INVITE_ROUTE_EXT +
            """(?:(?:;|%3b)[^/\s?#\\]*)?"""

    // Round 55 Area B F5/F6: the code
    // param name is also c / kod
    // (join?c=, join?kod=), its letters
    // take the homoglyph forms above,
    // and the value may open with an
    // encoded equals (join?code=%3d
    // FAKE12). A non-code value and a
    // FAKE123 tail still stay.
    private val INVITE_CODE_PARAM =
        """(?:(?:c|%63|%43|С|с)""" +
            """(?:o|%6f|%4f|ο|Ο|о|О)""" +
            """(?:d|%64|%44)""" +
            """(?:e|%65|%45|е|Е|ε|Ε)""" +
            """|(?:k|%6b|%4b)""" +
            """(?:o|%6f|%4f|ο|Ο|о|О)""" +
            """(?:d|%64|%44)""" +
            // Round 56 Area B F3: the code
            // param name is also token /
            // key / id / group / ref /
            // access / pin (join?token=
            // on a host rode whole; the
            // bare join?key= only fell to
            // the label matrix by luck).
            // The equals must follow the
            // name whole, so identity /
            // tokens / grouping / reference
            // / accessory params and a
            // non-code / FAKE123 value
            // still stay.
            // Round 57 Area B: the param
            // name is also pass / password /
            // secret / credential(s) /
            // voucher / ticket / member /
            // user / channel / room / chat /
            // gate / entry / activation /
            // auth / session / sid / t / k /
            // v / g / i / r / joining /
            // membership / register /
            // signup / welcome / connect /
            // share / community / magic /
            // private / hidden / direct /
            // deep / security / registration
            // / enrolment / invite — the
            // bare join?invite=fake12 rode
            // whole, lowercase and all.
            // Long names ride before the
            // single letters they start
            // with; a paramx= name, a
            // non-code value and a FAKE123
            // value still stay.
            """|credentials|credential""" +
            """|password|pass|secret""" +
            """|voucher|ticket|member|user""" +
            """|channel|room|chat|gate""" +
            """|entry|activation|auth""" +
            """|session|sid|joining""" +
            """|membership|register|signup""" +
            """|welcome|connect|share""" +
            """|community|magic|private""" +
            """|hidden|direct|deep""" +
            """|security|registration""" +
            """|enrolment|invite|token|key""" +
            """|id|group|ref|access|pin""" +
            // Round 58 Area B F3: the param
            // name is also every route word
            // above (vip / guest / visitor /
            // exclusive / personal / unique
            // / special / official / new /
            // fresh / latest / updated /
            // changed / coupon / qr / scan /
            // tap / open / start / download
            // / app / circle / team /
            // majlis / jamaat / durood /
            // zikr / salam / signin /
            // sign-in / joinus / joinme /
            // join-team / invite-me /
            // get-started / subscribe /
            // premium / instant / secure /
            // verified / active / live),
            // promo / gift / reward / bonus
            // / halqa / dawat / login /
            // onboarding / redeem / claim /
            // verify / confirm / enrol /
            // enroll / admission / referral
            // / refer, the plurals members /
            // groups / rooms / chats /
            // channels / communities /
            // gates / entries / joins /
            // invitations / registers /
            // signups / welcomes / connects
            // / shares / refs / memberships,
            // public / main / primary /
            // valid / working / ready, otp
            // (the host form rode whole) and
            // join itself (bare
            // join?join=fake12 rode whole).
            // The equals must follow the
            // name whole, so a paramx= name,
            // a non-code value and a
            // FAKE123 value still stay.
            """|exclusive|subscribe|download""" +
            """|personal|official|verified""" +
            """|premium|instant|visitor""" +
            """|special|changed|updated""" +
            """|invitations|memberships""" +
            """|communities|onboarding""" +
            """|admission|referral|channels""" +
            """|connects|registers|signups""" +
            """|welcomes|jamaat|majlis""" +
            """|durood|circle|unique|latest""" +
            """|secure|active|coupon|reward""" +
            """|public|primary|working""" +
            """|members|groups|rooms|chats""" +
            """|gates|entries|joins|shares""" +
            """|salam|guest|fresh|start""" +
            """|promo|bonus|halqa|dawat""" +
            """|login|redeem|claim|verify""" +
            """|confirm|enrol|enroll|refer""" +
            """|valid|ready|zikr|team|open""" +
            """|scan|live|gift|main|refs""" +
            """|join|new|app|tap|vip|qr|otp""" +
            """|sign[-_]?in|get[-_]started""" +
            """|invite[-_]me|join[-_]team""" +
            """|join(?:us|me)""" +
            // Round 59 Area B F3: the param
            // name is also link / url / go /
            // in / portal / shortcut /
            // redirect / add-me / get-in /
            // golden / best / free / click /
            // follow / get / mehfil / sangat
            // / family / friends, and every
            // *-link name (invite-link /
            // group-link / join-link /
            // magic-link / deep-link /
            // short-link / direct-link and
            // kin). The equals must follow
            // the name whole, so a paramx=
            // name, a non-code value and a
            // FAKE123 value still stay.
            """|shortcut|redirect|portal""" +
            """|golden|mehfil|sangat|family""" +
            """|friends|follow|click|link""" +
            """|best|free|url|get|go|in""" +
            """|add[-_]me|get[-_]in""" +
            """|[a-z][a-z0-9]*[-_]link""" +
            // Round 60 Area B F3: the param
            // name is also admin / owner /
            // account, and every *-token name
            // (auth-token / access-token /
            // session-token / login-token /
            // invite-token / group-token /
            // join-token / magic-token and
            // kin), host and bare. The equals
            // must follow the name whole, so
            // an auth-tokenx= / xtoken= name,
            // an about value and a FAKE123
            // value still stay.
            // Round 61 Area B F3: the param
            // name is also leader / chief /
            // boss / mod / staff / crew /
            // support / view / show /
            // activate / accept / unlock /
            // gold / elite / royal / star /
            // top / first / index / landing
            // / passcode / username / badge
            // / card / stamp / seal /
            // signature / permission /
            // grant / approval /
            // verification / confirmation /
            // enrollment / subscription /
            // participant / attendee /
            // subscriber / follower /
            // viewer / audience / player /
            // customer / client / partner /
            // sponsor / donor / patron /
            // founder / creator / host /
            // speaker / organizer / manager
            // / director / president /
            // chairman / secretary /
            // treasurer / volunteer /
            // helper / quick / fast / easy /
            // simple / final / real /
            // actual / current / pro / plus
            // / extra / another / second /
            // other / alternate / reserve /
            // emergency / temporary / temp
            // / permanent / lifetime /
            // limited / unlimited /
            // restricted / protected /
            // locked / safe / trusted /
            // approved / authorized /
            // invitation / invitee /
            // profile / dashboard, host and
            // bare. The equals must follow
            // the name whole, so a paramx=
            // name, an about value and a
            // FAKE123 value still stay.
            // Round 62 Area B F3/F4: the
            // same commander..rani /
            // leaders..admins words and
            // license / licence /
            // certificate / diploma /
            // degree / visa / passport /
            // identity / permit ride as
            // the param name too, host
            // and bare. The equals must
            // follow the name whole, so
            // a paramx= name, an about
            // value and a FAKE123 value
            // still stay.
            // Round 63 Area B F1/F2/F3: the
            // Commanders .. Permits plurals, the
            // Heads .. Passphrases plurals and
            // Admiral .. Scholar ride here too,
            // under the same guards.
            // Round 64 Area B: Society ..
            // Tester (singular only, plurals
            // out of scope) ride as the param
            // name too, under the same
            // guards: a paramx= name, an
            // about value and a FAKE123
            // value still stay. Bare strip /
            // extract unchanged.
            """|association|foundation|committee""" +
            """|madrasah|movement|anjuman|council""" +
            """|khanqah|madrasa|maulana|mission""" +
            """|muazzin|muezzin|murshid|network""" +
            """|society|allama|astana|buzurg""" +
            """|darbar|dargah|khadim|khatib""" +
            """|khwaja|masjid|molana|mosque""" +
            """|shaykh|sheikh|tester|ameer|forum""" +
            """|hafiz|jamia|mazar|mufti|nazim""" +
            """|trust|union|ustad|amir|baba|club""" +
            """|haji|imam|qari|syed|wali|pir""" +
            """|confirmations|subscriptions|verifications""" +
            """|certificates|contributors|coordinators""" +
            """|participants|benefactors|enrollments""" +
            """|lieutenants|passphrases|permissions""" +
            """|proprietors|secretaries|subscribers""" +
            """|supervisors|ambassador|chancellor|commanders""" +
            """|constables|custodians|identities|inspectors""" +
            """|organizers|presidents|princesses|publishers""" +
            """|signatures|treasurers|approvals|attendees""" +
            """|audiences|beginners|champions|conveners""" +
            """|customers|directors|guardians|landlords""" +
            """|newcomers|passcodes|passports|passwords""" +
            """|principal|professor|sergeants|usernames""" +
            """|chairmen|colonels|corporal|creators|diplomas""" +
            """|emperors|founders|governor|justices|keycards""" +
            """|licences|licenses|managers|marshals|minister""" +
            """|officers|partners|regulars|speakers|sponsors""" +
            """|starters|trustees|admiral|authors|bearers""" +
            """|clients|degrees|editors|headmen|helpers""" +
            """|holders|keepers|legends|patrons|permits""" +
            """|players|princes|scholar|senator|student""" +
            """|sultans|teacher|viewers|wardens|winners""" +
            """|badges|doctor|donors|elders|grants|heroes""" +
            """|judges|majors|nawabs|queens|stamps|cards""" +
            """|crews|heads|hosts|kings|mayor|rajas|ranis""" +
            """|seals|users|visas|dean|mods""" +
            """|certificate|lieutenant|moderators|proprietor""" +
            """|volunteers|commander|constable|custodian""" +
            """|followers|inspector|captains|convener""" +
            """|guardian|identity|landlord|passport""" +
            """|princess|sergeant|colonel|diploma""" +
            """|emperor|headman|justice|leaders""" +
            """|licence|license|marshal|officer""" +
            """|trustee|admins|bearer|bosses""" +
            """|chiefs|degree|holder|keeper""" +
            """|owners|permit|sultan|warden""" +
            """|elder|judge|major|nawab""" +
            """|queen|raja|rani|visa""" +
            """|confirmation|subscription""" +
            """|verification|participant|authorized""" +
            """|enrollment|invitation|permission""" +
            """|restricted|subscriber|alternate""" +
            """|dashboard|emergency|organizer""" +
            """|permanent|president|protected""" +
            """|secretary|signature|temporary""" +
            """|treasurer|unlimited|volunteer""" +
            """|activate|approval|approved|attendee""" +
            """|audience|chairman|customer|director""" +
            """|follower|lifetime|passcode|username""" +
            """|another|creator|current|founder""" +
            """|invitee|landing|limited|manager""" +
            """|partner|profile|reserve|speaker""" +
            """|sponsor|support|trusted|accept""" +
            """|actual|client|helper|leader|locked""" +
            """|patron|player|second|simple|unlock""" +
            """|viewer|badge|chief|donor|elite""" +
            """|extra|final|first|grant|index|other""" +
            """|quick|royal|staff|stamp|boss|card""" +
            """|crew|easy|fast|gold|host|plus|real""" +
            """|safe|seal|show|star|temp|view|mod""" +
            """|pro|top""" +
            """|admin|owner|account""" +
            """|[a-z][a-z0-9]*[-_]token""" +
            // Round 61 Area B F4: every
            // *-key / *-pass / *-id / *-url /
            // *-route / *-path / *-page name
            // (auth-key / access-pass /
            // session-id / login-url /
            // invite-route / group-path /
            // join-page / magic-key /
            // secret-pass / private-id /
            // public-url / member-route /
            // admin-path / owner-page /
            // guest-key / vip-pass and kin),
            // host and bare, like *-link and
            // *-token before them. The
            // equals must follow the name
            // whole, so an auth-keyx= /
            // xkey= / monkey= name, an about
            // value and a FAKE123 value
            // still stay.
            """|[a-z][a-z0-9]*[-_]""" +
            """(?:key|pass|id|url|route""" +
            """|path|page)""" +
            """|t|k|v|g|i|r""" +
            """|(?:c|%63|%43|С|с))""" +
            """(?:=|%3d)(?:=|%3d)*"""

    // Round 51 Area B F1: a dot segment also
    // rides percent-encoded — WHATWG URL
    // parsing treats %2e, .%2e, %2e. and
    // %2e%2e (any case) as the single/double-
    // dot segments "." / "..", so
    // "evil.com/join/%2e/FAKE12" tapped in
    // WhatsApp lands on evil.com/join/FAKE12
    // while the literal-only segment let it
    // (and the query / onecrore forms) ride
    // the share name whole. One shared dot
    // segment: one or two dots, each literal
    // or %2e, wherever a literal dot segment
    // rides the route (before join, between
    // join and code, before the ?code= mark).
    // Three dots ("...", "%2e%2e%2e") are an
    // ordinary segment browsers do NOT
    // normalize away, so the URL route does
    // not take them as a dot segment — the
    // segment must end at a slash or the
    // query mark. A double-encoded dot
    // ("%252e") is not a dot either, and a
    // unicode dot (。) never is.
    // Round 52 Area B F2: the dot segment
    // also carries a matrix param —
    // "join/%2e;/FAKE12", "join/%2e;param/
    // FAKE12", "join/%2e%3b/FAKE12" — which
    // matrix-stripping servers drop before
    // routing, landing on the working fake.
    // The matrix value ends at the next
    // route separator or query mark.
    private val INVITE_DOT_SEGMENT =
        """(?:\.|%2e){1,2}""" +
            """(?:(?:;|%3b)[^/\s?#\\]*)?"""

    // Round 52 Area B F2: a route separator
    // rides percent-encoded too —
    // "evil.com/join%2fFAKE12",
    // "evil.com%2fjoin%2fFAKE12",
    // "join%5cFAKE12" — wherever the literal
    // "/" or "\" rides the route (before
    // join, between join and code, around a
    // dot segment, after the host). The
    // query mark likewise takes its %3f
    // (and fragment %23) form:
    // "join%3fcode=FAKE12". Double-encoded
    // forms ("%252f") match none of these
    // and stay, as do non-join URLs.
    private val INVITE_ROUTE_SEP =
        """(?:/|\\|%2f|%5c)"""

    private val INVITE_QUERY_MARK =
        """(?:[?#]|%3f|%23)"""

    // Round 54 Area B F4: an EMPTY segment
    // carrying only a matrix param rides
    // the route too — "join/;param/FAKE12",
    // "join/%3bparam/FAKE12" — the segment
    // is no dot segment, so the slash-dot
    // run refused it and the fake rode
    // whole; matrix-stripping servers drop
    // the empty segment and land on the
    // working fake. It rides wherever a
    // dot segment rides (before join,
    // between join and code, before the
    // query mark) under the same guards:
    // "join/;param/about" and a FAKE123
    // tail are no code shape and stay.
    private val INVITE_EMPTY_SEGMENT =
        """(?:;|%3b)[^/\s?#\\]*"""

    private val INVITE_ROUTE_SEGMENT =
        """(?:""" + INVITE_DOT_SEGMENT +
            """|""" + INVITE_EMPTY_SEGMENT +
            """)"""

    private val INVITE_SLASH_DOT =
        INVITE_ROUTE_SEP + """+(?:""" +
            INVITE_ROUTE_SEGMENT +
            INVITE_ROUTE_SEP + """+)*"""

    private val INVITE_QUERY_SLASH =
        """(?:""" + INVITE_ROUTE_SEP +
            """+(?:""" + INVITE_ROUTE_SEGMENT +
            INVITE_ROUTE_SEP + """+)*(?:""" +
            INVITE_ROUTE_SEGMENT +
            """|\.*)?)?"""

    private val INVITE_JOIN_LABEL_PREFIX =
        """(?:(?<![a-z0-9])join""" +
            """(?:[^a-z0-9]*\bis\b)?\s*:?\s*)?"""

    // Round 55 Area B F6: an encoded
    // separator rides between query /
    // matrix params too — join?param
    // %26code= (host and bare),
    // join%3bparam%3bcode= and
    // join;param%3bcode= all rode
    // whole because only a literal
    // & / ; separated the params.
    // One shared param separator, and
    // one shared query-code tail.
    private val INVITE_PARAM_SEP =
        """(?:&|;|%26|%3b)"""

    private val INVITE_QUERY_CODE_TAIL =
        INVITE_QUERY_SLASH +
            INVITE_QUERY_MARK +
            """(?:\S*?""" + INVITE_PARAM_SEP +
            """)?""" + INVITE_CODE_PARAM +
            INVITE_URL_CODE_TOKEN +
            """(?:\S*)?"""

    // Round 54 Area B F4: the matrix code
    // route — join, a ; / %3b matrix mark,
    // then the code param itself (other
    // matrix params may ride before it),
    // no slash or query mark between.
    // Round 55 Area B F6: the mark also
    // rides after a slash on an empty
    // segment (join/%3bcode=) and as an
    // encoded ampersand with no query
    // mark at all (join%26code=); other
    // params before the code param take
    // the encoded separator above.
    private val INVITE_MATRIX_CODE_TAIL =
        """(?:(?:""" + INVITE_SLASH_DOT +
            """)?""" +
            """(?:;|%3b|&|%26)""" +
            """(?:[^/\s?#\\]*?""" +
            INVITE_PARAM_SEP + """)?""" +
            INVITE_CODE_PARAM +
            INVITE_URL_CODE_TOKEN +
            """(?:\S*)?)"""

    private val INVITE_URL_ROUTE_PATH =
        INVITE_SLASH_DOT + INVITE_JOIN_SEGMENT +
            INVITE_SLASH_DOT + INVITE_URL_CODE_TOKEN +
            """(?:\S*)?"""

    private val INVITE_URL_ROUTE_QUERY =
        INVITE_SLASH_DOT + INVITE_JOIN_SEGMENT +
            INVITE_QUERY_CODE_TAIL

    private val INVITE_URL_ROUTE_MATRIX =
        INVITE_SLASH_DOT + INVITE_ROUTE_BASE +
            INVITE_ROUTE_EXT +
            INVITE_MATRIX_CODE_TAIL

    // Round 52 Area B F2: the bare join route
    // with no host ("join%5cFAKE12",
    // "join%3fcode=FAKE12", "join/%2e;/FAKE12")
    // — the label pattern caught the literal
    // "join/FAKE12" / "join?code=FAKE12"
    // forms, but an encoded separator broke
    // its token shape. Same guards as the
    // label: the path form takes exactly an
    // [A-Z0-9]{6} token ("join/fake12" stays),
    // the query form any-case like
    // "join?code=fake12" always stripped,
    // and a glued word ("joinery%2fFAKE12",
    // "ajoin%2fFAKE12") is no route.
    private val INVITE_BARE_JOIN_ROUTE =
        """(?<![a-z0-9])""" + INVITE_ROUTE_BASE +
            INVITE_ROUTE_EXT +
            """(?:(?:;|%3b)[^/\s?#\\]*)?""" +
            """(?:""" + INVITE_SLASH_DOT +
            INVITE_UPPER_URL_CODE_TOKEN +
            """(?:\S*)?""" +
            """|""" + INVITE_QUERY_CODE_TAIL +
            """)""" +
            """|(?<![a-z0-9])""" +
            INVITE_ROUTE_BASE + INVITE_ROUTE_EXT +
            INVITE_MATRIX_CODE_TAIL

    // Round 50 Area B F2: a bare host takes a
    // trailing dot ("evil.com./join/FAKE12")
    // and a path prefix before the join route
    // ("evil.com/foo/join/FAKE12"), like the
    // scheme form always did; a non-join path
    // ("example.com/about?code=FAKE12") stays.
    private val INVITE_URL_IN_NAME = Regex(
        """(?i)""" + INVITE_JOIN_LABEL_PREFIX +
            """(?:https?://|onecrore://)?""" +
            """(?:[a-z0-9-]+\.)*""" +
            """gen-lang-client-0318050933\.firebaseapp\.com\.?""" +
            """(?:""" + INVITE_ROUTE_SEP +
            """\S*)?""" +
            """|""" + INVITE_JOIN_LABEL_PREFIX +
            """(?:https?://|onecrore://)\S*?""" +
            """(?:""" +
            INVITE_URL_ROUTE_PATH +
            """|""" + INVITE_URL_ROUTE_QUERY +
            """|""" + INVITE_URL_ROUTE_MATRIX +
            """|(?<=onecrore://)""" +
            INVITE_JOIN_SEGMENT + INVITE_SLASH_DOT +
            INVITE_URL_CODE_TOKEN + """(?:\S*)?""" +
            """|(?<=onecrore://)""" +
            INVITE_JOIN_SEGMENT +
            INVITE_QUERY_CODE_TAIL +
            """|(?<=onecrore://)""" +
            INVITE_ROUTE_BASE + INVITE_ROUTE_EXT +
            INVITE_MATRIX_CODE_TAIL +
            """)""" +
            // Round 55 Area B F5: the route
            // word rides as a subdomain —
            // join.evil.com/FAKE12 — with
            // the token straight after the
            // host. about.evil.com/FAKE12,
            // join.evil.com/about and a
            // FAKE123 tail all stay.
            """|""" + INVITE_JOIN_LABEL_PREFIX +
            """(?:https?://)?""" +
            // Round 56 Area B F3: invite /
            // joining / membership / access
            // ride as the subdomain too
            // (invite.evil.com/FAKE12);
            // about.evil.com, a non-code
            // tail and FAKE123 still stay.
            // Round 57 Area B: chat / room /
            // gate / entry / register /
            // signup / welcome / connect /
            // share / ref / g / i / r /
            // community / channel / magic /
            // private / hidden / direct /
            // deep / security / activation /
            // registration / enrolment /
            // member / referral / redeem /
            // claim / verify / onboarding /
            // login / admission / voucher /
            // ticket / pass / secret ride
            // as the subdomain too, under
            // the same guards.
            // Round 60 Area B F4: auth /
            // account / profile / address /
            // handle / come / credential /
            // session / my / the / quick /
            // fast / easy / simple / safe /
            // trusted / approved / authorized /
            // limited / unlimited / protected /
            // locked / backup / emergency /
            // temporary / lifetime / final /
            // real / actual / current / extra /
            // plus / pro / alternate / reserve /
            // restricted ride as the subdomain
            // too, under the same guards:
            // about / home / page / site /
            // help / info subdomains, a
            // non-code tail and FAKE123 stay.
            """(?:authorized|restricted""" +
            """|unlimited|temporary""" +
            """|emergency|credential""" +
            """|protected|alternate""" +
            """|approved|lifetime|trusted""" +
            """|limited|reserve|account""" +
            """|profile|address|session""" +
            """|current|handle|backup""" +
            """|locked|simple|actual|final""" +
            """|extra|quick|come|auth|safe""" +
            """|fast|easy|real|plus|the|pro""" +
            """|my|registration|activation""" +
            """|enrolment|onboarding""" +
            """|community|referral""" +
            """|admission|invitation""" +
            """|invite|joining|membership""" +
            """|access|welcome|connect""" +
            """|channel|signup|register""" +
            """|secret|ticket|voucher""" +
            """|member|redeem|claim|verify""" +
            """|login|share|chat|room|gate""" +
            """|entry|magic|private|hidden""" +
            """|direct|deep|security|pass""" +
            """|ref|group|enter""" +
            // Round 58 Area B F3: every
            // route / param word rides as
            // the subdomain too (vip /
            // guest / visitor / exclusive /
            // personal / unique / special /
            // official / new / fresh /
            // latest / updated / changed /
            // coupon / qr / scan / tap /
            // open / start / download /
            // app / circle / team / majlis
            // / jamaat / durood / zikr /
            // salam / signin / sign-in /
            // joinus / joinme / join-team /
            // invite-me / get-started /
            // subscribe / premium /
            // instant / secure / verified /
            // active / live, confirm /
            // enrol / enroll, the plurals,
            // promo / gift / reward / bonus
            // / halqa / dawat / refer,
            // public / main / primary /
            // valid / working / ready, and
            // code / kod / pin / otp /
            // token / key / id), under the
            // same guards: about.evil.com,
            // a non-code tail and FAKE123
            // still stay.
            """|exclusive|subscribe|download""" +
            """|personal|official|verified""" +
            """|premium|instant|visitor""" +
            """|special|changed|updated""" +
            """|invitations|memberships""" +
            """|communities|channels""" +
            """|connects|registers|signups""" +
            """|welcomes|jamaat|majlis""" +
            """|durood|circle|unique|latest""" +
            """|secure|active|coupon|reward""" +
            """|public|primary|working""" +
            """|members|groups|rooms|chats""" +
            """|gates|entries|joins|shares""" +
            """|salam|guest|fresh|start""" +
            """|promo|bonus|halqa|dawat""" +
            """|confirm|enrol|enroll|refer""" +
            """|valid|ready|zikr|team|open""" +
            """|scan|live|gift|main|refs""" +
            """|code|token|new|app|tap|vip""" +
            """|qr|otp|kod|pin|key|id""" +
            // Round 59 Area B F3: link / url /
            // go / in / portal / shortcut /
            // forward / goto / add / add-me /
            // come-in / get-in / inside /
            // joinnow / golden / best / top /
            // first / prime / elite / royal /
            // shared / common / general /
            // standard / basic / prize / deal
            // / free / click / press / begin
            // / launch / follow / get /
            // get-link / mehfil / sangat /
            // family / friends and every
            // *-link label ride as the
            // subdomain too, under the same
            // guards: about / home / page /
            // site / help / info subdomains,
            // a non-code tail and FAKE123
            // still stay.
            """|shortcut|forward|joinnow""" +
            """|portal|inside|shared|common""" +
            """|general|standard|golden""" +
            """|family|friends|mehfil|sangat""" +
            """|follow|launch|elite|royal""" +
            """|basic|prize|click|press""" +
            """|begin|link|come[-_]in""" +
            """|get[-_]in|add[-_]me""" +
            """|best|free|deal|prime""" +
            """|first|url|goto|add|get""" +
            """|top|go|in""" +
            """|[a-z][a-z0-9]*-link""" +
            """|sign[-]?in|get[-_]started""" +
            """|invite[-_]me|join[-_]team""" +
            // Round 61 Area B F5: chief /
            // boss / mod / staff / crew /
            // support / view / show / web /
            // activate / accept / unlock /
            // gold / index / internal / one
            // / single / double / full /
            // complete / total / ultimate /
            // supreme / perfect / true /
            // genuine / original /
            // authentic / certified /
            // registered / enrolled / listed
            // / known / famous / hot / cool
            // / www2 / m / mobile / wap /
            // touch / lite / micro / beta /
            // alpha / test / demo / trial /
            // preview / dev / prod / cdn /
            // static / assets / media /
            // files / install / update /
            // upgrade / v1 / v2 ride as the
            // subdomain too, under the same
            // guards: about / home / page /
            // site / help / info subdomains,
            // a non-code tail and FAKE123
            // still stay.
            // Round 62 Area B F3/F4: the
            // same commander..rani /
            // leaders..admins words and
            // license / licence /
            // certificate / diploma /
            // degree / visa / passport /
            // identity / permit ride as
            // the subdomain too, under
            // the same guards: about /
            // home / page / site / help /
            // info subdomains, a
            // non-code tail and FAKE123
            // still stay.
            // Round 63 Area B F1/F2/F3: the
            // Commanders .. Permits plurals, the
            // Heads .. Passphrases plurals and
            // Admiral .. Scholar ride here too,
            // under the same guards.
            // Round 64 Area B: Society ..
            // Tester (singular only, plurals
            // out of scope) ride as the
            // subdomain too, under the same
            // guards: about / home / page /
            // site / help / info subdomains,
            // a non-code tail and FAKE123
            // stay. Bare strip / extract
            // unchanged.
            """|association|foundation|committee""" +
            """|madrasah|movement|anjuman|council""" +
            """|khanqah|madrasa|maulana|mission""" +
            """|muazzin|muezzin|murshid|network""" +
            """|society|allama|astana|buzurg""" +
            """|darbar|dargah|khadim|khatib""" +
            """|khwaja|masjid|molana|mosque""" +
            """|shaykh|sheikh|tester|ameer|forum""" +
            """|hafiz|jamia|mazar|mufti|nazim""" +
            """|trust|union|ustad|amir|baba|club""" +
            """|haji|imam|qari|syed|wali|pir""" +
            """|confirmations|subscriptions|verifications""" +
            """|certificates|contributors|coordinators""" +
            """|participants|benefactors|enrollments""" +
            """|lieutenants|passphrases|permissions""" +
            """|proprietors|secretaries|subscribers""" +
            """|supervisors|ambassador|chancellor|commanders""" +
            """|constables|custodians|identities|inspectors""" +
            """|organizers|presidents|princesses|publishers""" +
            """|signatures|treasurers|approvals|attendees""" +
            """|audiences|beginners|champions|conveners""" +
            """|customers|directors|guardians|landlords""" +
            """|newcomers|passcodes|passports|passwords""" +
            """|principal|professor|sergeants|usernames""" +
            """|chairmen|colonels|corporal|creators|diplomas""" +
            """|emperors|founders|governor|justices|keycards""" +
            """|licences|licenses|managers|marshals|minister""" +
            """|officers|partners|regulars|speakers|sponsors""" +
            """|starters|trustees|admiral|authors|bearers""" +
            """|clients|degrees|editors|headmen|helpers""" +
            """|holders|keepers|legends|patrons|permits""" +
            """|players|princes|scholar|senator|student""" +
            """|sultans|teacher|viewers|wardens|winners""" +
            """|badges|doctor|donors|elders|grants|heroes""" +
            """|judges|majors|nawabs|queens|stamps|cards""" +
            """|crews|heads|hosts|kings|mayor|rajas|ranis""" +
            """|seals|users|visas|dean|mods""" +
            """|certificate|lieutenant|moderators|proprietor""" +
            """|volunteers|commander|constable|custodian""" +
            """|followers|inspector|captains|convener""" +
            """|guardian|identity|landlord|passport""" +
            """|princess|sergeant|colonel|diploma""" +
            """|emperor|headman|justice|leaders""" +
            """|licence|license|marshal|officer""" +
            """|trustee|admins|bearer|bosses""" +
            """|chiefs|degree|holder|keeper""" +
            """|owners|permit|sultan|warden""" +
            """|elder|judge|major|nawab""" +
            """|queen|raja|rani|visa""" +
            """|registered|authentic|certified""" +
            """|activate|complete|enrolled|internal""" +
            """|original|ultimate|genuine|install""" +
            """|perfect|preview|support|supreme""" +
            """|upgrade|accept|assets|double|famous""" +
            """|listed|mobile|single|static|unlock""" +
            """|update|alpha|chief|files|index""" +
            """|known|media|micro|staff|total|touch""" +
            """|trial|beta|boss|cool|crew|demo|full""" +
            """|gold|lite|prod|show|test|true|view""" +
            """|www2|cdn|dev|hot|mod|one|wap|web|v1""" +
            """|v2|m""" +
            """|join(?:us|me)|""" +
            INVITE_JOIN_BASE +
            """|g|i|r)""" +
            """\.[a-z0-9-]+\.[a-z]{2,}\.?""" +
            """(?::\d+)?""" +
            """(?:""" + INVITE_SLASH_DOT +
            INVITE_URL_CODE_TOKEN +
            """(?:\S*)?""" +
            """|""" + INVITE_QUERY_CODE_TAIL +
            """|""" + INVITE_MATRIX_CODE_TAIL +
            """)""" +
            """|""" + INVITE_JOIN_LABEL_PREFIX +
            """\S+\.[a-z]{2,}\.?(?::\d+)?""" +
            """(?:""" + INVITE_ROUTE_SEP +
            """\S*?)?""" +
            """(?:""" +
            INVITE_URL_ROUTE_PATH +
            """|""" + INVITE_URL_ROUTE_QUERY +
            """|""" + INVITE_URL_ROUTE_MATRIX +
            """)""" +
            """|""" + INVITE_BARE_JOIN_ROUTE
    )

    // Round 46 Area B F4: an "Invite Code" label
    // carrying a code-shaped token (colon optional,
    // fullwidth colon too), or a bare "Code:" label
    // with one. A label with no code-shaped token
    // ("Invite Code Study Circle") is a legit name
    // and stays.
    // Round 47 Area B F1: a hyphen-split code
    // ("Invite Code: FAKE-12") read as a plain
    // word and stayed visible above the real code
    // line. The label now also takes a token of
    // exactly six alphanumerics split by one
    // hyphen (any split point), never a longer
    // hyphenated word ("Invite Code: well-known"
    // is no code shape and stays).
    // Round 48 Area B F1: the split knew only the
    // hyphen — "Invite Code: FAKE_12" / "FAKE.12"
    // / "FAKE/12" / "FAKE–12" (en dash) and the
    // bare "Code: FAKE_12" stayed visible, and
    // normalize strips the punctuation back to
    // FAKE12 for whoever types it. The label
    // split now takes any one separator of
    // - _ . / – — − between exactly six
    // alphanumerics (any split point), never a
    // longer separated word ("well-known",
    // "well.known", "my_group" stay): the split
    // form may not run into more alphanumerics
    // or another separator segment, while a
    // trailing sentence mark still strips.
    // Round 49 Area B F1: the label token is the
    // shared INVITE_LABEL_CODE_TOKEN above (any
    // non-alphanumeric run between exactly six
    // alphanumerics). The label delimiters
    // likewise take any non-alphanumeric run
    // around invite/join + code(s)
    // ("Invite.Code = FAKE12"); a bare code(s)
    // keeps a tight colon or a spaced
    // punctuation delimiter ("Code = FAKE12")
    // so a query "?code=FAKE12", a word like
    // "decode:", and a legit "Durood Code
    // Circle" all stay.
    // Round 50 Area B F1: the bare code(s)
    // delimiter is now any non-alphanumeric
    // run carrying at least one punctuation
    // mark — tight "Code=FAKE12" / "Code|FAKE12"
    // / "Code-FAKE12" / "Code, FAKE12" /
    // "Code/FAKE12" / "Code:: FAKE12" and
    // "Codes=FAKE12" survived before. A
    // space-only delimiter still stays ("Durood
    // Code Circle"), a tight "=" glued to a
    // query/fragment/path mark stays a param,
    // not a label ("?code=FAKE12", "&code=",
    // "#code=", ";code=", "/code="), and
    // "decode:" stays (the code word may not
    // be glued to a letter). Natural forms
    // strip too: optional "is" after
    // invite/join + code(s) and after a bare
    // code(s) ("Invite code is FAKE12",
    // "Code is FAKE12", "Code: is FAKE12"),
    // and a bare invite/join/code + exactly
    // [A-Z0-9]{6} token ("Invite FAKE12",
    // "Join: FAKE12") — legit "Join Durood
    // Group" is no code shape and stays.
    // Round 51 Area B F2: the label table was
    // English only, so an Urdu label rode the
    // share name whole ("کوڈ: FAKE12",
    // "دعوت کوڈ FAKE12") above the real code
    // line. Urdu labels (کوڈ, دعوت کوڈ and
    // the natural انوائٹ/جوائن کوڈ, دعوت کا
    // کوڈ, دعوتِ کوڈ forms) now take the
    // SAME guard as the English bare code:
    // a punctuation delimiter or tight "="
    // (param-guarded) + label token, a
    // ہے / یہ ہے / is / نمبر bridge + label
    // token, or space-only + exactly
    // [A-Z0-9]{6}. A label with no code
    // token ("کوڈ سرکل", "دعوت کوڈ سرکل"),
    // a space-only lowercase token, a glued
    // longer word ("کوڈنگ", "بارکوڈ") and a
    // "?کوڈ=" param all stay, exactly as
    // their English twins do. The Arabic
    // كود (and کود / كوڈ spellings, دعوة
    // كود, كود الدعوة) is included under
    // that same guard — label + exact code
    // token only, so no legit Arabic name
    // with كود but no code token is touched.
    // Delimiters exclude letters/digits in
    // ANY script (\p{L}/\p{N}), never the
    // English [^a-z0-9] run, which would
    // swallow the Urdu words after the label.
    // Round 52 Area B F1: this table is
    // matched on the FOLDED view (see
    // foldInviteLabelChar), so it is written
    // in folded spellings only — کود covers
    // کوڈ / كود / کوډ / ڪوڊ and every
    // airaab / tatweel / ZWNJ disguise of
    // them, دعوہ covers دعوة, and fullwidth
    // Ｃｏｄｅ / ZWSP-split code read as the
    // English code above. The table itself
    // also grows past کوڈ: Roman kod (Kod:,
    // Invite kod, Join kod:, Dawat kod,
    // Group kod), passcode / pass code and
    // PIN, the izafat and phrase forms
    // کوڈِ دعوت / کوڈ برائے دعوت /
    // كود الانضمام / رمز الدعوة /
    // رمز الانضمام, and the Indic spellings
    // कोड / ਕੋਡ / কোড / કોડ / କୋଡ /
    // కోడ్ / ಕೋಡ್ / കോഡ് / கோட் — all
    // under the SAME guard as the English
    // bare code (punctuation delimiter or
    // param-guarded tight "=", a ہے / hai /
    // is / نمبر / number bridge, or
    // space-only + exactly [A-Z0-9]{6}), so
    // a label with no code token ("PIN
    // Circle", "Kod Circle", "کوڈ سرکل"),
    // a space-only lowercase token, a glued
    // longer word ("کوڈنگ", "بارکوڈ") and
    // a "?label=" param all stay. A PIN /
    // kod word WITH a code-shaped token is
    // the fake-label class and strips.
    // OWNER-DECISION PENDING (Round 53):
    // that fold-collision is kept as-is —
    // "PIN 123456" and "Kod 2026AB" strip
    // like any label + code-shaped token
    // until the owner decides otherwise;
    // do not special-case them here.
    // Round 53 Area B F2: the glued-ال
    // forms الكود / الرمز (الْكُود with
    // airaab folds to the same), bare رمز,
    // رمز الدخول / كود الدخول, شفرة
    // الدعوة, Persian کد / کد دعوت /
    // کد‌دعوت (ZWNJ drops in the fold, so
    // the phrase takes a zero separator),
    // کوڈِ شمولیت, کوڈ برائے شمولیت,
    // کوڈ براے دعوت (برائے / براے both
    // in the table, ۓ folds to ے) and
    // رمز دعوت / رمزِ دعوت survived.
    // F3: OTP, Passkey, Group ID, Join
    // key, Code for joining, Invite code
    // for group, Turkish davet kodu,
    // Malay kod jemputan, Sinhala කෝඩ්
    // and Thai โค้ด likewise (the nukta
    // क़ोड folds to कोड above; the
    // Kod ye hai / Indic-number / Pashto
    // دی / Sindhi آهي bridges ride the
    // bridge branch below).
    // F4: a Roman izafat qualifier ate the
    // token — "kod-e-dawat: FAKE12" matched
    // kod + "-" + the token e-dawat (e +
    // dawat is exactly six units) and left
    // the real FAKE12 standing; code-e-
    // dawat and invite-kod-e-dawat the
    // same. The -e- qualifier phrase is
    // now judged WHOLE as the label before
    // the token (first alternative below,
    // and the English code branches refuse
    // a -e- qualifier so they cannot eat
    // it first), so the real fake after it
    // strips too. (Round 54 F1 widened
    // the separator/word forms below; an
    // uppercase split token "E-FAKE1" is
    // still never a qualifier.)
    // All of it under the SAME guard as
    // before: no code token, a space-only
    // lowercase token, a glued longer word
    // and a "?label=" param all stay.
    // Round 53 Area B F4: the -e- izafat
    // qualifier tail, shared by the label
    // phrase below and by the English code
    // branches' refusal lookahead, so both
    // judge the qualifier whole the same way.
    // Round 54 Area B F1: the tail knew
    // only a listed noun or a lowercase
    // word of 5+ between single [-_./|]
    // separators, so a short qualifier
    // (kod-e-noor / -nabi / -ali, code-e-
    // deen), a titlecase one (kod-e-Madina,
    // invite-kod-e-Noor, kod-e-Islam), a
    // second short tail (kod-e-dawat-e-
    // noor), a digit tail (kod-e-dawat2)
    // and a separator RUN (kod--e--dawat,
    // kod-e--dawat, kod__e__dawat, kod–e–
    // dawat, kod:e:dawat) all survived or
    // had the qualifier eaten as the token
    // with the real fake left standing —
    // and a legit "kod-e-Islam circle" was
    // stripped to "circle" the same way.
    // ROOT: the qualifier is ANY word form
    // (lowercase or titlecase, any length
    // from two, an optional digit tail, or
    // a listed noun in any case) between
    // separator RUNS of any punctuation,
    // judged whole as the label phrase
    // before the token; a legit qualifier
    // name with no code token after it
    // stays byte-identical. An uppercase /
    // digit split token ("Code: E-FAKE1")
    // is still no word form and strips as
    // the token it always was.
    // Round 55 Area B F1: the qualifier
    // word form list was still a list —
    // kod-e-a / -313 / -2026 / -X1 /
    // -AB / -NOOR / -MADINA / -nOor /
    // -al-noor / -dar-ul-uloom /
    // -jamia-tul-madina / -noor-e /
    // -noor's / -noor123abc survived or
    // was eaten as the token, and a
    // legit kod-e-2noor circle was
    // stripped to circle the same way.
    // ROOT: the qualifier is ANY
    // alphanumeric compound (single
    // letter, digits, upper, mixed, or
    // hyphen / apostrophe compounds),
    // possessive so it is judged WHOLE
    // and never backtracks into the
    // token (jamia-tul-madina circle
    // stays whole). The refusal below
    // is context-judged so a split
    // token (Code: E-FAKE1) still
    // strips as the token it is: it
    // refuses only when a real token /
    // bridge / legit word follows the
    // qualifier, or a tight qualifier
    // with a non-token chunk ends the
    // name / takes a titlecase word.
    private val INVITE_E_QUALIFIER_CHUNK =
        """[\p{L}\p{N}]++""" +
            """(?:[-'\u2019_][\p{L}\p{N}]++)*+"""

    private val INVITE_E_QUALIFIER_TAIL =
        """(?:\s*[^\s\p{L}\p{N}]+\s*|\s+)e""" +
            """(?:\s*[^\s\p{L}\p{N}]+\s*|\s+)""" +
            INVITE_E_QUALIFIER_CHUNK +
            """(?![\p{L}\p{N}])"""

    private val INVITE_E_QUALIFIER_NONTOKEN_TAIL =
        """(?:\s*[^\s\p{L}\p{N}]+\s*|\s+)e""" +
            """(?:\s*[^\s\p{L}\p{N}]+\s*|\s+)""" +
            """(?!(?-i:[A-Z0-9]{5})""" +
            """(?![\p{L}\p{N}-'\u2019_]))""" +
            INVITE_E_QUALIFIER_CHUNK +
            """(?![\p{L}\p{N}])"""

    private val INVITE_E_QUALIFIER_TIGHT_NONTOKEN_TAIL =
        """[^\s\p{L}\p{N}]+e""" +
            """[^\s\p{L}\p{N}]+""" +
            """(?!(?-i:[A-Z0-9]{5})""" +
            """(?![\p{L}\p{N}-'\u2019_]))""" +
            INVITE_E_QUALIFIER_CHUNK +
            """(?![\p{L}\p{N}])"""

    private val INVITE_E_QUALIFIER_REFUSAL =
        """(?:""" + INVITE_E_QUALIFIER_TAIL +
            """(?=(?:\s*[^\s\p{L}\p{N}=]""" +
            """[^\p{L}\p{N}]*|\s+=""" +
            """[^\p{L}\p{N}]*)""" +
            INVITE_LABEL_CODE_TOKEN +
            """|\s+""" + INVITE_UPPER_CODE_TOKEN +
            """|\s+(?:ye|yeh|hai|is|below""" +
            """|neeche|raha|likho|daalo|dalo""" +
            // Round 57 Area B: the new
            // bridge heads judge an -e-
            // qualifier whole too.
            """|enter|mil|number|no|diya""" +
            """|bhej|hazir|upar|note|copy""" +
            """|check|dekh|parh|paste|use""" +
            """|istemal|likh|daal|as""" +
            """|follows|provided|given""" +
            """|mentioned|written|above""" +
            // Round 58 Area B: the new
            // bridge heads judge an -e-
            // qualifier whole too.
            """|attached|shared|sent""" +
            """|enclosed|ready|for|share""" +
            """|forward|send|save|wala""" +
            """|yahi|yehi|sirf|bas|lagana""" +
            """|likhna|daalna|jayega""" +
            // Round 59 Area B: the new
            // bridge heads judge an -e-
            // qualifier whole too.
            """|this|here|type|padh|yaad""" +
            """|rakh|le|lagaa|dena|gayi|gya""" +
            """|sab|aap|tayyar|ban|aa|bata""" +
            """|sun|suno|dekho|isko|click""" +
            """|tap|press|open|kholo|khol""" +
            """|join|shamil|ajao|chalo""" +
            // Round 60 Area B: the new
            // bridge heads judge an -e-
            // qualifier whole too.
            """|lo|pakro|utha|laga|yahan""" +
            """|idhar|karna|lena|de""" +
            // Round 61 Area B: the new
            // bridge heads judge an -e-
            // qualifier whole too.
            """|samne|saath|ho|kar|ban""" +
            """|aao|jaldi|der|miss|chorna""" +
            """|bhoolna|dhyaan|parho""" +
            """|samjho|bharo|try|azmao""" +
            """|shuru|member|hissa|pakad""" +
            """|tham|sambhal|dekhna|sunna""" +
            """|parhna""" +
            // Round 62 Area B: the new
            // bridge heads judge an -e-
            // qualifier whole too.
            """|group|hamare|invite""" +
            """|link|button|chalo)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """(?:[a-z]+[^\p{L}\p{N}]+)*""" +
            INVITE_LABEL_CODE_TOKEN + """)""" +
            """|""" +
            INVITE_E_QUALIFIER_NONTOKEN_TAIL +
            """(?=\s+(?:(?-i:[a-z0-9])""" +
            """[\p{L}\p{N}]*""" +
            """|[^\x00-\x7F]))""" +
            """|""" +
            INVITE_E_QUALIFIER_TIGHT_NONTOKEN_TAIL +
            """(?=\s+(?-i:[A-Z][a-z]+)""" +
            """(?![\p{L}\p{N}])""" +
            """|\s*(?:[^\p{L}\p{N}\s]\s*)?$))"""

    // Round 55 Area B F6: a spaced /
    // dotted label word — C O D E:,
    // c.o.d.e: (and the Roman K O D) —
    // reads as the plain code / kod
    // label wherever that noun rides.
    private val INVITE_CODE_WORD =
        """c[^\p{L}\p{N}]*o[^\p{L}\p{N}]*""" +
            """d[^\p{L}\p{N}]*e"""

    private val INVITE_KOD_WORD =
        """k[^\p{L}\p{N}]*o[^\p{L}\p{N}]*d"""

    // Round 54 Area B F2/F3: code-first
    // qualifier phrases (Code/Kod group,
    // Code dawat, Kod for group, Code /
    // Invite code of group, PIN/OTP group),
    // Arabic كود/رمز المجموعة, كود الجروب,
    // شفرة الانضمام, الشفرة, كلمة السر,
    // رمز المرور, رابط الدعوة/الانضمام,
    // معرف/رقم المجموعة, رمز الدخول
    // للمجموعة, Urdu/Persian انوائٹ/جوائن/
    // دعوت لنک, پاس ورڈ, گروپ آئی ڈی,
    // کد گروه/عضویت, رمز عبور, کد ورود,
    // شناسه گروه, and Access/Entry/Secret
    // key, Invite/Join/Group/Access token,
    // Password/Group password/Passphrase/
    // Pass phrase, Invite/Join/Group link,
    // Invite/Joining ID, katılım/grup kodu,
    // kode undangan, kod kumpulan all rode
    // the share name whole. They join the
    // same table in folded spellings under
    // the SAME guard as every label before
    // them: no code token, a space-only
    // lowercase token, a glued longer word
    // and a "?label=" param all stay.
    // Round 55 Area B F2/F4: the label
    // table was a list of combos, so
    // the neighbouring matrix rode
    // whole — Joining/Invitation/
    // Membership link/key/token/ID,
    // Member ID, Share/Referral link,
    // Dawat key/link/token, Entry
    // token/link, Secret token, Access
    // link, Auth token, Invite/Group/
    // Entry/Access pass, Invite/Join/
    // Group URL, plurals links/keys/
    // IDs, glued Invitelink/JoinLink/
    // InviteLink/GroupToken/AccessKey/
    // InviteID/groupId, Invite I.D.,
    // Code/Kod groups, Code for a
    // group, PIN for group, OTP of
    // group; and كلمة المرور/الدخول,
    // رمز سري, الكود السري, رابط
    // المجموعة/الجروب/القروب, كود/رمز
    // القروب, كود المجموعات/مجموعتنا,
    // شفرة المجموعة/الدخول, معرف/رقم
    // الجروب, كود/رمز العضوية, گروپ/
    // جوائننگ لنک, انوائٹ کا لنک,
    // شمولیت لنک, لینک دعوت/گروه,
    // رمز گروه, گذرواژه, davet
    // bağlantısı, grup şifresi, giriş/
    // üyelik kodu, tautan undangan,
    // kode grup, kata laluan/sandi,
    // pautan jemputan, पासवर्ड,
    // आमंत्रण लिंक, পাসওয়ার্ড, গ্রুপ
    // লিংক, ਪਾਸਵਰਡ. ROOT: one prefix
    // x noun matrix (glued or spaced,
    // plural nouns, I.D.) and the
    // Arabic/Urdu/Persian/Turkish/
    // Malay/Indic phrases in folded
    // spellings, all under the SAME
    // guard: no code token, a
    // space-only lowercase token, a
    // glued longer word and a
    // "?label=" param all stay.
    private val INVITE_FOLDED_CODE_LABEL =
        """(?:(?:(?:invite|join|group|dawat)""" +
            """[^\p{L}\p{N}]*""" +
            """(?:kod|code|pin|otp""" +
            """|pass[^\p{L}\p{N}]*code""" +
            """|pass[^\p{L}\p{N}]*key""" +
            """|password)?""" +
            """|(?:kod|code|pin|otp""" +
            """|pass[^\p{L}\p{N}]*code""" +
            """|pass[^\p{L}\p{N}]*key""" +
            """|password)s?)""" +
            INVITE_E_QUALIFIER_TAIL +
            """(?:""" + INVITE_E_QUALIFIER_TAIL +
            """)*""" +
            // Round 56 Area B F1: Codes for
            // group (the plural rode whole —
            // this branch knew code only),
            // Code for joining the group
            // (the tail stopped at joining
            // and the token ate thegro),
            // Link for joining and Join us
            // link. Same guard as every
            // label: no token / space-only
            // lowercase / glued word stay.
            // Round 61 Area B F7: Bengali
            // গ্রুপ লিঙ্ক, Marathi गट लिंक,
            // Nepali समूह लिङ्क, Burmese
            // အုပ်စုလင့်ခ်, Khmer តំណក្រុម,
            // Greek Σύνδεσμος ομάδας (folded
            // Σύvδeσμoς oμάδaς), Hebrew
            // קישור קבוצה, Amharic የቡድን
            // አገናኝ, Georgian ჯგუფის ბმული
            // (folded jgupis bmuli),
            // Armenian խմբի հղում (folded
            // xmbi hղowm), Azerbaijani qrup
            // linki, Kazakh топ сілтемесі
            // (folded тoп ciлтeмeci), Uzbek
            // guruh havolasi, Romanian link
            // de grup / cod de invitație
            // (folded invitatie), Spanish
            // Código de grupo (folded codigo
            // de grupo), Indonesian Link
            // undangan grup, Tagalog Link ng
            // grupo, Thai ลิงก์คำเชิญ /
            // รหัสคำเชิญ, Korean 그룹 초대,
            // Japanese グループ招待, Chinese
            // 群邀请 / 邀請連結 / 群組連結
            // and Urdu گروپ کوڈ (folded گروپ
            // کود) rode whole under the same
            // guard as every label. They
            // ride before the prefix matrix
            // and the bare nouns so a shorter
            // label cannot eat the phrase
            // ("Link de grup: FAKE12" — the
            // bare link token degrup left
            // FAKE12 standing). Vietnamese
            // Mã nhóm already rides the
            // (link|ma) (moi|nhom) branch
            // below in folded spelling;
            // regression twin in the tests.
            """|গ্রুপ[^\p{L}\p{N}]+লিঙ্ক""" +
            """|गट[^\p{L}\p{N}]+लिंक""" +
            """|समूह[^\p{L}\p{N}]+लिङ्क""" +
            """|အုပ်စု[^\p{L}\p{N}]*လင့်ခ်""" +
            """|តំណ[^\p{L}\p{N}]*ក្រុម""" +
            """|(?:Σ|σ)ύvδeσμoς[^\p{L}\p{N}]+oμάδaς""" +
            """|קישור[^\p{L}\p{N}]+קבוצה""" +
            """|የቡድን[^\p{L}\p{N}]+አገናኝ""" +
            """|jgupis[^\p{L}\p{N}]+bmuli""" +
            """|xmbi[^\p{L}\p{N}]+hղowm""" +
            """|qrup[^\p{L}\p{N}]+linki""" +
            """|тoп[^\p{L}\p{N}]+ciлтeмeci""" +
            """|guruh[^\p{L}\p{N}]+havolasi""" +
            """|link[^\p{L}\p{N}]+de[^\p{L}\p{N}]+grup""" +
            """|cod[^\p{L}\p{N}]+de[^\p{L}\p{N}]+invitatie""" +
            """|codigo[^\p{L}\p{N}]+de[^\p{L}\p{N}]+grupo""" +
            """|link[^\p{L}\p{N}]+undangan[^\p{L}\p{N}]+grup""" +
            """|link[^\p{L}\p{N}]+ng[^\p{L}\p{N}]+grupo""" +
            """|ลิงก์[^\p{L}\p{N}]*คำเชิญ""" +
            """|รหัส[^\p{L}\p{N}]*คำเชิญ""" +
            """|그룹[^\p{L}\p{N}]*초대""" +
            """|(?:グ|ク)ルー(?:プ|フ)[^\p{L}\p{N}]*招待""" +
            """|群邀请""" +
            """|邀請連結""" +
            """|群組連結""" +
            """|گروپ[^\p{L}\p{N}]+کود""" +
            // Round 62 Area B F6:
            // Vietnamese Liên kết nhóm
            // (folded lien ket nhom),
            // Hindi समूह आमंत्रण and
            // Bengali দল লিঙ্ক rode whole
            // under the same guard as
            // every label. رابط
            // المجموعة, Код группы,
            // Ссылка группы, Grup
            // bağlantısı, دعوت کوڈ, رمز
            // الدعوة, رمز المجموعة and
            // Mã mời already ride the
            // branches below in folded
            // spelling; regression twins
            // in the tests (the titlecase
            // Код fold twin Koд is added
            // to the Russian branch
            // below).
            """|lien[^\p{L}\p{N}]+ket[^\p{L}\p{N}]+nhom""" +
            """|समूह[^\p{L}\p{N}]+आमंत्रण""" +
            """|দল[^\p{L}\p{N}]+লিঙ্ক""" +
            """|(?:invite[^\p{L}\p{N}]+)?""" +
            """(?:codes?|kod|pin|otp)""" +
            """[^\p{L}\p{N}]+(?:for|of)""" +
            """[^\p{L}\p{N}]+""" +
            """(?:(?:a|an|the)[^\p{L}\p{N}]+)?""" +
            """(?:joining(?:[^\p{L}\p{N}]+""" +
            """(?:the[^\p{L}\p{N}]+)?group)?""" +
            """|group|dawat)""" +
            """|link[^\p{L}\p{N}]+for""" +
            """[^\p{L}\p{N}]+joining""" +
            """(?:[^\p{L}\p{N}]+""" +
            """(?:the[^\p{L}\p{N}]+)?group)?""" +
            """|join[^\p{L}\p{N}]+us""" +
            """[^\p{L}\p{N}]+link""" +
            // Round 57 Area B: Join now /
            // Join here / Click here rode
            // whole (an optional link tail
            // rides with them). Same guard:
            // no token, a space-only
            // lowercase token and a glued
            // longer word (nowhere /
            // hereabouts) stay.
            // A slash + lowercase tail straight
            // after the phrase is the bare route
            // form ("join_now/fake12" stays, like
            // "join/fake12") — without the guard
            // the phrase label read "/" as its
            // separator and the lowercase route
            // tail as the token. An uppercase
            // tail is a code shape and still
            // strips ("Join now/FAKE12").
            """|join[^\p{L}\p{N}]+""" +
            """(?:now|here)""" +
            """(?![/\\](?-i:[a-z][a-z0-9]{5})""" +
            """(?![a-z0-9]))""" +
            """(?:[^\p{L}\p{N}]+link)?""" +
            """|click[^\p{L}\p{N}]+here""" +
            """(?:[^\p{L}\p{N}]+link)?""" +
            // Round 58 Area B F1: Tap here /
            // Tap to join / Click link /
            // Press here / Use this link /
            // Your link rode whole. Same
            // guard: no token, a space-only
            // lowercase token and a glued
            // longer word stay.
            """|tap[^\p{L}\p{N}]+""" +
            """(?:here|to[^\p{L}\p{N}]+join)""" +
            """(?:[^\p{L}\p{N}]+link)?""" +
            """|click[^\p{L}\p{N}]+link""" +
            """|press[^\p{L}\p{N}]+here""" +
            """(?:[^\p{L}\p{N}]+link)?""" +
            """|use[^\p{L}\p{N}]+this""" +
            """[^\p{L}\p{N}]+link""" +
            """|your[^\p{L}\p{N}]+link""" +
            """|(?:codes?|kod|pin|otp)""" +
            """[^\p{L}\p{N}]+(?:groups?|dawat)""" +
            """(?:[^\p{L}\p{N}]+code)?""" +
            // Round 57 Area B: the Turkish
            // phrases are written in FOLDED
            // spelling now — the fold strips
            // ğ/ş/ü to g/s/u, so the old
            // bağlantısı / şifresi / giriş /
            // üyelik literals never matched
            // the folded view and davet
            // bağlantısı / grup şifresi /
            // grup bağlantısı rode whole.
            // The ASCII-typed twins
            // (baglantisi / sifresi / giris
            // / uyelik) ride the same branch.
            """|(?:davet|grup""" +
            """|kat(?:ı|i)l(?:ı|i)m""" +
            """|giris|uyelik)""" +
            """[^\p{L}\p{N}]+""" +
            """(?:kodu|linki""" +
            """|baglant(?:ı|i)s(?:ı|i)""" +
            """|sifresi)""" +
            """|(?:kod|kode)[^\p{L}\p{N}]+""" +
            // Round 56 Area B F5: kode /
            // kod akses, pautan / tautan
            // kumpulan, tautan grup.
            """(?:jemputan|kumpulan|akses""" +
            """|undangan|grup)""" +
            """|(?:tautan|pautan)""" +
            """[^\p{L}\p{N}]+""" +
            """(?:undangan|jemputan""" +
            """|kumpulan|grup)""" +
            """|kata[^\p{L}\p{N}]+""" +
            """(?:laluan|sandi)""" +
            // Round 56 Area B F1: the matrix
            // was still a list of combos —
            // Invite/Group secret (secret
            // rode as a prefix, never a
            // noun), Access/Join/Invite/
            // Entry credential(s), Magic/
            // Private/Direct/Deep/
            // Registration/Hidden link,
            // Activation/Security key, Gate
            // pass, Room/Chat/Community/
            // Channel/Enrolment link all
            // rode whole. ROOT: the new
            // prefixes and the secret /
            // credential nouns join the one
            // prefix x noun matrix. The
            // earlier invite/join/group
            // alternative cannot eat them:
            // its optional noun plus -e-
            // qualifier tail fails on
            // secret/credential and the
            // matrix is reached on
            // backtrack (Secret link itself
            // already stripped this way).
            // Same guard: no token, a
            // space-only lowercase token, a
            // glued longer word (linkage /
            // secretary) and a ?label=
            // param all stay.
            // Round 57 Area B: Guest /
            // Visitor / VIP / Exclusive /
            // Personal / Unique / One-time /
            // Special / Official / New /
            // Fresh / Latest / Updated /
            // Changed / Welcome / Connect
            // link rode whole, and voucher /
            // ticket were no noun (Invite /
            // Access / Group voucher, Entry
            // / Join ticket). The prefixes
            // and the voucher / ticket
            // nouns join the one matrix.
            // Same guard: no token, a
            // space-only lowercase token, a
            // glued longer word and a
            // ?label= param all stay.
            """|(?:joining|invitation""" +
            """|membership|referral|invite""" +
            """|member|access|secret|share""" +
            """|entry|group|dawat|join|auth""" +
            """|registration|enrolment""" +
            """|enrollment|community|channel""" +
            """|activation|security|private""" +
            """|direct|hidden|magic|deep""" +
            """|gate|room|chat|guest|visitor""" +
            """|vip|exclusive|personal""" +
            """|unique|special|official""" +
            """|new|fresh|latest|updated""" +
            """|changed|welcome|connect""" +
            // Round 63 Area B F1/F3: the Commanders
            // .. Permits plurals and Admiral ..
            // Scholar join the prefix x noun matrix
            // too (Commanders link, Admiral link),
            // under the same guard as every label.
            """|certificates|lieutenants|proprietors""" +
            """|ambassador|chancellor|commanders|constables""" +
            """|custodians|identities|inspectors|princesses""" +
            """|conveners|guardians|landlords|passports""" +
            """|principal|professor|sergeants|colonels""" +
            """|corporal|diplomas|emperors|governor|justices""" +
            """|licences|licenses|marshals|minister|officers""" +
            """|trustees|admiral|bearers|degrees|headmen""" +
            """|holders|keepers|permits|scholar|senator""" +
            """|student|sultans|teacher|wardens|doctor|elders""" +
            """|judges|majors|nawabs|queens|mayor|rajas|ranis""" +
            """|visas|dean""" +
            // Round 62 Area B F4: license
            // / licence / certificate /
            // diploma / degree / visa /
            // passport / identity /
            // permit join the prefix x
            // noun matrix too (License
            // link, Permit link), under
            // the same guard as every
            // label.
            """|license|licence|certificate""" +
            """|diploma|degree|visa|passport""" +
            """|identity|permit""" +
            // Round 58 Area B F1: Instant /
            // Quick / Fast / Easy / Simple /
            // Open / Public / Main /
            // Primary / Final / Real /
            // Actual / Valid / Active /
            // Live / Current / Working /
            // Ready / Premium / Pro / Plus /
            // Extra / Another / Second /
            // Other / Alternate /
            // Alternative / Backup /
            // Reserve / Emergency /
            // Temporary / Temp / Permanent
            // / Lifetime / Free / Limited /
            // Unlimited / Restricted /
            // Protected / Locked / Secure /
            // Safe / Trusted / Verified /
            // Approved / Authorized / Team
            // / Family / Friends / Circle /
            // Halqa / Majlis / Jamaat /
            // Mehfil / Sangat / Durood /
            // Zikr / Salam link rode whole,
            // and coupon / number / no /
            // entry / access / membership /
            // joining / QR / scan / invite
            // were no noun (Invite coupon,
            // Group number, Invite no,
            // Join entry, Invite access,
            // Group membership, Join QR,
            // Invite scan, Invite invite,
            // Group invite). The prefixes
            // and nouns join the one matrix.
            // Same guard: no token, a
            // space-only lowercase token, a
            // glued longer word and a
            // ?label= param all stay.
            """|alternative|alternate""" +
            """|unlimited|restricted""" +
            """|authorized|temporary""" +
            """|emergency|permanent""" +
            """|protected|lifetime|approved""" +
            """|verified|instant|primary""" +
            """|current|working|premium""" +
            """|another|trusted|limited""" +
            """|reserve|simple""" +
            """|public|actual|active|second""" +
            """|backup|locked|secure|quick""" +
            """|final|valid|ready|extra""" +
            """|other|open|main|real|live""" +
            """|plus|free|safe|fast|easy""" +
            """|temp|pro""" +
            // Round 59 Area B F1: Golden /
            // Super / Mega / Ultra / Best /
            // Top / First / Royal / Diamond /
            // Elite / Prime / Grand / Shared /
            // Common / General / Regular /
            // Standard / Basic / Short /
            // Shortcut / Rapid / Swift /
            // Express / Urgent / Original /
            // Genuine / Ultimate / Bonus /
            // Gift / Reward / Prize / Offer /
            // Deal / Promo link rode whole.
            // The prefixes join the one
            // matrix under the same guard: no
            // token, a space-only lowercase
            // token, a glued longer word and
            // a ?label= param all stay.
            """|shortcut""" +
            """|original|ultimate|diamond""" +
            """|regular|standard|express""" +
            """|genuine|general|shared""" +
            """|common|golden|urgent|reward""" +
            """|super|mega|ultra|royal""" +
            """|elite|prime|grand|basic""" +
            """|short|rapid|swift|bonus""" +
            """|prize|offer|best|first""" +
            """|gift|deal|promo|top""" +
            """|one[^\p{L}\p{N}]*time)""" +
            """[^\p{L}\p{N}]*""" +
            """(?:pass[^\p{L}\p{N}]*code""" +
            """|pass[^\p{L}\p{N}]*key""" +
            // Plurals ride the matrix too: bare
            // "passwords:" stripped but "Invite
            // passwords: FAKE12" left Invite
            // standing as the share name.
            """|passwords?""" +
            """|pass[^\p{L}\p{N}]*phrases?""" +
            """|credentials?|secrets?""" +
            """|vouchers?|tickets?|coupons?""" +
            """|numbers?|memberships?""" +
            """|entries|entry|access""" +
            """|joining|invites?|scan|qr|no""" +
            """|links?|tokens?|keys?|urls?""" +
            """|pass(?:es)?|ids?""" +
            """|i\.d\.(?![\p{L}\p{N}])""" +
            """|i\.d(?![\p{L}\p{N}.])""" +
            """|""" + INVITE_CODE_WORD + """s?""" +
            """|""" + INVITE_KOD_WORD + """s?""" +
            """|pins?|otps?)""" +
            """(?:[^\p{L}\p{N}]+code)?""" +
            // Round 58 Area B F1: the
            // community words (Team /
            // Family / Friends / Circle /
            // Halqa / Majlis / Jamaat /
            // Mehfil / Sangat / Durood /
            // Zikr / Salam) ride with the
            // link noun only — in the full
            // matrix "Halqa Code: FAKE12"
            // ate the legit name word
            // Halqa with the label.
            """|(?:team|family|friends""" +
            """|circle|halqa|majlis|jamaat""" +
            """|mehfil|sangat|durood|zikr""" +
            """|salam)[^\p{L}\p{N}]*links?""" +
            // Round 59 Area B F1: the bare
            // nouns rode whole — Link / Links
            // / URL / Token / Key / Secret /
            // Pass / Voucher / Ticket / Coupon
            // / Number / ID / Entry / Access /
            // Membership / Joining / Group /
            // Scan / QR / Credential / Auth /
            // Session / Gate / Room / Chat /
            // Channel / Community / Welcome /
            // Connect / Share / Referral /
            // Registration / Activation /
            // Security / Magic / Portal / Door
            // / Shortcut / Redirect / Address /
            // Handle / App / Download / Open /
            // Tap / Click / Press / Enter /
            // Start / Go / Come and the
            // phrases Add me / Let me in /
            // Join us, each with a code token
            // ("Link: FAKE12"). Same guard as
            // every label: no token, a
            // space-only lowercase token, a
            // glued longer word (linkage /
            // grouping) and a ?label= param
            // all stay.
            """|add[^\p{L}\p{N}]+me""" +
            """|let[^\p{L}\p{N}]+me""" +
            """[^\p{L}\p{N}]+in""" +
            // Slash guard as on join now/here
            // above: "join-us/fake12" is the bare
            // route form and stays; an uppercase
            // tail still strips.
            """|join[^\p{L}\p{N}]+us""" +
            """(?![/\\](?-i:[a-z][a-z0-9]{5})""" +
            """(?![a-z0-9]))""" +
            """(?:[^\p{L}\p{N}]+link)?""" +
            """|aa[^\p{L}\p{N}]+jao|ajao""" +
            """|shamil[^\p{L}\p{N}]+ho""" +
            """[^\p{L}\p{N}]+jao""" +
            // Round 60 Area B F5: the bare
            // phrase Hazir ho gaya with a
            // token alone rides whole, like
            // Aa jao / Shamil ho jao above.
            // Same guard: no token and a
            // space-only lowercase token stay.
            """|hazir[^\p{L}\p{N}]+ho""" +
            """[^\p{L}\p{N}]+gaya""" +
            // A bare noun glued behind a
            // hyphen / underscore ("?invite-
            // link=", "?auth-token=",
            // "groups_join_button") is a
            // param / identifier, not a label,
            // and a slash after it is the
            // bare route form ("join/fake12",
            // "group/fake12", "link/fake12"
            // stay; the route table judges
            // "link/FAKE12"). Known hyphen
            // phrases (invite-link, magic-
            // link, auth-token) still strip
            // through the matrix above.
            // Round 60 Area B F1: the bare
            // Member(s) / Admin / Owner / VIP /
            // Guest / Premium / Free / Official /
            // Private / Hidden / Direct /
            // Instant / Quick / Fast / Easy /
            // Simple / Public / Main / Primary /
            // Final / Real / Actual / Valid /
            // Active / Live / Current / Working /
            // Ready / Pro / Plus / Extra /
            // Another / Second / Other /
            // Alternate / Backup / Reserve /
            // Emergency / Temporary / Temp /
            // Permanent / Lifetime / Limited /
            // Unlimited / Restricted / Protected /
            // Locked / Secure / Safe / Trusted /
            // Verified / Approved / Authorized /
            // Invitation / Invitee / Promo /
            // Login / Signup / Register /
            // Subscribe / Follow / Account /
            // Profile / Dashboard / Home rode
            // whole with a code token
            // ("Member: FAKE12", "Home FAKE12").
            // Same guard as every label: no
            // token ("Member Circle"), a
            // space-only lowercase token, a
            // glued longer word and a
            // ?member= param all stay. The
            // community words (Halqa / Team /
            // Family / Friends / Circle /
            // Majlis / Jamaat / Mehfil /
            // Sangat / Durood / Zikr / Salam)
            // and Tester stay owner-decision
            // separate — bare "Halqa: FAKE12"
            // is not stripped here.
            // Round 61 Area B F1: the bare
            // Leader / Chief / Boss / Head /
            // Captain / Moderator / Mod /
            // Staff / Crew / Support /
            // Helper / Volunteer /
            // Subscriber / Follower /
            // Viewer / Audience /
            // Participant / Attendee /
            // Player / User / Customer /
            // Client / Partner / Sponsor /
            // Donor / Patron / Benefactor /
            // Contributor / Organizer /
            // Coordinator / Manager /
            // Supervisor / Director /
            // President / Chairman /
            // Secretary / Treasurer /
            // Founder / Creator / Author /
            // Editor / Publisher / Host /
            // Speaker / Newcomer / Beginner
            // / Starter / Regular / Loyal /
            // Elite / Royal / Gold / Silver
            // / Diamond / Platinum / Bronze
            // / Star / Super / Mega / Ultra
            // / Prime / Max / King / Prince
            // / Hero / Legend / Champion /
            // Winner / Top / Best / First /
            // Closed / Sealed / Guarded /
            // Shielded / Encrypted / Coded /
            // Masked / Anonymous / Unknown /
            // Unlisted / Invisible / Silent
            // / Quiet / Inside / Inner /
            // Internal / External /
            // Individual / Solo / Single /
            // Double / Triple / Full /
            // Complete / Total / Whole /
            // Entire / Ultimate / Supreme /
            // Perfect / True / Genuine /
            // Original / Authentic /
            // Certified / Licensed /
            // Registered / Enrolled /
            // Listed / Known / Famous /
            // Popular / Trending / Hot /
            // Cool / Username / Signin /
            // Badge / Card / Keycard /
            // Stamp / Seal / Signature /
            // Permission / Grant / Approval
            // / Verification / Confirmation
            // / Enrollment / Subscription /
            // Leaders / Admins / Owners /
            // Guests / Visitors rode whole
            // with a code token ("Leader:
            // FAKE12", "Cool FAKE12"). Same
            // guard as every label: no
            // token ("Leader Circle"), a
            // space-only lowercase token, a
            // glued longer word and a
            // ?leader= param all stay. The
            // community words (Halqa / Team
            // / Family / Friends / Circle /
            // Majlis / Jamaat / Mehfil /
            // Sangat / Durood / Zikr /
            // Salam) and Tester stay
            // owner-decision separate —
            // bare "Halqa: FAKE12" is not
            // stripped here.
            // Round 62 Area B F1/F2/F4:
            // the plurals (Chiefs..
            // Passphrases), the titles
            // (Commander..Rani) and bare
            // Exclusive / Personal /
            // Unique / Special / New /
            // Fresh / Latest / Updated /
            // Changed / License / Licence
            // / Certificate / Diploma /
            // Degree / Visa / Passport /
            // Identity / Permit rode whole
            // with a code token. Same
            // guard as every label: no
            // token, a space-only
            // lowercase token, a glued
            // longer word and a
            // "?label=" param all stay.
            // Society / Imam and kin
            // community / religious words
            // stay owner-decision
            // separate — not added here.
            // Round 63 Area B F1/F3: the Commanders
            // .. Permits plurals and Admiral ..
            // Scholar rode whole with a code token.
            // Same guard as every label: no token, a
            // space-only lowercase token, a glued
            // longer word and a "?label=" param all
            // stay. Community / religious words stay
            // owner-decision separate.
            """|(?<![a-z0-9][-_])(?:certificates|lieutenants|proprietors""" +
            """|ambassador|chancellor|commanders|constables""" +
            """|custodians|identities|inspectors|princesses""" +
            """|conveners|guardians|landlords|passports""" +
            """|principal|professor|sergeants|colonels""" +
            """|corporal|diplomas|emperors|governor|justices""" +
            """|licences|licenses|marshals|minister|officers""" +
            """|trustees|admiral|bearers|degrees|headmen""" +
            """|holders|keepers|permits|scholar|senator""" +
            """|student|sultans|teacher|wardens|doctor|elders""" +
            """|judges|majors|nawabs|queens|mayor|rajas|ranis""" +
            """|visas|dean""" +
            """|confirmations|subscriptions|verifications""" +
            """|contributors|coordinators|participants|benefactors""" +
            """|certificate|enrollments|passphrases|permissions""" +
            """|secretaries|subscribers|supervisors|lieutenant""" +
            """|moderators|organizers|presidents|proprietor""" +
            """|publishers|signatures|treasurers|volunteers""" +
            """|approvals|attendees|audiences|beginners""" +
            """|champions|commander|constable|custodian""" +
            """|customers|directors|exclusive|followers""" +
            """|inspector|newcomers|passcodes|passwords""" +
            """|usernames|captains|chairmen|convener""" +
            """|creators|founders|guardian|identity""" +
            """|keycards|landlord|managers|partners""" +
            """|passport|personal|princess|regulars""" +
            """|sergeant|speakers|sponsors|starters""" +
            """|authors|changed|clients|colonel""" +
            """|diploma|editors|emperor|headman""" +
            """|helpers|justice|legends|licence""" +
            """|license|marshal|officer|patrons""" +
            """|players|princes|special|trustee""" +
            """|updated|viewers|winners|badges""" +
            """|bearer|bosses|chiefs|degree""" +
            """|donors|grants|heroes|holder""" +
            """|keeper|latest|permit|stamps""" +
            """|sultan|unique|warden|cards""" +
            """|crews|elder|fresh|heads""" +
            """|hosts|judge|kings|major""" +
            """|nawab|queen|seals|users""" +
            """|mods|raja|rani|visa""" +
            """|new""" +
            """|confirmation|subscription""" +
            """|verification|contributor""" +
            """|coordinator|participant|benefactor""" +
            """|enrollment|individual|permission""" +
            """|registered|subscriber|supervisor""" +
            """|anonymous|authentic|certified""" +
            """|encrypted|invisible|moderator""" +
            """|organizer|president|publisher""" +
            """|secretary|signature|treasurer""" +
            """|volunteer|approval|attendee""" +
            """|audience|beginner|chairman|champion""" +
            """|complete|customer|director|enrolled""" +
            """|external|follower|internal|licensed""" +
            """|newcomer|original|platinum|shielded""" +
            """|trending|ultimate|unlisted|username""" +
            """|visitors|captain|creator|diamond""" +
            """|founder|genuine|guarded|keycard""" +
            """|leaders|manager|partner|perfect""" +
            """|popular|regular|speaker|sponsor""" +
            """|starter|support|supreme|unknown""" +
            """|admins|author|bronze|client|closed""" +
            """|double|editor|entire|famous|guests""" +
            """|helper|inside|leader|legend|listed""" +
            """|masked|owners|patron|player|prince""" +
            """|sealed|signin|silent|silver|single""" +
            """|triple|viewer|winner|badge|chief""" +
            """|coded|donor|elite|first|grant|inner""" +
            """|known|loyal|prime|quiet|royal|staff""" +
            """|stamp|super|total|ultra|whole|best""" +
            """|boss|card|cool|crew|full|gold|head""" +
            """|hero|host|king|mega|seal|solo|star""" +
            """|true|user|hot|max|mod|top""" +
            """|invitation""" +
            """|invitee|authorized|restricted""" +
            """|unlimited|temporary|emergency""" +
            """|permanent|dashboard|subscribe""" +
            """|alternate|protected|lifetime""" +
            """|verified|approved|members""" +
            """|premium|official|private""" +
            """|instant|primary|current""" +
            """|working|another|trusted""" +
            """|limited|reserve|profile""" +
            """|account|member|admin|owner""" +
            """|guest|hidden|direct|public""" +
            """|actual|active|second|backup""" +
            """|locked|secure|simple|signup""" +
            """|register|follow|login|promo""" +
            """|quick""" +
            """|final|valid|ready|extra|other""" +
            """|home|main|real|live|plus|free""" +
            """|safe|fast|easy|temp|vip|pro""" +
            """|links?|urls?|tokens?""" +
            """|keys?|secrets?|pass(?:es)?""" +
            """|vouchers?|tickets?|coupons?""" +
            """|numbers?|ids?|entries|entry""" +
            """|access|memberships?|joining""" +
            """|group|scan|qr|credentials?""" +
            """|auth|session|gate|room|chat""" +
            """|channel|community|welcome""" +
            """|connect|share|referral""" +
            """|registration|activation""" +
            """|security|magic|portal|door""" +
            """|shortcut|redirect|address""" +
            """|handle|app|download|open""" +
            """|tap|click|press|enter|start""" +
            """|go|come|invite|join""" +
            // The I.D. dots belong to the label,
            // never to the label/token separator:
            // the old optional trailing dot left
            // "I.D. Circle" reading ". " as the
            // punctuation separator and Circle as
            // the token, defeating the space-only
            // guard "ID Circle" keeps. Same two
            // forms as the matrix noun above.
            """|i\.d\.(?![\p{L}\p{N}])""" +
            """|i\.d(?![\p{L}\p{N}.]))""" +
            """(?![/\\])""" +
            """|(?:group[^\p{L}\p{N}]+)?password""" +
            """|pass[^\p{L}\p{N}]*phrase""" +
            """|(?:invite|join|group|dawat""" +
            """|دعوت|انوائٹ|جوائن)""" +
            """[^\p{L}\p{N}]*""" +
            """(?:kod|code""" +
            """|pass[^\p{L}\p{N}]*code""" +
            """|(?:pass[^\p{L}\p{N}]*key|otp)""" +
            """(?:[^\p{L}\p{N}]+code)?""" +
            """|pin|کود)s?""" +
            """|دعوت[^\p{L}\p{N}]+کا""" +
            """[^\p{L}\p{N}]+کود""" +
            """|(?:ال)?کود[^\p{L}\p{N}]+""" +
            """(?:برائے|براے)""" +
            """[^\p{L}\p{N}]+(?:دعوت|شمولیت)""" +
            """|(?:برائے|براے)""" +
            """[^\p{L}\p{N}]+(?:دعوت|شمولیت)""" +
            """|(?:ال)?(?:کود|رمز)""" +
            """[^\p{L}\p{N}]+الدخول""" +
            """[^\p{L}\p{N}]+للمجموعہ""" +
            """|(?:ال)?(?:کود|رمز|شفرہ)""" +
            """[^\p{L}\p{N}]+""" +
            """(?:دعوت|شمولیت|الدعوہ""" +
            """|الانضمام|الدخول|المجموعہ""" +
            """|الجروب|القروب|المجموعات""" +
            """|مجموعتنا|العضویہ|المرور""" +
            """|عبور|سری|السری)""" +
            """|دعوہ[^\p{L}\p{N}]*کود""" +
            """|الشفرہ""" +
            """|(?:ال)?شفرہ[^\p{L}\p{N}]+دعوہ""" +
            """|کلمہ[^\p{L}\p{N}]+""" +
            """(?:السر|المرور|الدخول)""" +
            // Round 56 Area B F5: رابط
            // الدخول, معرف/رقم الدعوة
            // (folded الدعوہ), ممبرشپ لنک.
            """|رابط[^\p{L}\p{N}]+""" +
            """(?:الدعوہ|الانضمام|المجموعہ""" +
            """|الجروب|القروب|الدخول)""" +
            """|(?:معرف|رقم)[^\p{L}\p{N}]+""" +
            """(?:المجموعہ|الجروب|القروب""" +
            """|الدعوہ)""" +
            // Round 57 Area B: دعوتی لنک
            // joins the Urdu link phrases.
            """|(?:دعوتی|دعوت|انوائٹ|جوائن""" +
            """|گروپ|جوائننگ|شمولیت""" +
            """|ممبرشپ)""" +
            """[^\p{L}\p{N}]+لنک""" +
            // Round 58 Area B F5: Hindi
            // निमंत्रण लिंक, Punjabi ਸੱਦਾ
            // ਲਿੰਕ and Gujarati આમંત્રણ
            // લિંક join the Indic link
            // phrases under the same guard.
            """|निमंत्रण[^\p{L}\p{N}]+लिंक""" +
            """|ਸੱਦਾ[^\p{L}\p{N}]+ਲਿੰਕ""" +
            """|આમંત્રણ[^\p{L}\p{N}]+લિંક""" +
            """|(?:انوائٹ|جوائن|دعوت|گروپ)""" +
            """[^\p{L}\p{N}]+کا""" +
            """[^\p{L}\p{N}]+(?:لنک|کود)""" +
            """|پاس[^\p{L}\p{N}]*ورد""" +
            """|(?:گروپ|جوائننگ|انوائٹ)""" +
            """[^\p{L}\p{N}]+ائی""" +
            """[^\p{L}\p{N}]*دی""" +
            """|لینک[^\p{L}\p{N}]+""" +
            """(?:دعوت|گروہ)""" +
            """|شناسہ[^\p{L}\p{N}]+گروہ""" +
            """|(?:کد|رمز)[^\p{L}\p{N}]*""" +
            """(?:دعوت|گروہ|عضویت""" +
            """|ورود|عبور)""" +
            """|گذرواژہ""" +
            """|والکود|والرمز|الکود|الرمز""" +
            """|کود|رمز|کد""" +
            """|""" + INVITE_KOD_WORD +
            """|""" + INVITE_CODE_WORD + """s?""" +
            """|pass[^\p{L}\p{N}]*code""" +
            """|(?:pass[^\p{L}\p{N}]*key|otp)""" +
            """(?:[^\p{L}\p{N}]+code)?""" +
            """|pin""" +
            """|पासवर्ड""" +
            """|(?:आमंत्रण|ग्रुप)""" +
            """[^\p{L}\p{N}]+लिंक""" +
            """|পাসওয়ার্ড""" +
            """|(?:গ্রুপ|আমন্ত্রণ)""" +
            """[^\p{L}\p{N}]+লিংক""" +
            """|ਪਾਸਵਰਡ""" +
            """|कोड|ਕੋਡ|কোড|કોડ|କୋଡ""" +
            """|కోడ్|ಕೋಡ್|കോഡ്|கோட்""" +
            // Round 56 Area B F5: Tamil
            // குழு குறியீடு (group code).
            """|குழு[^\p{L}\p{N}]+குறியீடு""" +
            // Round 57 Area B: Tamil குழு
            // இணைப்பு / அழைப்பு குறியீடு,
            // Spanish código de invitación
            // and Portuguese código de
            // convite (folded codigo de
            // invitacion / convite — the
            // fold strips ó to o), French
            // code d'invitation, German
            // Einladungscode / Gruppencode,
            // Russian код приглашения /
            // код группы (folded koд
            // пpиглaшeния / гpuппы — the
            // homoglyph fold maps к/о/р/у/
            // а/е to k/o/p/u/a/e), Chinese
            // 邀请码 / 群码, Japanese
            // 招待コード and Korean 초대
            // 코드 all rode whole. Same
            // guard as every label.
            """|குழு[^\p{L}\p{N}]+இணைப்பு""" +
            """|அழைப்பு[^\p{L}\p{N}]+குறியீடு""" +
            // Round 58 Area B F5: Tamil
            // அழைப்பு இணைப்பு, Spanish
            // enlace de invitación / enlace
            // del grupo / código del grupo,
            // French lien d'invitation /
            // code du groupe, German
            // Einladungslink / Gruppenlink
            // / Zugangscode / Beitrittscode,
            // Portuguese link de convite /
            // código do grupo (all in
            // folded spelling — the fold
            // strips ó / ç / ã to o / c / a)
            // rode whole under the same
            // guard as every label.
            """|அழைப்பு[^\p{L}\p{N}]+இணைப்பு""" +
            """|enlace[^\p{L}\p{N}]+""" +
            """(?:de[^\p{L}\p{N}]+invitacion""" +
            """|del[^\p{L}\p{N}]+grupo)""" +
            """|codigo[^\p{L}\p{N}]+""" +
            """(?:de[^\p{L}\p{N}]+""" +
            """(?:invitacion|convite)""" +
            """|del[^\p{L}\p{N}]+grupo""" +
            """|do[^\p{L}\p{N}]+grupo)""" +
            """|link[^\p{L}\p{N}]+de""" +
            """[^\p{L}\p{N}]+convite""" +
            """|lien[^\p{L}\p{N}]+d""" +
            """[^\p{L}\p{N}]+invitation""" +
            """|code[^\p{L}\p{N}]+""" +
            """(?:d[^\p{L}\p{N}]+invitation""" +
            """|du[^\p{L}\p{N}]+groupe)""" +
            """|einladungs[^\p{L}\p{N}]*""" +
            """(?:code|link)""" +
            """|gruppen[^\p{L}\p{N}]*""" +
            """(?:code|link)""" +
            """|zugangs[^\p{L}\p{N}]*code""" +
            """|beitritts[^\p{L}\p{N}]*code""" +
            // Case twins ride explicitly:
            // (?i) folds ASCII only, so the
            // Cyrillic letters that survive
            // the fold need their upper /
            // title forms named.
            """|(?:koд|Koд|KOД)[^\p{L}\p{N}]+""" +
            """(?:пpиглaшeния|Пpиглaшeния""" +
            """|ПPИГЛAШEHИЯ|гpuппы|Гpuппы""" +
            """|ГPУППЫ)""" +
            """|邀请码|群码|招待コード""" +
            """|초대[^\p{L}\p{N}]*코드""" +
            // Round 58 Area B F5: Chinese
            // 邀请链接 / 群链接 / 入群码 /
            // 加群码, Japanese 招待リンク /
            // グループコード (and bare
            // コード — the halfwidth
            // ｺｰﾄﾞ folds to コート with
            // the dakuten dropped, so the
            // base-kana shapes ride too),
            // Korean 초대 링크 / 그룹 코드
            // and Thai รหัสเชิญ /
            // ลิงก์เชิญ / รหัสกลุ่ม rode
            // whole under the same guard.
            """|邀请链接|群链接|入群码|加群码""" +
            """|招待リンク""" +
            """|(?:グ|ク)ルー(?:プ|フ)""" +
            """コー(?:ド|ト)""" +
            """|コー(?:ド|ト)""" +
            """|초대[^\p{L}\p{N}]*링크""" +
            """|그룹[^\p{L}\p{N}]*코드""" +
            """|รหัสเชิญ|ลิงก์เชิญ|รหัสกลุ่ม""" +
            // Round 59 Area B F5: Italian
            // Codice / Link di invito / del
            // gruppo, Dutch Uitnodigingslink /
            // code and Groepslink / code,
            // Polish Kod zaproszenia / grupy
            // and Link do grupy, Czech Kód
            // pozvánky / skupiny and Odkaz na
            // skupinu, Hungarian Meghívó /
            // Csoport link / kód, Indonesian
            // Link undangan / grup, Vietnamese
            // Link / Mã mời / nhóm, Ukrainian
            // Код / Посилання запрошення /
            // групи (folded spellings, case
            // twins named), Thai ลิงก์กลุ่ม,
            // Japanese グループリンク, Korean
            // 그룹 링크, Bengali গ্রুপ কোড,
            // Punjabi ਗਰੁੱਪ ਲਿੰਕ, Gujarati
            // ગ્રુપ લિંક, Telugu / Kannada /
            // Malayalam invite + group link /
            // code and Sinhala ආරාධනා /
            // කණ්ඩායම් සබැඳිය / කේතය rode
            // whole under the same guard as
            // every label.
            """|(?:codice|link)""" +
            """(?:[^\p{L}\p{N}]+(?:di|del))?""" +
            """[^\p{L}\p{N}]+(?:invito|gruppo)""" +
            """|codice|odkaz""" +
            """|uitnodigings(?:link|code)""" +
            """|groeps(?:link|code)""" +
            """|kod[^\p{L}\p{N}]+""" +
            """(?:zaproszenia|grupy)""" +
            """|link[^\p{L}\p{N}]+""" +
            """(?:do[^\p{L}\p{N}]+)?""" +
            """(?:grupy|zaproszenia)""" +
            """|kod[^\p{L}\p{N}]+""" +
            """(?:pozvanky|skupiny)""" +
            """|odkaz[^\p{L}\p{N}]+na""" +
            """[^\p{L}\p{N}]+(?:skupinu|pozvanku)""" +
            """|(?:meghivo|csoport)""" +
            """[^\p{L}\p{N}]*(?:link|kod)""" +
            """|link[^\p{L}\p{N}]+""" +
            """(?:undangan|grup)""" +
            """|(?:link|ma)[^\p{L}\p{N}]+""" +
            """(?:moi|nhom)""" +
            """|(?:koд|Koд|KOД)""" +
            """[^\p{L}\p{N}]+""" +
            """(?:зaпpoшeння|Зaпpoшeння""" +
            """|ЗAПPOШEHHЯ|гpuпи|Гpuпи""" +
            """|ГPУПИ)""" +
            """|(?:пocилaння|Пocилaння""" +
            """|ПOCИЛAHHЯ)[^\p{L}\p{N}]+""" +
            """(?:зaпpoшeння|Зaпpoшeння""" +
            """|ЗAПPOШEHHЯ|гpuпи|Гpuпи""" +
            """|ГPУПИ)""" +
            """|(?:ccылka|Ccылka|CCЫЛKA)""" +
            """[^\p{L}\p{N}]+""" +
            """(?:пpиглaшeния|Пpиглaшeния""" +
            """|ПPИГЛAШEHИЯ|гpuппы|Гpuппы""" +
            """|ГPУППЫ)""" +
            """|ลิงก์กลุ่ม|ลิงก์""" +
            """|(?:グ|ク)ルー(?:プ|フ)リンク""" +
            """|リンク""" +
            """|그룹[^\p{L}\p{N}]*링크|링크""" +
            """|(?:গ্রুপ|আমন্ত্রণ)""" +
            """[^\p{L}\p{N}]+কোড""" +
            """|ਗਰੁੱਪ[^\p{L}\p{N}]+""" +
            """(?:ਲਿੰਕ|ਕੋਡ)""" +
            """|ગ્રુપ[^\p{L}\p{N}]+""" +
            """(?:લિંક|કોડ)""" +
            """|(?:ఆహ్వాన|గ్రూప్)""" +
            """[^\p{L}\p{N}]+(?:లింక్|కోడ్)""" +
            """|(?:ಆಹ್ವಾನ|ಗುಂಪು)""" +
            """[^\p{L}\p{N}]+(?:ಲಿಂಕ್|ಕೋಡ್)""" +
            """|(?:ക്ഷണ|ഗ്രൂപ്പ്)""" +
            """[^\p{L}\p{N}]+(?:ലിങ്ക്|കോഡ്)""" +
            """|(?:ආරාධනා|කණ්ඩායම්)""" +
            """[^\p{L}\p{N}]+(?:සබැඳිය|කේතය)""" +
            """|සබැඳිය|කේතය""" +
            // Round 60 Area B F6: Spanish
            // Enlace de grupo, Portuguese Link
            // do grupo, French Lien du groupe,
            // Hindi समूह लिंक, Chinese 群组链接,
            // Japanese グループ招待リンク and
            // Czech Odkaz pozvánky (folded
            // odkaz pozvanky) rode whole under
            // the same guard as every label.
            // Persian لینک گروه / کد گروه
            // already ride the لینک / کد
            // branches above in folded
            // spelling (گروہ); regression
            // twins ride the tests.
            """|enlace[^\p{L}\p{N}]+de""" +
            """[^\p{L}\p{N}]+grupo""" +
            """|link[^\p{L}\p{N}]+do""" +
            """[^\p{L}\p{N}]+grupo""" +
            """|lien[^\p{L}\p{N}]+du""" +
            """[^\p{L}\p{N}]+groupe""" +
            """|समूह[^\p{L}\p{N}]+""" +
            """(?:लिंक|कोड)""" +
            """|群组链接|群组码""" +
            """|(?:グ|ク)ルー(?:プ|フ)""" +
            """招待リンク""" +
            """|odkaz[^\p{L}\p{N}]+pozvanky""" +
            """|කෝඩ්|โค้ด)"""

    private val INVITE_CODE_LABEL_IN_NAME = Regex(
        // Round 53 Area B F4: every English
        // code branch refuses a following -e-
        // qualifier (the lookahead after
        // codes?) so it cannot eat e-dawat
        // as the token; the folded phrase
        // above then judges the qualifier
        // whole and strips the real fake.
        """(?i)(?<![a-z0-9])(?:invite|join)""" +
            """[^a-z0-9]*codes?""" +
            """(?!""" + INVITE_E_QUALIFIER_REFUSAL +
            """)""" +
            """(?:[^a-z0-9]*\bis\b)?[^a-z0-9]*""" +
            INVITE_LABEL_CODE_TOKEN +
            // Round 52 Area B F2: the bare
            // invite/join delimiter run may not
            // carry a unicode dot — a path like
            // "evil.com/join/。/FAKE12" is an
            // ordinary intermediate segment
            // browsers do not normalize, not a
            // label, and stays whole.
            """|(?<![a-z0-9])(?:invite|join)""" +
            """(?!""" + INVITE_E_QUALIFIER_REFUSAL +
            """)""" +
            """(?:[^a-z0-9]*\bis\b)?""" +
            """[^a-z0-9。․．｡]+""" +
            INVITE_UPPER_CODE_TOKEN +
            """|(?<![a-z0-9])codes?""" +
            """[^a-z0-9]*\bis\b[^a-z0-9]*""" +
            INVITE_LABEL_CODE_TOKEN +
            """|(?<![a-z0-9?&#;/])codes?=""" +
            """[^a-z0-9]*""" + INVITE_LABEL_CODE_TOKEN +
            """|(?<![a-z0-9])codes?""" +
            """(?!""" + INVITE_E_QUALIFIER_REFUSAL +
            """)""" +
            """(?:\s*[^\sa-z0-9=][^a-z0-9]*""" +
            """|\s+=[^a-z0-9]*)""" +
            INVITE_LABEL_CODE_TOKEN +
            """|(?<![a-z0-9])codes?""" +
            """(?!""" + INVITE_E_QUALIFIER_REFUSAL +
            """)""" +
            """\s+""" +
            INVITE_UPPER_CODE_TOKEN +
            """|(?<![\p{L}\p{N}])""" +
            INVITE_FOLDED_CODE_LABEL +
            """(?![\p{L}\p{N}])[^\p{L}\p{N}]*""" +
            // Round 53 Area B F3 bridges: Roman
            // ye hai ("Kod ye hai FAKE12"), the
            // Indic number words (कोड नंबर /
            // ਕੋਡ ਨੰਬਰ / কোড নম্বর), Pashto
            // دی ("کوډ دی FAKE12", folded
            // کود دی) and Sindhi آهي
            // ("ڪوڊ آهي FAKE12", folded
            // کود اہی) — same bridge guard as
            // ہے / hai / نمبر before them.
            // Round 54 Area B F3 bridges:
            // Kod hai ye, Kod/Code is this,
            // Kod no, کوڈ یہ رہا, कोड ये है,
            // ਕੋਡ ਇਹ ਹੈ, কোড এটি — the
            // two-word bridges ride before
            // their one-word heads (hai / is /
            // یہ / ये) so the head alone
            // cannot eat the second word as
            // part of the token. Same guard:
            // a bridge with no code token
            // after it stays.
            // Round 55 Area B F3 bridges:
            // Code below / is here, Kod
            // neeche / raha / mil gaya /
            // likho / dalo, Code enter
            // karo, Kod number ye hai /
            // no hai, الكود هو / التالي,
            // کوڈ نیچے ہے / یہ والا ہے,
            // कोड यह रहा / नीचे है — the
            // multi-word bridges ride
            // before their one-word heads.
            // Same guard: a bridge with
            // no code token after it stays.
            // Round 56 Area B F2 bridges:
            // Code is below, given /
            // mentioned / written below,
            // attached; Kod ye lo, note /
            // use / type / istemal / save
            // karo, likh lo, lagao; کوڈ یہ
            // لو / نوٹ کرو / لکھ لو (folded
            // لکہ لو in the table). The
            // multi-word bridges ride
            // before their one-word heads
            // (is / ye / likho). Same
            // guard: a bridge with no code
            // token after it stays.
            // Round 57 Area B bridges: Code
            // as follows / follows /
            // provided / given / mentioned /
            // written / above (is optional,
            // below optional after the
            // participles), Kod diya hai /
            // bhej raha hu / bhej diya / ye
            // raha hai / hazir hai / upar
            // hai / neeche diya hai / note
            // kar lo / likh lena / copy kar
            // lo / daal do / enter kar do /
            // check karo / dekh lo / parh
            // lo, Code copy / paste karo,
            // use / istemal karna, and کوڈ
            // کاپی کرو / دیکھ لو / بھیج دیا /
            // یہ رہا ہے (folded دیکہ لو /
            // بہیج دیا in the table). The
            // multi-word bridges ride before
            // their one-word heads (ye /
            // neeche / raha / hai / is).
            // Same guard: a bridge with no
            // code token after it stays.
            // Round 59 Area B F2 bridges:
            // Code this is / note karna /
            // note lena / likh kar lo / copy
            // kar lena / paste kar lo, save /
            // share / send / forward karna,
            // bhej do / dena / raha, de raha
            // hu / de diya / de do / de dena,
            // mil gayi / gya, lagana, lagaa
            // lo, daal dena, enter / type /
            // use / istemal / check kar lo,
            // dekh / parh / padh lena, yaad
            // kar lo / yaad rakhna, rakh lo,
            // le lo, hazir, upar / neeche
            // diya / likha hai, here is, this
            // one (is), for all / everybody,
            // sab / aap ke liye, tayyar (hai)
            // / ban gaya hai / aa gaya hai,
            // share / send / forward / copy /
            // save / note / likh / daal /
            // laga / enter / use / check kar
            // diya, dekh / parh liya, bata
            // raha hu / bata diya, sun lo /
            // suno / dekho, is ko / isko
            // lagao / daalo / enter karo /
            // use karo, click / tap / press
            // kar do, open kar lo / karo,
            // kholo / khol lo, join kar lo /
            // karo / karna, shamil ho jao,
            // aa jao / ajao, chalo — Kod
            // twins ride the same branch.
            // Multi-word bridges ride before
            // their one-word heads (is / hai /
            // mil / ye). Same guard: a bridge
            // with no code token after it
            // stays.
            // Round 60 Area B F5 bridges:
            // lo ji, pakro, utha lo, laga do,
            // yaad rakho, rakh lena, le lena,
            // yahan hai, idhar hai, shamil ho,
            // chalo ji, bhej diya hai, de diya
            // hai, mil gayi hai, ban gaya,
            // aa gaya, daal lo, enter / type /
            // use / check / dekh / parh kar,
            // yaad rakh, le, bhej de, mil and
            // hazir ho gaya — heads Code / Kod /
            // Link / Invite / Join / Group ride
            // the same folded-label branch.
            // Multi-word bridges ride before
            // their one-word heads (hazir / mil /
            // le / shamil ho jao / chalo), and
            // the bare hazir below refuses a
            // following ho gaya, whose six
            // units would otherwise read as
            // the token itself. Same guard: a
            // bridge with no code token after
            // it stays.
            // Round 61 Area B F6 bridges:
            // is se / par / mein, yahan /
            // idhar se, samne hai, saath
            // hai / do / aao, ho gaya, kar
            // do / lena, ho / ban jao, aao,
            // jaldi karo / aao, der / miss
            // na karo, chorna / bhoolna
            // mat, yaad / dhyaan se, parho,
            // samjho, paste kar do, bharo,
            // try karo, azmao, shuru karo,
            // member ban jao, hissa bano,
            // sab aao, hazir kar diya, le
            // jao, utha kar, pakad / tham /
            // sambhal lo, dekhna, sunna,
            // parhna — heads Code / Kod /
            // Link / Invite / Join / Group
            // ride the same folded-label
            // branch. Multi-word bridges
            // ride before their one-word
            // heads (is / yahan hai / hazir
            // / paste karna / utha lo / le).
            // Same guard: a bridge with no
            // code token after it stays.
            // Round 62 Area B F5 bridges:
            // group mein / me aao /
            // shamil ho, hamare saath
            // shamil ho, saath shamil
            // ho, join ho, group ke
            // member bano, aao / chalo
            // group mein, group mein
            // chalo, invite accept karo,
            // link / button dabao —
            // heads Code / Kod / Link /
            // Invite / Join / Group ride
            // the same folded-label
            // branch (shamil ho already
            // rode it below). Multi-word
            // bridges ride before their
            // one-word heads (aao /
            // chalo / saath hai). Same
            // guard: a bridge with no
            // code token after it stays.
            // Round 63 Area B F4 bridges: hamare
            // group mein / me aao, hamare saath aao,
            // invite qabool karo, link / button par
            // click karo, group ke member ban jao,
            // group mein / me shamil jao / shamil ho
            // jao / aa jao - heads Code / Kod / Link
            // / Invite / Join / Group ride the same
            // folded-label branch. Multi-word
            // bridges ride before their one-word
            // heads (aao / saath aao / member ban
            // jao). Same guard: a bridge (or a
            // partial bridge) with no code token
            // after it stays.
            """(?:hamare[^\p{L}\p{N}]+group[^\p{L}\p{N}]+(?:mein|me)(?![a-z0-9])[^\p{L}\p{N}]+aao(?![a-z0-9])""" +
            """|hamare[^\p{L}\p{N}]+saath[^\p{L}\p{N}]+aao(?![a-z0-9])""" +
            """|invite[^\p{L}\p{N}]+qabool[^\p{L}\p{N}]+karo(?![a-z0-9])""" +
            """|(?:link|button)(?![a-z0-9])[^\p{L}\p{N}]+par[^\p{L}\p{N}]+click[^\p{L}\p{N}]+karo(?![a-z0-9])""" +
            """|group[^\p{L}\p{N}]+ke[^\p{L}\p{N}]+member[^\p{L}\p{N}]+ban[^\p{L}\p{N}]+jao(?![a-z0-9])""" +
            """|group[^\p{L}\p{N}]+(?:mein|me)(?![a-z0-9])[^\p{L}\p{N}]+(?:shamil(?:[^\p{L}\p{N}]+ho)?[^\p{L}\p{N}]+jao|aa[^\p{L}\p{N}]+jao)(?![a-z0-9])""" +
            """|group[^\p{L}\p{N}]+(?:mein|me)(?![a-z0-9])[^\p{L}\p{N}]+(?:aao|shamil[^\p{L}\p{N}]+ho)(?![a-z0-9])""" +
            """|hamare[^\p{L}\p{N}]+saath[^\p{L}\p{N}]+shamil[^\p{L}\p{N}]+ho(?![a-z0-9])""" +
            """|saath[^\p{L}\p{N}]+shamil[^\p{L}\p{N}]+ho(?![a-z0-9])""" +
            """|group[^\p{L}\p{N}]+ke[^\p{L}\p{N}]+member[^\p{L}\p{N}]+bano(?![a-z0-9])""" +
            """|(?:aao|chalo)(?![a-z0-9])[^\p{L}\p{N}]+group[^\p{L}\p{N}]+(?:mein|me)(?![a-z0-9])""" +
            """|group[^\p{L}\p{N}]+(?:mein|me)(?![a-z0-9])[^\p{L}\p{N}]+chalo(?![a-z0-9])""" +
            """|join[^\p{L}\p{N}]+ho(?![a-z0-9])""" +
            """|invite[^\p{L}\p{N}]+accept[^\p{L}\p{N}]+karo(?![a-z0-9])""" +
            """|(?:link|button)(?![a-z0-9])[^\p{L}\p{N}]+dabao(?![a-z0-9])""" +
            """|is[^\p{L}\p{N}]+(?:se|par|mein)(?![a-z0-9])""" +
            """|(?:yahan|idhar)[^\p{L}\p{N}]+se(?![a-z0-9])""" +
            """|samne[^\p{L}\p{N}]+hai(?![a-z0-9])""" +
            """|saath[^\p{L}\p{N}]+(?:hai|do|aao)(?![a-z0-9])""" +
            """|ho[^\p{L}\p{N}]+gaya(?![a-z0-9])""" +
            """|kar[^\p{L}\p{N}]+(?:do|lena)(?![a-z0-9])""" +
            """|(?:ho|ban)[^\p{L}\p{N}]+jao(?![a-z0-9])""" +
            """|member[^\p{L}\p{N}]+ban[^\p{L}\p{N}]+jao(?![a-z0-9])""" +
            """|jaldi[^\p{L}\p{N}]+(?:karo|aao)(?![a-z0-9])""" +
            """|(?:der|miss)[^\p{L}\p{N}]+na[^\p{L}\p{N}]+karo(?![a-z0-9])""" +
            """|(?:chorna|bhoolna)[^\p{L}\p{N}]+mat(?![a-z0-9])""" +
            """|(?:yaad|dhyaan)[^\p{L}\p{N}]+se(?![a-z0-9])""" +
            """|paste[^\p{L}\p{N}]+kar[^\p{L}\p{N}]+do(?![a-z0-9])""" +
            """|try[^\p{L}\p{N}]+karo(?![a-z0-9])""" +
            """|shuru[^\p{L}\p{N}]+karo(?![a-z0-9])""" +
            """|hissa[^\p{L}\p{N}]+bano(?![a-z0-9])""" +
            """|sab[^\p{L}\p{N}]+aao(?![a-z0-9])""" +
            """|hazir[^\p{L}\p{N}]+kar[^\p{L}\p{N}]+diya(?![a-z0-9])""" +
            """|le[^\p{L}\p{N}]+jao(?![a-z0-9])""" +
            """|utha[^\p{L}\p{N}]+kar(?![a-z0-9])""" +
            """|(?:pakad|tham|sambhal)[^\p{L}\p{N}]+lo(?![a-z0-9])""" +
            """|aao(?![a-z0-9])""" +
            """|parho(?![a-z0-9])""" +
            """|samjho(?![a-z0-9])""" +
            """|bharo(?![a-z0-9])""" +
            """|azmao(?![a-z0-9])""" +
            """|dekhna(?![a-z0-9])""" +
            """|sunna(?![a-z0-9])""" +
            """|parhna(?![a-z0-9])""" +
            """|hazir[^\p{L}\p{N}]+ho""" +
            """[^\p{L}\p{N}]+gaya(?![a-z0-9])""" +
            """|lo[^\p{L}\p{N}]+ji(?![a-z0-9])""" +
            """|pakro(?![a-z0-9])""" +
            """|utha[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|laga[^\p{L}\p{N}]+do""" +
            """(?![a-z0-9])""" +
            """|yaad[^\p{L}\p{N}]+rakho""" +
            """(?![a-z0-9])""" +
            """|rakh[^\p{L}\p{N}]+lena""" +
            """(?![a-z0-9])""" +
            """|le[^\p{L}\p{N}]+lena""" +
            """(?![a-z0-9])""" +
            """|(?:yahan|idhar)""" +
            """[^\p{L}\p{N}]+hai(?![a-z0-9])""" +
            """|shamil[^\p{L}\p{N}]+ho""" +
            """(?![a-z0-9])""" +
            """|chalo[^\p{L}\p{N}]+ji""" +
            """(?![a-z0-9])""" +
            """|(?:bhej|de)[^\p{L}\p{N}]+diya""" +
            """[^\p{L}\p{N}]+hai(?![a-z0-9])""" +
            """|mil[^\p{L}\p{N}]+""" +
            """(?:gayi|gya|gai)""" +
            """[^\p{L}\p{N}]+hai(?![a-z0-9])""" +
            """|(?:ban|aa)[^\p{L}\p{N}]+gaya""" +
            """(?![a-z0-9])""" +
            """|daal[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|(?:enter|type|use|check""" +
            """|dekh|parh|padh)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+kar(?![a-z0-9])""" +
            """|yaad[^\p{L}\p{N}]+rakh""" +
            """(?![a-z0-9])""" +
            """|bhej[^\p{L}\p{N}]+de""" +
            """(?![a-z0-9])""" +
            // Mil jayega rides BEFORE the bare
            // mil head below: the bare head
            // matched first and read "jayega"
            // itself (six letters) as the code
            // token, leaving the real fake
            // standing ("Kod mil jayega: FAKE12"
            // shared as "FAKE12").
            """|mil(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+""" +
            """(?:jayega|jaye""" +
            """[^\p{L}\p{N}]+ga)""" +
            """(?![a-z0-9])""" +
            """|le(?![a-z0-9])""" +
            // The bare mil head also refuses a
            // following jayega (the hazir / ho
            // gaya treatment): on "Kod mil
            // jayega Halqa" the bridge above
            // rightly fails its token, and the
            // bare head must not then eat
            // jayega as the token instead.
            """|mil(?![a-z0-9])""" +
            """(?![^\p{L}\p{N}]+""" +
            """(?:jayega|jaye""" +
            """[^\p{L}\p{N}]+ga)""" +
            """(?![a-z0-9]))""" +
            """|this[^\p{L}\p{N}]+is""" +
            """(?![a-z0-9])""" +
            """|this[^\p{L}\p{N}]+one""" +
            """(?![a-z0-9])""" +
            """(?:[^\p{L}\p{N}]+is""" +
            """(?![a-z0-9]))?""" +
            """|here[^\p{L}\p{N}]+is""" +
            """(?![a-z0-9])""" +
            """|note[^\p{L}\p{N}]+""" +
            """(?:karna|lena)(?![a-z0-9])""" +
            """|likh[^\p{L}\p{N}]+kar""" +
            """[^\p{L}\p{N}]+lo(?![a-z0-9])""" +
            """|copy[^\p{L}\p{N}]+kar""" +
            """[^\p{L}\p{N}]+lena""" +
            """(?![a-z0-9])""" +
            """|paste[^\p{L}\p{N}]+kar""" +
            """[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|(?:save|share|send|forward)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """karna(?![a-z0-9])""" +
            """|bhej[^\p{L}\p{N}]+""" +
            """(?:do|dena)(?![a-z0-9])""" +
            """|bhej[^\p{L}\p{N}]+raha""" +
            """(?![a-z0-9])""" +
            """(?:[^\p{L}\p{N}]+""" +
            """(?:hu|hun|hoon|hai)""" +
            """(?![a-z0-9]))?""" +
            """|de[^\p{L}\p{N}]+raha""" +
            """[^\p{L}\p{N}]+""" +
            """(?:hu|hun|hoon|hai)""" +
            """(?![a-z0-9])""" +
            """|de[^\p{L}\p{N}]+""" +
            """(?:diya|do|dena)""" +
            """(?![a-z0-9])""" +
            """|mil[^\p{L}\p{N}]+""" +
            """(?:gayi|gya|gai)""" +
            """(?![a-z0-9])""" +
            """|lagana(?![a-z0-9])""" +
            """|(?:lagaa|laga)[^\p{L}\p{N}]+""" +
            """lo(?![a-z0-9])""" +
            """|daal[^\p{L}\p{N}]+dena""" +
            """(?![a-z0-9])""" +
            """|(?:enter|type|use|istemal""" +
            """|check)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+kar""" +
            """[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|(?:dekh|parh|padh)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """lena(?![a-z0-9])""" +
            """|yaad[^\p{L}\p{N}]+kar""" +
            """[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|yaad[^\p{L}\p{N}]+rakhna""" +
            """(?![a-z0-9])""" +
            """|rakh[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|le[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|hazir(?![a-z0-9])""" +
            """(?![^\p{L}\p{N}]+ho""" +
            """[^\p{L}\p{N}]+gaya(?![a-z0-9]))""" +
            """|(?:upar|oopar|neeche)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """(?:diya|likha)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+hai""" +
            """(?![a-z0-9])""" +
            """|for[^\p{L}\p{N}]+""" +
            """(?:all|everybody)""" +
            """(?![a-z0-9])""" +
            """|(?:sab|aap)[^\p{L}\p{N}]*ke""" +
            """[^\p{L}\p{N}]+liye""" +
            """(?![a-z0-9])""" +
            """|tayyar(?![a-z0-9])""" +
            """(?:[^\p{L}\p{N}]+hai""" +
            """(?![a-z0-9]))?""" +
            """|(?:ban|aa)[^\p{L}\p{N}]+gaya""" +
            """[^\p{L}\p{N}]+hai""" +
            """(?![a-z0-9])""" +
            """|(?:share|send|forward|copy""" +
            """|save|note|likh|daal|laga""" +
            """|enter|use|check)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+kar""" +
            """[^\p{L}\p{N}]+diya""" +
            """(?![a-z0-9])""" +
            """|(?:dekh|parh|padh)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """liya(?![a-z0-9])""" +
            """|bata[^\p{L}\p{N}]+raha""" +
            """[^\p{L}\p{N}]+""" +
            """(?:hu|hun|hoon|hai)""" +
            """(?![a-z0-9])""" +
            """|bata[^\p{L}\p{N}]+diya""" +
            """(?![a-z0-9])""" +
            """|sun[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|(?:suno|dekho|kholo|chalo""" +
            """|ajao)(?![a-z0-9])""" +
            """|(?:is[^\p{L}\p{N}]+ko|isko)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """(?:lagao|daalo""" +
            """|(?:enter|use)[^\p{L}\p{N}]+""" +
            """karo)(?![a-z0-9])""" +
            """|(?:click|tap|press)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+kar""" +
            """[^\p{L}\p{N}]+do""" +
            """(?![a-z0-9])""" +
            """|open[^\p{L}\p{N}]+kar""" +
            """[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|open[^\p{L}\p{N}]+karo""" +
            """(?![a-z0-9])""" +
            """|khol[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|join[^\p{L}\p{N}]+kar""" +
            """[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|join[^\p{L}\p{N}]+""" +
            """(?:karo|karna)(?![a-z0-9])""" +
            """|shamil[^\p{L}\p{N}]+ho""" +
            """[^\p{L}\p{N}]+jao""" +
            """(?![a-z0-9])""" +
            """|aa[^\p{L}\p{N}]+jao""" +
            """(?![a-z0-9])""" +
            """|kar[^\p{L}\p{N}]+lo""" +
            """(?![a-z0-9])""" +
            """|(?:karo|karna)(?![a-z0-9])""" +
            """|یہ[^\p{L}\p{N}]+والا""" +
            """[^\p{L}\p{N}]+ہے""" +
            """|یہ[^\p{L}\p{N}]+""" +
            """(?:رہا(?:[^\p{L}\p{N}]+ہے)?""" +
            """|ہے|لو)""" +
            """|کاپی[^\p{L}\p{N}]+کرو""" +
            """|دیکہ[^\p{L}\p{N}]+لو""" +
            """|بہیج[^\p{L}\p{N}]+دیا""" +
            """|نوٹ[^\p{L}\p{N}]+کرو""" +
            """|لکہ[^\p{L}\p{N}]+لو|ہے""" +
            """|نیچے[^\p{L}\p{N}]+ہے""" +
            """|ہو|التالی""" +
            """|यह[^\p{L}\p{N}]+रहा""" +
            """|नीचे[^\p{L}\p{N}]+है""" +
            """|ये[^\p{L}\p{N}]+(?:है|रहा)|है""" +
            """|ਇਹ[^\p{L}\p{N}]+ਹੈ|এটি""" +
            """|(?:is(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+)?as""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """follows""" +
            """(?![a-z0-9])|follows""" +
            """(?![a-z0-9])""" +
            """|(?:is(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+)?""" +
            // Round 58 Area B F2: Code
            // mentioned above / given here
            // / written here / provided
            // here / shared below / shared
            // here / sent below / enclosed
            // / attached here / for you /
            // for everyone / is ready /
            // ready hai rode whole. The
            // multi-word bridges ride
            // before their one-word heads
            // (is / above). Same guard: a
            // bridge with no code token
            // after it stays.
            """(?:(?:given|mentioned|written""" +
            """|provided|shared|sent)""" +
            """(?![a-z0-9])""" +
            """(?:[^\p{L}\p{N}]+""" +
            """(?:below|here|above))?""" +
            """|attached(?:[^\p{L}\p{N}]+""" +
            """here)?|enclosed|above)""" +
            """(?![a-z0-9])""" +
            """|for(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+""" +
            """(?:you|everyone)""" +
            """(?![a-z0-9])""" +
            """|(?:is(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+)?ready""" +
            """(?![a-z0-9])""" +
            """(?:[^\p{L}\p{N}]+hai""" +
            """(?![a-z0-9]))?""" +
            """|is(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """(?:here|this|below)""" +
            """(?![a-z0-9])""" +
            """|(?:diya|hazir|haazir|upar""" +
            """|oopar)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+hai(?![a-z0-9])""" +
            """|bhej(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+(?:raha""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """(?:hu|hun|hoon|hai)""" +
            """(?![a-z0-9])|diya""" +
            """(?![a-z0-9]))""" +
            """|neeche(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+diya""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """hai(?![a-z0-9])""" +
            // Round 58 Area B F2: Kod
            // share / forward / send karo,
            // save kar lo, copy / paste
            // karna, daal lena, enter
            // karna (hai), use / istemal
            // kar lena, ye wala hai,
            // yahi / yehi hai, sirf / bas /
            // to ye hai, share / send kar
            // raha hu, mil jayega, lagana
            // / likhna / daalna hai and
            // Code share karo rode whole.
            // Multi-word bridges ride
            // before their one-word heads
            // (ye / hai / mil). Same guard:
            // a bridge with no code token
            // after it stays.
            """|(?:share|send)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+kar""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """raha(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+""" +
            """(?:hu|hun|hoon|hai)""" +
            """(?![a-z0-9])""" +
            """|(?:share|forward|send)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """karo(?![a-z0-9])""" +
            """|save(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+kar""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """lo(?![a-z0-9])""" +
            """|(?:copy|paste)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+karna""" +
            """(?![a-z0-9])""" +
            """|daal(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+lena""" +
            """(?![a-z0-9])""" +
            """|enter(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+karna""" +
            """(?![a-z0-9])""" +
            """(?:[^\p{L}\p{N}]+hai""" +
            """(?![a-z0-9]))?""" +
            """|(?:use|istemal)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+kar""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """lena(?![a-z0-9])""" +
            """|(?:ye|yeh)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+wala""" +
            """(?![a-z0-9])""" +
            """(?:[^\p{L}\p{N}]+hai""" +
            """(?![a-z0-9]))?""" +
            """|(?:yahi|yehi)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+hai""" +
            """(?![a-z0-9])""" +
            """|(?:sirf|bas|to)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+(?:ye|yeh)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """hai(?![a-z0-9])""" +
            """|(?:lagana|likhna|daalna)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """hai(?![a-z0-9])""" +
            """|(?:note|copy)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+kar""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """lo(?![a-z0-9])""" +
            """|likh(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+lena""" +
            """(?![a-z0-9])""" +
            """|daal(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+do(?![a-z0-9])""" +
            """|enter(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+kar""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """do(?![a-z0-9])""" +
            """|(?:dekh|parh|padh)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """lo(?![a-z0-9])""" +
            """|(?:use|istemal)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+karna""" +
            """(?![a-z0-9])""" +
            """|(?:note|use|type|istemal|save""" +
            """|check|copy|paste)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """karo(?![a-z0-9])""" +
            """|likh(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+lo(?![a-z0-9])""" +
            """|enter(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+karo(?![a-z0-9])""" +
            """|mil(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+gaya(?![a-z0-9])""" +
            """(?:[^\p{L}\p{N}]+hai""" +
            """(?![a-z0-9]))?""" +
            """|number(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+(?:ye|no)""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """hai(?![a-z0-9])""" +
            """|no(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+hai(?![a-z0-9])""" +
            """|(?:ye|yeh)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+raha""" +
            """(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """hai(?![a-z0-9])""" +
            """|(?:ye|yeh)(?![a-z0-9])""" +
            """[^\p{L}\p{N}]+(?:hai|raha|lo)""" +
            """(?![a-z0-9])""" +
            """|hai(?![a-z0-9])[^\p{L}\p{N}]+""" +
            """(?:ye|yeh)(?![a-z0-9])""" +
            """|(?:below|neeche|raha)""" +
            """(?![a-z0-9])""" +
            """(?:[^\p{L}\p{N}]+(?:is|hai)""" +
            """(?![a-z0-9]))?""" +
            """|(?:likho|daalo|dalo|lagao)""" +
            """(?![a-z0-9])""" +
            // After a matrix prefix (Invite /
            // Group / Join / Access ...) number
            // and no are the label NOUN, not a
            // bridge: "Invite number Circle" /
            // "Invite no fake12" keep the label
            // guard (space-only titlecase /
            // lowercase stays) instead of the
            // bridge reading Circle / fake12 as
            // its token. Code heads keep the
            // bridge ("Kod number FAKE12",
            // "Kod no FAKE12" still strip, as do
            // the label forms "Invite number
            // FAKE12" / "Invite number: fake12"
            // through the matrix branches).
            """|(?:is|hai|ialah|""" +
            """(?<!(?:invite|group|join|access""" +
            """|entry|secret|share|member|auth""" +
            """|referral|joining|invitation""" +
            """|membership|dawat)""" +
            """[^\p{L}\p{N}]{1,4})no)""" +
            """(?![a-z0-9])""" +
            """|دی|اہی""" +
            """|(?:نمبر|नंबर|ਨੰਬਰ|নম্বর|""" +
            """(?<!(?:invite|group|join|access""" +
            """|entry|secret|share|member|auth""" +
            """|referral|joining|invitation""" +
            """|membership|dawat)""" +
            """[^\p{L}\p{N}]{1,4})""" +
            """number(?![a-z0-9]))""" +
            """(?:[^\p{L}\p{N}]*""" +
            """(?:ہے|है|ਹੈ|হয়""" +
            """|(?:is|hai)(?![a-z0-9])))?)""" +
            """(?![\p{L}\p{N}])[^\p{L}\p{N}]*""" +
            INVITE_LABEL_CODE_TOKEN +
            """|(?<![\p{L}\p{N}?&#;/])""" +
            INVITE_FOLDED_CODE_LABEL +
            """(?![\p{L}\p{N}])=[^\p{L}\p{N}]*""" +
            INVITE_LABEL_CODE_TOKEN +
            """|(?<![\p{L}\p{N}])""" +
            INVITE_FOLDED_CODE_LABEL +
            """(?![\p{L}\p{N}])(?!""" +
            INVITE_E_QUALIFIER_REFUSAL + """)""" +
            // A query / fragment / matrix
            // introducer separator ("join?t=about",
            // "join#t=about", "join;t=about") takes
            // the no-equals token, so a param
            // name + non-code value is never
            // re-read as one separated token
            // spanning the "="; the URL param
            // table alone judges param=value.
            """(?:\s*[?#&;][^\p{L}\p{N}]*""" +
            INVITE_LABEL_TOKEN_NO_EQUALS +
            """|\s*[^\s\p{L}\p{N}=?#&;]""" +
            """[^\p{L}\p{N}]*""" +
            INVITE_LABEL_CODE_TOKEN +
            """|\s+=[^\p{L}\p{N}]*""" +
            INVITE_LABEL_CODE_TOKEN + """)""" +
            """|(?<![\p{L}\p{N}])""" +
            INVITE_FOLDED_CODE_LABEL +
            """(?![\p{L}\p{N}])\s+""" +
            INVITE_UPPER_CODE_TOKEN
    )

    /**
     * Round 17 Area B P3-5: the share-name sanitizer,
     * generalized for every user-controlled name riding
     * in a structured message (Top 3 member names in the
     * ranked list, the group name in the notification
     * title). Newlines / control / bidi-format chars
     * could inject fake ranked lines ("2. Evil (9999)")
     * or reorder the message; collapse to one line.
     */
    /**
     * Round 41 Area B F2: bounded message-name
     * sanitize. Writers cap names at 80 trimmed
     * chars, but this mapped / joined / regexed a
     * corrupt mega name WHOLE — on every share
     * subject + message build, every celebration
     * compute, and Top 3 for EVERY member at rank,
     * format and final re-rank, plus the
     * notification title — and the mega result rode
     * the share intent / notification / card whole.
     * The RAW length is judged first: at or under
     * the 80 writer cap the old collapse runs
     * verbatim (legit names byte-identical). Past
     * it only a bounded prefix (2x the cap, so a
     * double-spaced / padded legit 80-char name
     * still survives whole) is sanitized, the
     * result caps at 80 with an ellipsis, and a
     * prefix with no real text (blank mega) reads
     * as the fallback — text past the prefix is
     * never scanned for. Pure for tests.
     */
    fun sanitizeNameForMessage(name: String, fallback: String): String {
        // Round 56 Area A F1/F4: route through the ONE
        // name predicate on the bounded larger
        // window — an invisible/mark/filler-only name
        // reads as the fallback (the old collapse
        // kept Cn/Cf/VS and returned them as a
        // "name"), embedded invisibles strip, and
        // they no longer eat a 160-char prefix window
        // and truncate the real name behind them.
        // Collapse first so newline/control separators
        // become spaces, then strip invisibles.
        val first = firstSpeakableNameIndex(
            name, MAX_NAME_STRIP_WINDOW_CHARS
        )
        if (first < 0) return fallback
        var window = name.substring(
            first,
            minOf(name.length, first + MAX_NAME_STRIP_WINDOW_CHARS)
        )
        if (window.isNotEmpty() &&
            window.last().isHighSurrogate()
        ) {
            window = window.dropLast(1)
        }
        val clean = stripInvisibleNameChars(
            collapseNameForMessage(window)
        ).trim()
        if (clean.isEmpty()) return fallback
        return capErrorDetailText(clean, MAX_MESSAGE_NAME_CHARS)
    }

    internal const val MAX_MESSAGE_NAME_CHARS = 80
    internal const val MAX_MESSAGE_NAME_PREFIX_CHARS = 160

    /** The Round 16/17 one-line collapse, verbatim. */
    private fun collapseNameForMessage(name: String): String =
        name.map { ch ->
            when {
                ch.isWhitespace() -> ' '
                ch.category == CharCategory.CONTROL ||
                    ch.category == CharCategory.LINE_SEPARATOR ||
                    ch.category == CharCategory.PARAGRAPH_SEPARATOR ||
                    // Bidi embedding/override/isolate controls
                    // only — ZWJ/ZWNJ (also FORMAT) are real
                    // Urdu/Arabic text and stay.
                    ch.code in 0x202A..0x202E ||
                    ch.code in 0x2066..0x2069 ||
                    ch.code == 0x200E || ch.code == 0x200F ||
                    ch.code == 0x061C -> ' '
                else -> ch
            }
        }.joinToString("")
            .replace(Regex(" +"), " ")
            .trim()

    /**
     * Builds the WhatsApp group invite (owner order 15 Dec 2026):
     * group name + tap-to-join LINK first, invite code kept visible as
     * the fallback for anyone whose link does not open the app.
     */
    fun buildMergedWhatsAppInviteMessage(
        group: GroupItem,
        downloadUrl: String? = null
    ): String {
        // Round 42 Area B N3: judge the code BEFORE
        // building — a corrupt mega code was
        // normalize-scanned whole and emitted TWICE
        // (link + code line). normalizeInviteCode now
        // length-judges first and reads mega as ""
        // (non-aliasing: no prefix of it can pose as
        // another group's code), so the message stays
        // bounded. Production share passes the bound
        // exact code, byte-identical to before.
        val code = normalizeInviteCode(group.inviteCode)
        val cleanGroupName = sanitizeShareGroupName(group.name)
        return buildString {
            appendLine(cleanGroupName)
            appendLine("Join: ${InviteLink.buildInviteLink(code)}")
            append("Invite Code: $code")
        }.trim()
    }

    /**
     * Computes both target celebrations (1 Lakh & 1 Crore group total) and
     * weekly Top-3 celebrations (group-wide announcement naming Top 3 + private celebration if current user is Top 3).
     */
    fun computeCelebrations(
        group: GroupItem,
        currentUserId: String,
        today: LocalDate = LocalDate.now(),
        nowMillis: Long = System.currentTimeMillis()
    ): List<GroupCelebrationNotice> {
        val notices = mutableListOf<GroupCelebrationNotice>()
        val groupTotal = group.effectiveGroupTotal
        // Round 18 Area B P3-3: group name and zikr name are
        // owner-controlled message text — sanitize both to
        // one line, like share/Top 3.
        // Round 41 Area B F2: no isNullOrBlank pre-scan
        // of a corrupt mega zikr name — the bounded
        // sanitize itself falls back to Durood Pak on
        // blank / blank-mega, byte-identical for legit
        // labels.
        val cleanGroupName =
            sanitizeNameForMessage(group.name, "1 Crore Group")
        val cleanMetricLabel =
            if (group.type == GroupType.CUSTOM_ZIKR) {
                sanitizeNameForMessage(
                    group.zikrName.orEmpty(), "Durood Pak"
                )
            } else {
                "Durood Pak"
            }

        if (groupTotal >= TARGET_ONE_CRORE) {
            notices.add(
                GroupCelebrationNotice(
                    id = "${group.id}_target_$TARGET_ONE_CRORE",
                    groupId = group.id,
                    groupName = cleanGroupName,
                    type = GroupCelebrationType.TARGET_1_CRORE,
                    title = "1 Crore Group Milestone!",
                    message = "مَاشَاءَ اللّٰهُ! $cleanGroupName has crossed 1,00,00,000 (1 Crore) $cleanMetricLabel together!",
                    createdAtMillis = nowMillis
                )
            )
        }
        if (groupTotal >= TARGET_ONE_LAKH) {
            notices.add(
                GroupCelebrationNotice(
                    id = "${group.id}_target_$TARGET_ONE_LAKH",
                    groupId = group.id,
                    groupName = cleanGroupName,
                    type = GroupCelebrationType.TARGET_1_LAKH,
                    title = "1 Lakh Group Milestone!",
                    message = "الْحَمْدُ لِلَّهِ! $cleanGroupName has crossed 1,00,000 (1 Lakh) $cleanMetricLabel together!",
                    createdAtMillis = nowMillis
                )
            )
        }

        // Fix 314 (6 Dec 2026): the WEEKLY target (owner-set, repeats
        // every week). Trigger uses the synced members[] ISO-week totals
        // — the same Mon–Sun week from the same underlying daily counts
        // as the group screen's member_history sums — because
        // computeCelebrations only receives the GroupItem at app open,
        // and fetching every member's history doc on every cold start
        // would burn Firestore reads per open (quota-sensitive). The
        // group screen's member_history-based weekly total stays the
        // authoritative figure. MAIN_DUROOD only: custom-zikr groups
        // have no weekly target to set.
        val weeklyTarget = group.weeklyTargetCount
        // Round 1 Area B P2-11: judge by the target's PERIOD KIND.
        // members[] only carries ISO-week totals, so only a WEEK target
        // can be judged here. A MONTH/CUSTOM target judged on the week
        // total fired false completes (and false missed rollovers);
        // those kinds are judged on the detail screen's period sums,
        // never guessed from the week.
        if (group.type == GroupType.MAIN_DUROOD && weeklyTarget != null && weeklyTarget > 0L &&
            group.targetPeriodKind == GroupPeriodKind.WEEK) {
            val weekKey = currentIsoWeekKey(today)
            val weekTotal = group.members.sumOf { it.effectiveWeeklyCount(weekKey) }
            if (weekTotal >= weeklyTarget) {
                notices.add(
                    GroupCelebrationNotice(
                        id = "${group.id}_weekly_target_${weekKey}_complete",
                        groupId = group.id,
                        groupName = cleanGroupName,
                        type = GroupCelebrationType.WEEKLY_TARGET_COMPLETE,
                        title = "مَاشَاءَ اللّٰهُ",
                        message = "Congratulations! Your group $cleanGroupName completed its weekly target of ${formatCount(weeklyTarget)} Durood Shareef!",
                        createdAtMillis = nowMillis
                    )
                )
            }
        }

        // Fix 323 (owner order 9 Dec 2026, Q1): the weekly Top 3
        // notices are removed everywhere — detail screen AND the
        // app-open celebration popup. The ranking cards are gone;
        // only the weekly-target complete/missed notices remain.
        // (weeklyTopThree() stays — it is unit-tested and the new
        // week-end Top 3 notification ranks from the same data.)

        return notices
    }

    /**
     * Fix 314: the notice for a week that has JUST closed, judged by the
     * last-known total for that week (the snapshot GroupCelebrationStore
     * keeps). The target in force NOW judges the closed week — the app
     * stores only one weekly target. Returns null when there is no
     * weekly target or the group is not MAIN_DUROOD. The id is
     * deterministic per (group, closed week), so the seen-ids store
     * shows it once per week per group per member — and the COMPLETE
     * and MISSED ids differ, so a week never shows both.
     */
    fun weeklyTargetRolloverNotice(
        group: GroupItem,
        closedWeekKey: String,
        closedWeekTotal: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): GroupCelebrationNotice? {
        val target = group.weeklyTargetCount ?: return null
        if (target <= 0L || group.type != GroupType.MAIN_DUROOD) return null
        // P2-11: a closed WEEK only judges a WEEK target (see above).
        if (group.targetPeriodKind != GroupPeriodKind.WEEK) return null
        val safeTotal = closedWeekTotal.coerceAtLeast(0L)
        // Round 18 Area B P3-3: see computeCelebrations.
        val cleanGroupName =
            sanitizeNameForMessage(group.name, "1 Crore Group")
        return if (safeTotal >= target) {
            GroupCelebrationNotice(
                id = "${group.id}_weekly_target_${closedWeekKey}_complete",
                groupId = group.id,
                groupName = cleanGroupName,
                type = GroupCelebrationType.WEEKLY_TARGET_COMPLETE,
                title = "مَاشَاءَ اللّٰهُ",
                message = "Congratulations! Your group $cleanGroupName completed its weekly target of ${formatCount(target)} Durood Shareef!",
                createdAtMillis = nowMillis
            )
        } else {
            GroupCelebrationNotice(
                id = "${group.id}_weekly_target_${closedWeekKey}_missed",
                groupId = group.id,
                groupName = cleanGroupName,
                type = GroupCelebrationType.WEEKLY_TARGET_MISSED,
                title = "Target Not Completed",
                message = "This week's target was not completed. Your group $cleanGroupName read ${formatCount(safeTotal)} of ${formatCount(target)} Durood. Don't lose heart — try again next week, اِنْ شَاءَ اللّٰهُ!",
                createdAtMillis = nowMillis
            )
        }
    }
}
