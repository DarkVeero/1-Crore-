package com.example

import com.example.groups.GroupCelebrationType
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.MemberHistoryDoc
import com.example.groups.PendingInvitePeekDecision
import com.example.groups.PendingInviteStore
import com.example.groups.cachedSanitizeGroupMemberDays
import com.example.groups.freshPeriodHistories
import com.example.groups.isCanonicalGroupDateKey
import com.example.groups.isClipboardDismissalActive
import com.example.groups.pendingInvitePeekDecision
import com.example.groups.periodTotals
import com.example.groups.sanitizeGroupMemberDays
import com.example.groups.shouldClearPendingInviteForAccount
import com.example.groups.shouldSavePendingInvite
import com.example.groups.sumDaysInRange
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.notifications.Top3WeekTotalCache
import com.example.ui.screens.extractCopyableInviteLink
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 42 Area B regression tests.
 * N1) Mega trim/normalize parse chokes: canonical
 *     name, cloud/local parse fields, uid/stamp
 *     trims, wire judges — raw-length-first,
 *     padded-short + legit <=80 preserved, heal
 *     semantics kept.
 * N2) Invite URI/pending mega scans bounded.
 * N3) Share message mega code judged before
 *     building, non-aliasing; production bound
 *     code byte-stable. Khas full-link copy pin.
 * N4) Corrupt set/prefs scans examined-bounded,
 *     beyond-scan preserved, mapping id length.
 * N5) Status/profile/member mega compose/scan.
 * N6) Period/Top3 total entries: single-pass
 *     sanitize/totals, sanitize-once cache,
 *     precomputed sort keys, entry budget defer.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound42AreaBTest {

    private val mega = "x".repeat(100_000)
    private val megaPad = " ".repeat(100_000)
    private val today: LocalDate = LocalDate.of(2026, 12, 16)

    private fun member(
        userId: String = "a",
        displayName: String = userId,
        lifetime: Long = 0L,
        todayCount: Long = 0L,
        weeklyCount: Long = 0L,
        joinedAtMillis: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = displayName,
        todayCount = todayCount,
        todayDateKey = today.toString(),
        lifetimeTotalCount = lifetime,
        weeklyCount = weeklyCount,
        weeklyDateKey = GroupLogic.currentIsoWeekKey(today),
        updatedAtMillis = 100L,
        joinedAtMillis = joinedAtMillis
    )

    private fun group(
        name: String = "Halqa",
        inviteCode: String = "ABC234",
        members: List<GroupMemberProgress> = listOf(
            member("a"), member("b")
        )
    ) = GroupItem(
        id = "grp_r42b",
        name = name,
        inviteCode = inviteCode,
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        createdAtMillis = 0L,
        updatedAtMillis = 100L
    )

    // ---- N1 canonical name ----

    @Test
    fun n1_canonicalName_boundedPrefixHeal() {
        // Legit <=80 and padded-short byte-identical.
        assertEquals(
            "Halqa",
            GroupRepository.canonicalGroupName("  Halqa  ", "F")
        )
        assertEquals(
            "y".repeat(80),
            GroupRepository.canonicalGroupName("y".repeat(80), "F")
        )
        // Mega text heals to the first 80, as before.
        assertEquals(
            "x".repeat(80),
            GroupRepository.canonicalGroupName(mega, "F")
        )
        // Blank mega and mega-padding-buried text fall
        // back without scanning for the buried name.
        assertEquals(
            "F",
            GroupRepository.canonicalGroupName(megaPad, "F")
        )
        assertEquals(
            "F",
            GroupRepository.canonicalGroupName(
                megaPad + "Halqa", "F"
            )
        )
        assertEquals(
            "F",
            GroupRepository.canonicalGroupName(null, "F")
        )
    }

    @Test
    fun n1_wireJudges_lengthFirst() {
        assertEquals(
            GroupType.CUSTOM_ZIKR,
            GroupType.fromWire("  Custom_Zikr ")
        )
        assertEquals(
            GroupType.MAIN_DUROOD,
            GroupType.fromWire(megaPad + "custom_zikr")
        )
        assertEquals(
            GroupPeriodKind.MONTH,
            GroupPeriodKind.fromWire(" Monthly ")
        )
        assertEquals(
            GroupPeriodKind.WEEK,
            GroupPeriodKind.fromWire(mega)
        )
        assertEquals(
            GroupCelebrationType.TARGET_1_LAKH,
            GroupCelebrationType.fromWire(" target_1_lakh ")
        )
        assertEquals(
            GroupCelebrationType.WEEKLY_TOP_3_GROUP,
            GroupCelebrationType.fromWire(megaPad)
        )
    }

    private fun cloudDoc(
        overrides: Map<String, Any?> = emptyMap()
    ): Map<String, Any?> = mapOf<String, Any?>(
        "name" to "Halqa",
        "inviteCode" to "ABC234",
        "type" to "main_durood",
        "zikrName" to "",
        "targetCount" to 10_000_000L,
        "creatorUserId" to "a",
        "ownerUserIds" to listOf("a"),
        "memberIds" to listOf("a", "b"),
        "members" to listOf(
            GroupRepository.canonicalMemberRowMap(member("a")),
            GroupRepository.canonicalMemberRowMap(member("b"))
        ),
        "removedUserIds" to listOf("c"),
        "createdAtMillis" to 1_000L,
        "updatedAtMillis" to 1_000L
    ) + overrides

    @Test
    fun n1_cloudParse_megaFieldsBounded() {
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r42b",
            cloudDoc(
                mapOf(
                    "name" to mega,
                    "type" to megaPad + "custom_zikr",
                    "zikrName" to mega,
                    "creatorUserId" to megaPad + "a",
                    "targetPeriodKind" to mega,
                    "targetPeriodStartDateKey" to megaPad + "2026-12-01",
                    "ownerUserIds" to listOf(megaPad + "a", "a"),
                    "removedUserIds" to listOf(megaPad + "c", "c")
                )
            )
        )!!
        assertEquals("x".repeat(80), parsed.name)
        assertEquals(GroupType.MAIN_DUROOD, parsed.type)
        assertEquals("x".repeat(80), parsed.zikrName)
        // Mega-padded creator blanks (heal installs the
        // earliest member on write), never aliases "a"
        // by scanning the padding.
        assertEquals("", parsed.creatorUserId)
        assertEquals(GroupPeriodKind.WEEK, parsed.targetPeriodKind)
        assertEquals("", parsed.targetPeriodStartDateKey)
        assertEquals(listOf("a"), parsed.ownerUserIds)
        assertEquals(listOf("c"), parsed.removedUserIds)

        // Mega invite with a buried valid code refuses
        // the doc; padded-short invite still parses.
        assertNull(
            GroupRepository.parseFirestoreGroupDocForTest(
                "grp_r42b",
                cloudDoc(
                    mapOf(
                        "inviteCode" to "-".repeat(100_000) + "ABC234"
                    )
                )
            )
        )
        assertEquals(
            "ABC234",
            GroupRepository.parseFirestoreGroupDocForTest(
                "grp_r42b",
                cloudDoc(mapOf("inviteCode" to " abc-234 "))
            )?.inviteCode
        )
    }

    @Test
    fun n1_memberRow_megaUidStampDateWeek() {
        val row = mapOf<String, Any?>(
            "userId" to " b ",
            "displayName" to mega,
            "todayCount" to 1L,
            "todayDateKey" to megaPad + "2026-12-16",
            "lifetimeTotalCount" to 5L,
            "weeklyCount" to 1L,
            "weeklyDateKey" to " 2026-W51 ",
            "updatedAtMillis" to 100L,
            "statsPushStamps" to listOf(
                " stamp1 ", megaPad + "stamp2", mega
            )
        )
        val parsed = GroupRepository.parseMemberRow(row)!!
        assertEquals("b", parsed.userId)
        assertEquals("x".repeat(80), parsed.displayName)
        assertEquals("", parsed.todayDateKey)
        assertEquals("2026-W51", parsed.weeklyDateKey)
        assertEquals(listOf("stamp1"), parsed.statsPushStamps)

        assertNull(
            GroupRepository.parseMemberRow(
                row + ("userId" to megaPad + "b")
            )
        )
    }

    @Test
    fun n1_localDecode_megaFieldsBounded() {
        val encoded = GroupRepository.encodeGroupForBackup(group())
        val megaName = JSONObject(encoded.toString())
            .put("name", mega)
            .put("type", megaPad + "custom_zikr")
            .put("creatorUserId", megaPad + "a")
            .put("targetPeriodKind", mega)
        val decoded = GroupRepository.decodeGroupFromBackup(megaName)!!
        assertEquals("x".repeat(80), decoded.name)
        assertEquals(GroupType.MAIN_DUROOD, decoded.type)
        assertEquals("", decoded.creatorUserId)
        assertEquals(GroupPeriodKind.WEEK, decoded.targetPeriodKind)

        val megaInvite = JSONObject(encoded.toString())
            .put("inviteCode", "-".repeat(100_000) + "ABC234")
        assertNull(
            GroupRepository.decodeGroupFromBackup(megaInvite)
        )
        val padded = JSONObject(encoded.toString())
            .put("id", " grp_r42b ")
            .put("inviteCode", " abc234 ")
        assertEquals(
            "ABC234",
            GroupRepository.decodeGroupFromBackup(padded)
                ?.inviteCode
        )
    }

    // ---- N2 invite URI / pending ----

    @Test
    fun n2_validCodeAndUri_lengthFirst() {
        assertTrue(InviteLink.isValidInviteCode(" abc234 "))
        assertFalse(InviteLink.isValidInviteCode(megaPad + "ABC234"))
        assertFalse(InviteLink.isValidInviteCode(mega))
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri(
                "  https://gen-lang-client-0318050933" +
                    ".firebaseapp.com/join/ABC234  "
            )
        )
        // Mega query is rejected whole, never split.
        assertNull(
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933" +
                    ".firebaseapp.com/join?x=" + mega +
                    "&code=ABC234"
            )
        )
        assertNull(InviteLink.extractCodeFromUri(megaPad))
    }

    @Test
    fun n2_pendingDecisions_megaBoundAndActor() {
        val now = 1_000_000L
        // Mega bound uid = bound to someone else.
        assertEquals(
            PendingInvitePeekDecision.KEEP_HIDDEN,
            pendingInvitePeekDecision(now - 1, mega, "a", now)
        )
        // Mega actor uid cannot claim an unbound code.
        assertEquals(
            PendingInvitePeekDecision.RETURN,
            pendingInvitePeekDecision(now - 1, "", mega, now)
        )
        assertEquals(
            PendingInvitePeekDecision.CLAIM_AND_RETURN,
            pendingInvitePeekDecision(now - 1, " ", " a ", now)
        )
        // Mega stored code is present, not blank: a
        // fresh tap does not clobber another account.
        assertFalse(
            shouldSavePendingInvite(mega, now - 1, "a", "b", now)
        )
        assertTrue(
            shouldSavePendingInvite(" ", now - 1, "a", "b", now)
        )
        // Mega bound never clears for a real account.
        assertFalse(
            shouldClearPendingInviteForAccount(
                "ABC234", "ABC234", mega, "a"
            )
        )
        assertTrue(
            shouldClearPendingInviteForAccount(
                "ABC234", "abc234", " a ", "a"
            )
        )
    }

    @Test
    fun n2_dismissal_megaCodeUidNeverMatch() {
        val now = 1_000_000L
        val entries = setOf("ABC234|a|${now - 1}")
        assertTrue(
            isClipboardDismissalActive(entries, "abc234", "a", now)
        )
        assertFalse(
            isClipboardDismissalActive(entries, mega, "a", now)
        )
        assertFalse(
            isClipboardDismissalActive(entries, "ABC234", mega, now)
        )
    }

    // ---- N3 share message + khas copy ----

    @Test
    fun n3_shareMessage_megaCodeBoundedNonAliasing() {
        val message = GroupLogic.buildMergedWhatsAppInviteMessage(
            group(inviteCode = mega)
        )
        assertFalse(message.contains(mega))
        assertTrue(message.length < 300)
        // No prefix of the mega code poses as a code.
        assertTrue(
            message.contains(
                "Join: https://gen-lang-client-0318050933" +
                    ".firebaseapp.com/join/\n"
            )
        )
        // Production bound exact code byte-stable.
        assertEquals(
            "Halqa\n" +
                "Join: https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234\n" +
                "Invite Code: ABC234",
            GroupLogic.buildMergedWhatsAppInviteMessage(group())
        )
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/GV2HH8",
            InviteLink.buildInviteLink(" gv2-hh8 ")
        )
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/",
            InviteLink.buildInviteLink(mega)
        )
        assertEquals("", GroupLogic.normalizeInviteCode(mega))
        assertEquals(
            "ABC234",
            GroupLogic.normalizeInviteCode(" abc-234 ")
        )
        assertEquals("", GroupLogic.extractInviteCodeInput(mega))
    }

    @Test
    fun khas_copyFullLinkOnly() {
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            extractCopyableInviteLink("ABC234")
        )
        // Never the bare code, never a normalized
        // lowercase/padded/mega form.
        assertNull(extractCopyableInviteLink("abc234"))
        assertNull(extractCopyableInviteLink(" ABC234 "))
        assertNull(extractCopyableInviteLink(mega))
    }

    // ---- N4 corrupt set / prefs ----

    @Test
    fun n4_prunedDismissals_normalAndOverflowNull() {
        val now = 1_000_000L
        val entries = setOf(
            "ABC234|a|${now - 10}",
            "ABC234|a|${now - 1}",
            "XYZ789|b|${now - 5}",
            "garbage",
            mega
        )
        val (pruned, overflow) =
            PendingInviteStore
                .prunedClipboardDismissalsWithOverflow(entries, now)
        assertEquals(
            setOf("ABC234|a|${now - 1}", "XYZ789|b|${now - 5}"),
            pruned
        )
        assertNull(overflow)
    }

    @Test
    fun n4_recoveredMappingId_lengthFirst() {
        assertEquals(
            123,
            GroupWeeklyTop3Worker.recoveredTop3MappingId(" 123 ")
        )
        assertNull(
            GroupWeeklyTop3Worker.recoveredTop3MappingId(
                megaPad + "123"
            )
        )
        assertNull(
            GroupWeeklyTop3Worker.recoveredTop3MappingId(mega)
        )
    }

    // ---- N5 status / profile / member ----

    @Test
    fun n5_boundedNameJudges() {
        assertEquals("Ali", boundedTrimmedName("  Ali  ", "Friend"))
        assertEquals(
            "Friend",
            boundedTrimmedName(megaPad, "Friend")
        )
        assertEquals(
            "x".repeat(79) + "…",
            boundedTrimmedName(mega, "Friend")
        )
        // Profile: legit verbatim, blank/mega fall back.
        assertEquals(" Ali ", boundedNonBlankOrNull(" Ali "))
        assertNull(boundedNonBlankOrNull(megaPad))
        // Round 56 Area A F4: past the padded bound the larger
        // strip window recovers the real name, capped at the
        // writer cap, instead of reading absent.
        assertEquals(
            "x".repeat(80),
            boundedNonBlankOrNull(mega)
        )
        assertNull(boundedNonBlankOrNull("   "))
        // Leave-owner status name.
        assertEquals(
            "a member",
            boundedNameForDisplay(megaPad, "a member")
        )
        assertEquals(
            "Ali",
            boundedNameForDisplay("Ali", "a member")
        )
    }

    // ---- N6 period / Top3 entries ----

    @Test
    fun n6_canonicalDateKey() {
        assertTrue(isCanonicalGroupDateKey("2026-12-16"))
        assertTrue(isCanonicalGroupDateKey("2024-02-29"))
        assertFalse(isCanonicalGroupDateKey("2026-02-29"))
        assertFalse(isCanonicalGroupDateKey("2026-02-30"))
        assertFalse(isCanonicalGroupDateKey("+2026-12-16"))
        assertFalse(isCanonicalGroupDateKey("2026-12-6"))
        assertFalse(isCanonicalGroupDateKey(mega))
    }

    @Test
    fun n6_sanitize_singlePassCapsUnchanged() {
        val m = member(
            lifetime = 12L, todayCount = 5L, weeklyCount = 10L
        )
        val days = mapOf(
            "2026-12-01" to 10L,
            "2026-12-14" to 8L,
            "2026-12-16" to 9L,
            "2026-12-17" to 100L,
            "2026-02-30" to 100L
        )
        assertEquals(
            mapOf(
                "2026-12-01" to 2L,
                "2026-12-14" to 5L,
                "2026-12-16" to 5L
            ),
            sanitizeGroupMemberDays(days, m, today)
        )
    }

    @Test
    fun n6_sanitize_joinTierTrim() {
        val joined = LocalDate.of(2026, 12, 14)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        val m = member(
            lifetime = 1_000L, weeklyCount = 5L,
            joinedAtMillis = joined
        )
        val days = mapOf(
            "2026-12-13" to 7L,
            "2026-12-14" to 5L,
            "2026-12-15" to 5L
        )
        // Pre-join drops; join day trims before later
        // days under the week cap.
        assertEquals(
            mapOf("2026-12-15" to 5L),
            sanitizeGroupMemberDays(days, m, today)
        )
    }

    @Test
    fun n6_sanitizeCache_copyIsolation() {
        // Round 43 Area B F1: the result is the shared
        // immutable cached instance (no copy is made
        // or registered) — mutation is refused, so it
        // can never poison the cached sanitize.
        val m = member(lifetime = 1_000L, weeklyCount = 1_000L)
        val days = mapOf("2026-12-15" to 5L)
        val first = cachedSanitizeGroupMemberDays(days, m, today)
        assertEquals(days, first)
        var refused = false
        try {
            (first as MutableMap)["2026-12-15"] = 999L
        } catch (_: UnsupportedOperationException) {
            refused = true
        }
        assertTrue(refused)
        assertEquals(
            days,
            cachedSanitizeGroupMemberDays(first, m, today)
        )
    }

    @Test
    fun n6_periodTotals_singlePassDuplicateIds() {
        val histories = mapOf(
            "a" to MemberHistoryDoc(
                userId = "a",
                days = mapOf(
                    "2026-12-14" to 3L,
                    "2026-12-20" to 4L,
                    "2026-12-21" to 100L,
                    "garbage" to 100L
                )
            ),
            "b" to MemberHistoryDoc(
                userId = "b",
                days = mapOf("2026-12-15" to 2L)
            )
        )
        val (total, perMember) = periodTotals(
            histories,
            listOf("a", "b", "a", "c"),
            LocalDate.of(2026, 12, 14),
            LocalDate.of(2026, 12, 20)
        )
        assertEquals(mapOf("a" to 7L, "b" to 2L, "c" to 0L), perMember)
        // Duplicate memberId adds per occurrence, as
        // the old form did.
        assertEquals(16L, total)
        assertEquals(
            7L,
            sumDaysInRange(
                histories.getValue("a").days,
                LocalDate.of(2026, 12, 14),
                LocalDate.of(2026, 12, 20)
            )
        )
    }

    @Test
    fun n6_freshHistories_entryBudgetDefers() {
        val garbage = (0..262_144).associate { "k$it" to 1L }
        val histories = mapOf(
            "a" to MemberHistoryDoc(
                userId = "a",
                days = mapOf("2026-12-15" to 5L)
            ),
            "b" to MemberHistoryDoc(userId = "b", days = garbage)
        )
        val judged = freshPeriodHistories(
            histories, group(), "a", today
        )!!
        // The over-budget doc is omitted (deferred),
        // never silently day-truncated; the normal
        // doc still judges.
        assertTrue("a" in judged)
        assertFalse("b" in judged)
    }

    @Test
    fun n6_top3TotalCache_andRankedSortKeys() {
        val m = member(
            lifetime = 1_000L, weeklyCount = 1_000L
        )
        val rawDays = mapOf(
            "2026-12-07" to 3L,
            "2026-12-08" to 4L,
            "2026-12-15" to 100L
        )
        val cache = Top3WeekTotalCache()
        val weekStart = LocalDate.of(2026, 12, 7)
        val weekEnd = LocalDate.of(2026, 12, 13)
        assertEquals(
            7L,
            cache.total(m, rawDays, 0L, weekStart, weekEnd)
        )
        // Second call hits the cache, same total.
        assertEquals(
            7L,
            cache.total(m, rawDays, 0L, weekStart, weekEnd)
        )

        val ranked = group(
            members = listOf(
                member("b", displayName = "Zaid", lifetime = 10L),
                member("a", displayName = "Ali", lifetime = 10L),
                member("c", displayName = mega, lifetime = 10L)
            )
        ).rankedMembers(today.toString())
        assertEquals(
            listOf("a", "c", "b"),
            ranked.map { it.userId }
        )
    }
}
