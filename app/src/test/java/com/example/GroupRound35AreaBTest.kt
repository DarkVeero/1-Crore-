package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.groups.ShareInviteOutcome
import com.example.groups.pendingInviteSlotReapable
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.ui.screens.extractCopyableInviteLink
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 35 Area B regression tests.
 * F1) Corrupt pending-delete kind executed as a full
 *     owner DELETE, not a leave.
 * F2) Unrecoverable pending-invite code bricked the
 *     slot forever (no TTL ever reaped it).
 * F3) Preserved-registry store holding invalid JSON
 *     read empty and was removed on write; preserved
 *     entries were invisible while the registry was
 *     blank.
 * F4) Invented recovery values ("true"/"123") replayed
 *     as real intent (pending rename); corrupt
 *     kept-notice stamp silently dropped the notice.
 * F5) Top 3 id allocation overflow / duplicate /
 *     negative mapping edges.
 * F6) preserveCorruptRaw truncation silently cut the
 *     newly appended raw; Float->Long truncated.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound35AreaBTest {

    private lateinit var context: Context
    private val todayKey: String = LocalDate.now().toString()

    private val groupPrefs: SharedPreferences
        get() = context.getSharedPreferences(
            "one_crore_groups_store_prefs", Context.MODE_PRIVATE
        )
    private val invitePrefs: SharedPreferences
        get() = context.getSharedPreferences(
            "pending_invite", Context.MODE_PRIVATE
        )
    private val top3Prefs: SharedPreferences
        get() = context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        GroupRepository.resetForTest(context)
        invitePrefs.edit().clear().commit()
        top3Prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
        invitePrefs.edit().clear().commit()
        top3Prefs.edit().clear().commit()
    }

    private fun member(userId: String) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = 0L,
        todayDateKey = todayKey,
        lifetimeTotalCount = 0L,
        weeklyCount = 0L,
        weeklyDateKey = GroupLogic.currentIsoWeekKey(
            LocalDate.now()
        ),
        updatedAtMillis = 100L,
        joinedAtMillis = 0L
    )

    private fun group(id: String = "grp_r35b") = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "x",
        ownerUserIds = listOf("x"),
        members = listOf(member("x"), member("y")),
        serverTotalCount = 0L,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 1_700_000_100_000L,
        weeklyTargetCount = 100L
    )

    // F1) Only an explicit valid "delete" may delete;
    // every corrupt/unknown kind judges as leave.
    @Test
    fun pendingDeleteKind_onlyExplicitDeleteDeletes() {
        assertFalse(
            GroupRepository.pendingDeleteIsLeaveKind("delete")
        )
        assertTrue(
            GroupRepository.pendingDeleteIsLeaveKind("leave")
        )
        assertTrue(GroupRepository.pendingDeleteIsLeaveKind(""))
        assertTrue(
            GroupRepository.pendingDeleteIsLeaveKind("true")
        )
        assertTrue(
            GroupRepository.pendingDeleteIsLeaveKind("garbage")
        )
        assertEquals(
            "delete",
            GroupRepository.normalizedPendingDeleteKind("delete")
        )
        assertEquals(
            "leave",
            GroupRepository.normalizedPendingDeleteKind("true")
        )
        // Stored kind is always explicit valid.
        GroupRepository.markPendingDeleteKind(
            context, "grp1", "garbage", "userA"
        )
        assertEquals(
            "leave",
            GroupRepository.readPendingDeleteKind(
                context, "grp1", "userA"
            )
        )
        GroupRepository.markPendingDeleteKind(
            context, "grp1", "delete", "userA"
        )
        assertEquals(
            "delete",
            GroupRepository.readPendingDeleteKind(
                context, "grp1", "userA"
            )
        )
        // Present-but-corrupt kind reads absent and
        // judges as leave, never delete.
        groupPrefs.edit()
            .putBoolean("pending_delete_kind_grp1|userA", true)
            .commit()
        val corruptKind = GroupRepository.readPendingDeleteKind(
            context, "grp1", "userA"
        )
        assertEquals("", corruptKind)
        assertTrue(
            GroupRepository.pendingDeleteIsLeaveKind(corruptKind)
        )
    }

    // F2) Unrecoverable invite slot is reapable by
    // stamp; valid other-account protection stands.
    @Test
    fun pendingInviteSlotReapable_pure() {
        val now = 1_700_000_000_000L
        val ttl = PendingInviteStore.PENDING_INVITE_TTL_MILLIS
        // Unrecoverable code, expired stamp: reap.
        assertTrue(
            pendingInviteSlotReapable(
                null, true, now - ttl - 1, now
            )
        )
        // Unrecoverable code, no readable stamp: reap.
        assertTrue(pendingInviteSlotReapable(null, true, 0L, now))
        // Unrecoverable code, fresh stamp: protection
        // window still runs.
        assertFalse(
            pendingInviteSlotReapable(null, true, now, now)
        )
        // Recoverable code, unreadable stamp: peek
        // re-stamps it; not reapable here.
        assertFalse(
            pendingInviteSlotReapable("ABC234", true, 0L, now)
        )
        // Any slot proven expired by its stamp reaps,
        // corrupt binding included.
        assertTrue(
            pendingInviteSlotReapable(
                "ABC234", true, now - ttl - 1, now
            )
        )
        // Future stamp proves expiry (skewed clock).
        assertTrue(
            pendingInviteSlotReapable("ABC234", true, now + 1, now)
        )
    }

    @Test
    fun unrecoverableInviteSlot_reapedBySaveAndPeek() {
        val now = 1_700_000_000_000L
        val ttl = PendingInviteStore.PENDING_INVITE_TTL_MILLIS
        // Multi-element set code + expired stamp: the
        // next tap saves instead of KEPT forever.
        invitePrefs.edit()
            .putStringSet("pending_code", setOf("ABC234", "XYZ789"))
            .putLong("pending_saved_at_millis", now - ttl - 1)
            .putString("pending_bound_user_id", "userA")
            .commit()
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "XYZ789", "userB", now
            )
        )
        // Unrecoverable code + no stamp: save allowed.
        invitePrefs.edit().clear()
            .putStringSet("pending_code", setOf("ABC234", "XYZ789"))
            .putString("pending_bound_user_id", "userA")
            .commit()
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "XYZ789", "userB", now
            )
        )
        // Unrecoverable code + fresh stamp: kept until
        // the TTL ends, then reaped.
        invitePrefs.edit().clear()
            .putStringSet("pending_code", setOf("ABC234", "XYZ789"))
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "userA")
            .commit()
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "userB", now + 1
            )
        )
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "XYZ789", "userB", now + ttl + 1
            )
        )
        // Peek reaps an expired unrecoverable slot.
        invitePrefs.edit().clear()
            .putStringSet("pending_code", setOf("ABC234", "XYZ789"))
            .putLong("pending_saved_at_millis", now - ttl - 1)
            .putString("pending_bound_user_id", "userA")
            .commit()
        assertNull(PendingInviteStore.peek(context, "userB", now))
        assertFalse(invitePrefs.contains("pending_code"))
        // Valid code, corrupt binding, expired stamp:
        // save reaps instead of KEPT forever.
        invitePrefs.edit().clear()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now - ttl - 1)
            .putStringSet(
                "pending_bound_user_id", setOf("a", "b")
            )
            .commit()
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(
                context, "XYZ789", "userB", now
            )
        )
        // Valid other-account invite, fresh: protection
        // unchanged.
        invitePrefs.edit().clear()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "userA")
            .commit()
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "userB", now + 1
            )
        )
        assertEquals(
            "ABC234",
            invitePrefs.getString("pending_code", null)
        )
    }

    // F3) Invalid-JSON preserved store survives writes;
    // decodable preserved group visible with a blank
    // registry.
    @Test
    fun preservedStore_invalidJsonNeverDroppedOnWrite() {
        groupPrefs.edit()
            .putString(
                "groups_registry_preserved_raw",
                "not json {{{ preserved-group"
            )
            .commit()
        // Read with a blank registry reconciles instead
        // of skipping; the raw is not removed.
        assertTrue(
            GroupRepository.snapshotLocalGroups(context)
                .isEmpty()
        )
        assertTrue(
            groupPrefs.getString(
                "groups_registry_preserved_raw", ""
            ).orEmpty().contains("preserved-group")
        )
        val live = group()
        GroupRepository.restoreLocalGroupsSnapshot(
            context, mapOf(live.id to live)
        )
        assertEquals(
            setOf(live.id),
            GroupRepository.snapshotLocalGroups(context).keys
        )
        val registryRaw = groupPrefs.getString(
            "groups_registry_json", ""
        ).orEmpty()
        val preservedRaw = groupPrefs.getString(
            "groups_registry_preserved_raw", ""
        ).orEmpty()
        assertTrue(
            registryRaw.contains("preserved-group") ||
                preservedRaw.contains("preserved-group")
        )
    }

    @Test
    fun preservedDecodableGroup_visibleWhenRegistryBlank() {
        val preserved = group("grp_preserved")
        val entry = GroupRepository
            .encodeGroupForBackup(preserved).toString()
        groupPrefs.edit()
            .remove("groups_registry_json")
            .putString(
                "groups_registry_preserved_raw",
                JSONArray(listOf(entry)).toString()
            )
            .commit()
        assertEquals(
            setOf("grp_preserved"),
            GroupRepository.snapshotLocalGroups(context).keys
        )
    }

    // F4) Number/Boolean never invent a String; rename
    // replay validates the sane shape; corrupt
    // kept-notice stamp does not drop the notice.
    @Test
    fun stringRecovery_neverInventsFromNumberOrBoolean() {
        groupPrefs.edit()
            .putBoolean("pending_rename_name_grp1|userA", true)
            .putInt("pending_rename_name_grp2|userA", 123)
            .putStringSet(
                "pending_rename_name_grp3|userA",
                setOf("Halqa")
            )
            .commit()
        assertNull(
            groupPrefs.safeGetStringPreserving(
                "pending_rename_name_grp1|userA", null
            )
        )
        assertEquals(
            "true",
            groupPrefs.getString(
                "pending_rename_name_grp1|userA#corrupt_raw",
                null
            )
        )
        assertNull(
            groupPrefs.safeGetStringPreserving(
                "pending_rename_name_grp2|userA", null
            )
        )
        assertEquals(
            "123",
            groupPrefs.getString(
                "pending_rename_name_grp2|userA#corrupt_raw",
                null
            )
        )
        // A one-element set holding a genuine String
        // still recovers.
        assertEquals(
            "Halqa",
            groupPrefs.safeGetStringPreserving(
                "pending_rename_name_grp3|userA", null
            )
        )
    }

    @Test
    fun pendingRenameReplayName_saneShapeOnly() {
        assertEquals(
            "Halqa",
            GroupRepository.pendingRenameReplayName(" Halqa ")
        )
        assertEquals(
            "123",
            GroupRepository.pendingRenameReplayName("123")
        )
        assertNull(GroupRepository.pendingRenameReplayName(null))
        assertNull(GroupRepository.pendingRenameReplayName("  "))
        // Round 36 Area B F1: cap aligned to 80
        // (canonicalGroupName + rules) — 61..80 is a
        // valid group name; 81 is corrupt.
        assertEquals(
            "x".repeat(61),
            GroupRepository.pendingRenameReplayName(
                "x".repeat(61)
            )
        )
        assertNull(
            GroupRepository.pendingRenameReplayName(
                "x".repeat(81)
            )
        )
        assertNull(
            GroupRepository.pendingRenameReplayName("a\u0001b")
        )
    }

    @Test
    fun keptNotice_corruptStampNotSilentlyDropped() {
        val now = 1_700_000_000_000L
        // Legacy slot, corrupt stamp type.
        invitePrefs.edit()
            .putString("kept_notice_code", "ABC234")
            .putString("kept_notice_user_id", "userA")
            .putBoolean("kept_notice_at_millis", true)
            .commit()
        assertEquals(
            "ABC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        // Entries set, unparseable stamp inside entry.
        invitePrefs.edit().clear()
            .putStringSet(
                "kept_notice_entries",
                setOf("XYZ789|userA|garbage")
            )
            .commit()
        assertEquals(
            "XYZ789",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        // Legacy slot, corrupt owner: hidden, not
        // claimable by the next account.
        invitePrefs.edit().clear()
            .putString("kept_notice_code", "ABC234")
            .putBoolean("kept_notice_user_id", true)
            .putLong("kept_notice_at_millis", now)
            .commit()
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now + 1
            )
        )
    }

    // F5) Top 3 counter bound/wrap and mapping
    // validation.
    @Test
    fun top3Offset_boundedWrap() {
        assertEquals(
            5,
            GroupWeeklyTop3Worker.nextTop3NotificationOffset(
                4, setOf(1, 2)
            )
        )
        assertEquals(
            4,
            GroupWeeklyTop3Worker.nextTop3NotificationOffset(
                0, setOf(1, 3)
            )
        )
        // Corrupt counter at Int.MAX_VALUE wraps to the
        // smallest unused offset, never negative.
        assertEquals(
            2,
            GroupWeeklyTop3Worker.nextTop3NotificationOffset(
                Int.MAX_VALUE, setOf(1, 3)
            )
        )
        assertEquals(
            1,
            GroupWeeklyTop3Worker.nextTop3NotificationOffset(
                Int.MAX_VALUE, emptySet()
            )
        )
        assertTrue(
            GroupWeeklyTop3Worker.isValidTop3AllocatedId(
                GroupWeeklyTop3Worker.TOP3_ID_BASE + 1,
                listOf(GroupWeeklyTop3Worker.TOP3_ID_BASE + 2)
            )
        )
        assertFalse(
            GroupWeeklyTop3Worker.isValidTop3AllocatedId(
                -5, emptyList()
            )
        )
        assertFalse(
            GroupWeeklyTop3Worker.isValidTop3AllocatedId(
                GroupWeeklyTop3Worker.TOP3_ID_BASE + 1,
                listOf(GroupWeeklyTop3Worker.TOP3_ID_BASE + 1)
            )
        )
    }

    @Test
    fun top3Id_corruptCounterAndMappingsReallocate() {
        val base = GroupWeeklyTop3Worker.TOP3_ID_BASE
        // Counter at Int.MAX_VALUE with offset 1 live:
        // wraps to offset 2, positive, no collision.
        top3Prefs.edit()
            .putInt(
                "group_top3_notification_id_a_grpOld_2026-W49",
                base + 1
            )
            .putInt(
                "group_top3_notification_counter",
                Int.MAX_VALUE
            )
            .commit()
        assertEquals(
            base + 2,
            GroupWeeklyTop3Worker.top3NotificationIdFor(
                context, "grp1", "2026-W50", "a"
            )
        )
        // Duplicate mapping reallocates instead of
        // replacing the other tray item.
        top3Prefs.edit()
            .putInt(
                "group_top3_notification_id_a_grpDup_2026-W50",
                base + 1
            )
            .commit()
        val reallocated = GroupWeeklyTop3Worker
            .top3NotificationIdFor(
                context, "grpDup", "2026-W50", "a"
            )
        assertTrue(reallocated > base)
        assertFalse(reallocated == base + 1)
        // Negative mapping reallocates in range.
        top3Prefs.edit()
            .putInt(
                "group_top3_notification_id_a_grpNeg_2026-W50",
                -12345
            )
            .commit()
        val negFixed = GroupWeeklyTop3Worker
            .top3NotificationIdFor(
                context, "grpNeg", "2026-W50", "a"
            )
        assertTrue(negFixed > base)
    }

    // F6) Preserved raw is never silently truncated;
    // Float recovers only when lossless.
    @Test
    fun preserveCorruptRaw_newestIntactAcrossChunks() {
        val big = "x".repeat(300_000)
        groupPrefs.preserveCorruptRaw("big_key", big)
        assertEquals(
            big,
            groupPrefs.readPreservedCorruptRaw("big_key")
        )
        // Appending near the budget drops oldest
        // entries first; the newest stays verbatim.
        val oldEntry = "o".repeat(1_500_000)
        val newEntry = "n".repeat(1_500_000)
        groupPrefs.preserveCorruptRaw("append_key", oldEntry)
        groupPrefs.preserveCorruptRaw("append_key", newEntry)
        val preserved = groupPrefs
            .readPreservedCorruptRaw("append_key").orEmpty()
        assertTrue(preserved.endsWith(newEntry))
        assertTrue(
            preserved.length <=
                CORRUPT_RAW_CHUNK_CHARS * CORRUPT_RAW_MAX_CHUNKS
        )
    }

    @Test
    fun floatRecovery_onlyWhenLossless() {
        groupPrefs.edit()
            .putFloat("stamp_key", 1.9f)
            .putFloat("counter_key", 2.0f)
            .commit()
        assertEquals(
            0L,
            groupPrefs.safeGetLongPreserving("stamp_key", 0L)
        )
        assertEquals(
            "1.9",
            groupPrefs.getString("stamp_key#corrupt_raw", null)
        )
        assertEquals(
            2,
            groupPrefs.safeGetIntPreserving("counter_key", 0)
        )
    }

    // Khas owner rule pin: copy tap copies the FULL
    // invite link, proven-published only, exact code
    // only; nothing copies otherwise.
    @Test
    fun copyInviteLink_fullLinkProvenPublishedExactOnly() {
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            extractCopyableInviteLink("ABC234")
        )
        assertNull(extractCopyableInviteLink("abc234"))
        assertNull(extractCopyableInviteLink(" ABC234"))
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = false,
                publishOutcome = ShareInviteOutcome.Published
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome = ShareInviteOutcome.Unpublished
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedCollision,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome =
                    ShareInviteOutcome.BlockedCollision
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedNotMember,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome =
                    ShareInviteOutcome.BlockedNotMember
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome = null
            )
        )
    }
}
