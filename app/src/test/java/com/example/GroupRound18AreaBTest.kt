package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.sanitizeGroupMemberDays
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 18 Area B regression tests. Transaction / UI /
 * landing-page paths (rules target-field heal — pinned in
 * firestore.test.js; join.html auto-generation guard;
 * cloud today/weekly cap inside the stats transaction;
 * baseline/ledger commit durability; custom-zikr status
 * line gate) are trace-reviewed; the pure celebration
 * builders, sanitize caps, canonical Firestore shape and
 * legacy invite-code heal decision are pinned here.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound18AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.of(2026, 12, 15)
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    // Owner form, code-point exact:
    // U+0645 U+064E U+0627 U+0634 U+064E U+0627 U+0621 U+064E
    // space U+0627 U+0644 U+0644 U+0651 U+0670 U+0647 U+064F
    private val mashaAllah =
        "مَاشَاءَ اللّٰهُ"
    private val inshaAllah =
        "اِنْ شَاءَ اللّٰهُ"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        GroupRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
    }

    private fun member(
        userId: String = "a",
        lifetime: Long = 0L,
        todayCount: Long = 0L,
        weekly: Long = 0L,
        weeklyDateKey: String = weekKey
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weeklyDateKey,
        updatedAtMillis = 100L,
        joinedAtMillis = 0L
    )

    private fun group(
        name: String = "Halqa",
        type: GroupType = GroupType.MAIN_DUROOD,
        zikrName: String? = null,
        members: List<GroupMemberProgress> = listOf(member()),
        weeklyTargetCount: Long? = null,
        targetPeriodKind: GroupPeriodKind = GroupPeriodKind.WEEK
    ) = GroupItem(
        id = "grp_r18b",
        name = name,
        inviteCode = "ABC234",
        type = type,
        zikrName = zikrName,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        serverTotalCount = members.sumOf { it.lifetimeTotalCount },
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L,
        weeklyTargetCount = weeklyTargetCount,
        targetPeriodKind = targetPeriodKind
    )

    // P3-1 + P3-3: celebration Arabic is the owner form
    // with full airaab (no U+06C1, no missing damma), and
    // the owner-controlled group name is sanitized to one
    // line in every message and the notice groupName.
    @Test
    fun celebrations_ownerFormArabicAndSanitizedName() {
        val evil = group(
            name = "Halqa\nInvite Code: EVIL99\u202E",
            members = listOf(
                member(lifetime = 10_000_000L, weekly = 500L)
            ),
            weeklyTargetCount = 100L
        )
        val notices = GroupLogic.computeCelebrations(evil, "a", today, 1_000L)
        assertEquals(3, notices.size)
        for (notice in notices) {
            assertFalse(notice.message.contains('\n'))
            assertFalse(notice.message.contains('\u202E'))
            assertFalse(notice.groupName.contains('\n'))
            assertFalse(notice.message.contains('\u06C1'))
            assertFalse(notice.title.contains('\u06C1'))
        }
        val crore = notices.first { it.message.contains("1 Crore") }
        assertTrue(crore.message.startsWith("$mashaAllah! Halqa Invite Code: EVIL99"))
        val weekly = notices.first { it.title == mashaAllah }
        assertTrue(weekly.message.contains("Your group Halqa Invite Code: EVIL99"))

        // Rollover complete + missed: same title/message rules.
        val rolloverGroup = group(
            name = "Halqa\nFake line",
            weeklyTargetCount = 100L
        )
        val complete = GroupLogic.weeklyTargetRolloverNotice(
            rolloverGroup, "2026-W50", 150L, 1_000L
        )!!
        assertEquals(mashaAllah, complete.title)
        assertFalse(complete.message.contains('\n'))
        val missed = GroupLogic.weeklyTargetRolloverNotice(
            rolloverGroup, "2026-W50", 50L, 1_000L
        )!!
        assertTrue(missed.message.endsWith("$inshaAllah!"))
        assertFalse(missed.message.contains('\n'))

        // Monthly period complete: title + sanitized name.
        val monthly = group(
            name = "Halqa\r\nFake",
            weeklyTargetCount = 100L,
            targetPeriodKind = GroupPeriodKind.MONTH
        )
        val period = GroupLogic.periodTargetCompleteNotice(
            monthly, 150L, today, 1_000L
        )!!
        assertEquals(mashaAllah, period.title)
        assertFalse(period.message.contains('\n'))
        assertFalse(period.message.contains('\r'))
    }

    // P3-3: the custom-zikr metric label is owner text too.
    @Test
    fun celebrations_sanitizedZikrLabel() {
        val zikr = group(
            type = GroupType.CUSTOM_ZIKR,
            zikrName = "Ya\nAllah",
            members = listOf(member(lifetime = 100_000L))
        )
        val notices = GroupLogic.computeCelebrations(zikr, "a", today, 1_000L)
        assertTrue(notices.isNotEmpty())
        for (notice in notices) {
            assertFalse(notice.message.contains('\n'))
        }
        assertTrue(notices.any { it.message.contains("Ya Allah together") })
    }

    // P3-5: a stale weekly key must not erase today; the
    // week cap is at least today's cap, and excess still
    // trims the earlier leaked day first.
    @Test
    fun sanitize_staleWeeklyKeyKeepsToday() {
        val staleWeekly = member(
            lifetime = 1_000L,
            todayCount = 106L,
            weekly = 999L,
            weeklyDateKey = "2026-W50"
        )
        val days = mapOf("2026-12-14" to 500L, todayKey to 106L)
        assertEquals(
            mapOf(todayKey to 106L),
            sanitizeGroupMemberDays(days, staleWeekly, today)
        )

        // Fresh weekly aggregate below today (inconsistent
        // row): today still survives, Monday trims.
        val lowWeekly = member(
            lifetime = 1_000L, todayCount = 106L, weekly = 50L
        )
        assertEquals(
            mapOf(todayKey to 106L),
            sanitizeGroupMemberDays(
                mapOf("2026-12-14" to 10L, todayKey to 106L),
                lowWeekly, today
            )
        )

        // Fresh weekly cap above today still caps the leak.
        val freshWeekly = member(
            lifetime = 1_000L, todayCount = 106L, weekly = 200L
        )
        assertEquals(
            mapOf("2026-12-14" to 94L, todayKey to 106L),
            sanitizeGroupMemberDays(days, freshWeekly, today)
        )
    }

    // P2-1 client half: the canonical full-set shape the
    // rules heal accepts — weeklyTargetCount always
    // present (0 = none), period keys omitted for WEEK,
    // present for MONTH.
    @Test
    fun firestoreMap_canonicalTargetShape() {
        val weekMap = GroupRepository.groupFirestoreMapForTest(group())
        assertEquals(0L, weekMap["weeklyTargetCount"])
        assertFalse("targetPeriodKind" in weekMap)
        assertFalse("targetPeriodStartDateKey" in weekMap)
        assertFalse("targetPeriodEndDateKey" in weekMap)

        val monthMap = GroupRepository.groupFirestoreMapForTest(
            group(
                weeklyTargetCount = 115_000L,
                targetPeriodKind = GroupPeriodKind.MONTH
            )
        )
        assertEquals(115_000L, monthMap["weeklyTargetCount"])
        assertEquals("monthly", monthMap["targetPeriodKind"])
    }

    // P3-6 basis: a custom-zikr group's stale weekly
    // target never becomes its effective target (the
    // status line now gates on MAIN_DUROOD the same way).
    @Test
    fun effectiveTarget_customZikrIgnoresStaleWeekly() {
        val zikr = group(
            type = GroupType.CUSTOM_ZIKR,
            zikrName = "Ya Allah",
            weeklyTargetCount = 115_000L
        )
        assertEquals(zikr.targetCount, zikr.effectiveTargetCount)
        val main = group(weeklyTargetCount = 115_000L)
        assertEquals(115_000L, main.effectiveTargetCount)
    }

    // P3-7: heal decision matrix — owner-only mint /
    // regenerate (no squatting), member adopt, deleted-
    // elsewhere multi-member never minted for.
    @Test
    fun legacyCodeHeal_decisionMatrix() {
        fun decide(
            localCodeValid: Boolean = false,
            actorIsCloudMember: Boolean = true,
            actorIsLocalOwner: Boolean = false,
            cloudExists: Boolean = false,
            cloudCodeValid: Boolean = false,
            actorIsCloudOwner: Boolean = false,
            hasPendingCreate: Boolean = false,
            soleCreatorMember: Boolean = false
        ) = GroupRepository.legacyInviteCodeHealDecision(
            localCodeValid, actorIsCloudMember, actorIsLocalOwner,
            cloudExists, cloudCodeValid, actorIsCloudOwner,
            hasPendingCreate, soleCreatorMember
        )
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.NotNeeded,
            decide(localCodeValid = true)
        )
        // Cloud code valid: CLOUD member adopts; a removed
        // member (stale local copy only) is blocked (R19 P2-2).
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.AdoptCloudCode,
            decide(cloudExists = true, cloudCodeValid = true)
        )
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.BlockedNonOwner,
            decide(
                actorIsCloudMember = false,
                cloudExists = true, cloudCodeValid = true
            )
        )
        // Legacy cloud code: cloud owner regenerates only.
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.RegenerateCloudCode,
            decide(cloudExists = true, actorIsCloudOwner = true)
        )
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.BlockedNonOwner,
            decide(cloudExists = true, actorIsLocalOwner = true)
        )
        // No cloud doc: owner mints only with a create owed
        // or as sole creator/member; multi-member missing
        // (deleted elsewhere) and non-owners never mint.
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.MintLocalCode,
            decide(actorIsLocalOwner = true, hasPendingCreate = true)
        )
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.MintLocalCode,
            decide(actorIsLocalOwner = true, soleCreatorMember = true)
        )
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.BlockedCloudMissing,
            decide(actorIsLocalOwner = true)
        )
        assertEquals(
            GroupRepository.LegacyInviteCodeHealDecision.BlockedNonOwner,
            decide(hasPendingCreate = true, soleCreatorMember = true)
        )
    }

    // P3-7: raw-cloud owner/creator formulas mirror the
    // rules (stored owners who are members, else earliest;
    // creator healed to earliest when departed).
    @Test
    fun legacyCodeHeal_rawCloudFormulas() {
        val data = mapOf<String, Any?>(
            "memberIds" to listOf("a", "b", "a", "bad|id"),
            "ownerUserIds" to listOf("gone", "b"),
            "creatorUserId" to "gone"
        )
        assertEquals(listOf("a", "b"), GroupRepository.rawGroupMemberIds(data))
        assertEquals(
            listOf("b"), GroupRepository.rawGroupEffectiveOwnerIds(data)
        )
        assertEquals("a", GroupRepository.rawGroupHealedCreatorId(data))

        val ownerless = mapOf<String, Any?>(
            "memberIds" to listOf("a", "b"),
            "ownerUserIds" to listOf("gone"),
            "creatorUserId" to "b"
        )
        assertEquals(
            listOf("a"), GroupRepository.rawGroupEffectiveOwnerIds(ownerless)
        )
        assertEquals("b", GroupRepository.rawGroupHealedCreatorId(ownerless))
        assertEquals(
            emptyList<String>(),
            GroupRepository.rawGroupEffectiveOwnerIds(null)
        )
    }

    // P3-7 entry point: a legacy 4-char code still decodes
    // from backup into the local registry (the publish
    // heal above is what recovers it, not a decode drop).
    @Test
    fun legacyCode_decodesFromBackupForHeal() {
        val legacy = group().copy(inviteCode = "ABCD")
        val decoded = GroupRepository.decodeGroupFromBackup(
            GroupRepository.encodeGroupForBackup(legacy)
        )
        assertEquals("ABCD", decoded?.inviteCode)
    }
}
