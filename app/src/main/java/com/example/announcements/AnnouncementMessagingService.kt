package com.example.announcements

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.sync.SyncWorker
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneOffset

/**
 * Round 17 Area C (P3): the retract id is the first NON-BLANK
 * alias. The old `data["announcementId"] ?: data["id"]` let a
 * present-but-blank announcementId shadow a real id, so the
 * delete/pause retract was silently dropped.
 */
internal fun fcmRetractAnnouncementId(data: Map<String, String>): String =
    // Round 37 Area C (F4): an id past the uniform
    // bound names nothing this phone ever showed or
    // stored (the parser rejects it), so there is
    // nothing to retract — and no mega tombstone /
    // tray-cancel identity to mint from it.
    // Round 40 Area C (NEW6): the first STORABLE
    // alias wins — an invalid primary ("a/b") no
    // longer shadows a valid "id" beside it and
    // loses the retract. Invalid-form ids alone
    // still retract nothing (Round 39 F3).
    firstStorableAnnouncementId(
        data["announcementId"], data["id"],
        data["announcement_id"], data["docId"],
        data["documentId"], data["announcementID"]
    ).orEmpty()

/** Round 42 Area C (F17): delete/pause type forms —
 * type/event/action, hyphen/space/case variants.
 * Only explicit retract words match; a button
 * action (link/share/update) never retracts. */
// Round 54 Area C (F15): ONE FCM type
// normalisation — camelCase and dot
// forms ("announcementDeleted",
// "announcement.deleted",
// "pausedAnnouncement") name the same
// event as the snake_case form.
internal fun normalizeFcmTypeForm(
    raw: String
): String = raw.trim()
    .replace(
        Regex("(?<=[a-z0-9])(?=[A-Z])"), "_"
    )
    .replace(
        Regex("(?<=[A-Z])(?=[A-Z][a-z])"), "_"
    )
    .lowercase()
    .replace('-', '_').replace(' ', '_')
    .replace('.', '_').replace('/', '_')
    // Round 55 Area C (F14):
    // "announcement:deleted" names the
    // same event as the snake_case form.
    .replace(':', '_')
    // Round 56 Area C (F14): | # ; are
    // the same separator
    // ("announcement|deleted").
    .replace('|', '_').replace('#', '_')
    .replace(';', '_')
    // Round 57 Area C (F14): backslash,
    // plus, equals, at, comma, tilde and
    // parentheses are the same separator
    // ("announcement\\deleted",
    // "announcement+deleted", ...).
    .replace('\\', '_').replace('+', '_')
    .replace('=', '_').replace('@', '_')
    .replace(',', '_').replace('~', '_')
    .replace('(', '_').replace(')', '_')
    // Round 58 Area C (F3): ! $ % ^ & *
    // [ ] { } < > ? are the same
    // separator ("announcement!deleted",
    // "announcement[deleted]", ...).
    .replace('!', '_').replace('$', '_')
    .replace('%', '_').replace('^', '_')
    .replace('&', '_').replace('*', '_')
    .replace('[', '_').replace(']', '_')
    .replace('{', '_').replace('}', '_')
    .replace('<', '_').replace('>', '_')
    .replace('?', '_')
    // Round 59 Area C (F3): quote,
    // apostrophe and backtick are the
    // same separator
    // ("announcement\"deleted").
    .replace('"', '_').replace('\'', '_')
    .replace('`', '_')
    // Round 60 Area C (F3): NBSP,
    // fullwidth underscore (FF3F) and
    // ・ (30FB) are the same separator
    // ("announcement\u00A0deleted").
    .replace('\u00A0', '_')
    .replace('\uFF3F', '_')
    .replace('\u30FB', '_')
    // Round 61 Area C (F3): ideographic
    // space (3000), halfwidth middle
    // dot (FF65), middle dot (00B7)
    // and the dash family 2010-2015
    // are the same separator
    // ("announcement\u3000deleted").
    .replace('\u3000', '_')
    .replace('\uFF65', '_')
    .replace('\u00B7', '_')
    .replace('\u2010', '_')
    .replace('\u2011', '_')
    .replace('\u2012', '_')
    .replace('\u2013', '_')
    .replace('\u2014', '_')
    .replace('\u2015', '_')
    // Round 62 Area C (F3): the
    // unicode spaces 2000-200A /
    // 202F / 2007 / 205F, soft
    // hyphen (00AD), minus (2212),
    // fullwidth hyphen/slash/dot
    // (FF0D/FF0F/FF0E), fraction
    // slash (2044), division slash
    // (2215), one dot leader (2024)
    // and ideographic full stop
    // (3002) are the same separator
    // ("announcement\u202Fdeleted").
    .replace('\u2000', '_')
    .replace('\u2001', '_')
    .replace('\u2002', '_')
    .replace('\u2003', '_')
    .replace('\u2004', '_')
    .replace('\u2005', '_')
    .replace('\u2006', '_')
    .replace('\u2007', '_')
    .replace('\u2008', '_')
    .replace('\u2009', '_')
    .replace('\u200A', '_')
    .replace('\u202F', '_')
    .replace('\u205F', '_')
    .replace('\u00AD', '_')
    .replace('\u2212', '_')
    .replace('\uFF0D', '_')
    .replace('\uFF0F', '_')
    .replace('\u2044', '_')
    .replace('\u2215', '_')
    .replace('\u2024', '_')
    .replace('\uFF0E', '_')
    .replace('\u3002', '_')
    // Round 63 Area C (F3): ogham /
    // line+paragraph separators,
    // ideographic comma and the
    // fullwidth ! ? : ; , | \\ twins,
    // bullet / ellipsis and the Urdu
    // ؟ ، are the same separator.
    .replace('\u1680', '_')
    .replace('\u2028', '_')
    .replace('\u2029', '_')
    .replace('\u3001', '_')
    .replace('\uFF01', '_')
    .replace('\uFF1F', '_')
    .replace('\uFF1A', '_')
    .replace('\uFF1B', '_')
    .replace('\uFF0C', '_')
    .replace('\uFF5C', '_')
    .replace('\uFF3C', '_')
    .replace('\u2022', '_')
    .replace('\u2026', '_')
    .replace('\u061F', '_')
    .replace('\u060C', '_')
    // Round 64 Area C (F2): the
    // remaining fullwidth twins
    // ＄％＞＆＊＋＝＠［］｛｝～｀
    // are the same separator.
    .replace('\uFF04', '_')
    .replace('\uFF05', '_')
    .replace('\uFF3E', '_')
    .replace('\uFF06', '_')
    .replace('\uFF0A', '_')
    .replace('\uFF0B', '_')
    .replace('\uFF1D', '_')
    .replace('\uFF20', '_')
    .replace('\uFF3B', '_')
    .replace('\uFF3D', '_')
    .replace('\uFF5B', '_')
    .replace('\uFF5D', '_')
    .replace('\uFF5E', '_')
    .replace('\uFF40', '_')
    .replace(Regex("_+"), "_")
    .trim('_')

internal fun fcmRetractKind(
    data: Map<String, String>
): String? {
    // Round 58 Area C (F3): kind /
    // command / operation / op / method
    // carry the form like type/event/
    // action.
    val forms = listOf(
        "type", "event", "action", "kind",
        "command", "operation", "op",
        "method",
        // Round 59 Area C (F3):
        // event_type / message_type /
        // action_type / intent carry
        // the form too (camel twins).
        "event_type", "eventType",
        "message_type", "messageType",
        "action_type", "actionType",
        "intent",
        // Round 60 Area C (F3):
        // eventName / messageName /
        // notification_type / push_type /
        // msg_type / request_type carry
        // the form too (camel twins).
        "eventName", "event_name",
        "messageName", "message_name",
        "notification_type",
        "notificationType", "push_type",
        "pushType", "msg_type", "msgType",
        "request_type", "requestType",
        // Round 61 Area C (F3):
        // command_type / op_type /
        // payload_type carry the form
        // too (camel twins).
        "command_type", "commandType",
        "op_type", "opType",
        "payload_type", "payloadType",
        // Round 62 Area C (F3):
        // operation_type /
        // instruction_type / task_type
        // carry the form too (camel
        // twins).
        "operation_type", "operationType",
        "instruction_type",
        "instructionType", "task_type",
        "taskType",
        // Round 64 Area C (F2):
        // job_type / event_kind /
        // message_kind / action_name /
        // command_name carry the form
        // too (camel twins).
        "job_type", "jobType",
        "event_kind", "eventKind",
        "message_kind", "messageKind",
        "action_name", "actionName",
        "command_name", "commandName"
    )
        .mapNotNull { data[it] }
        .map { normalizeFcmTypeForm(it) }
    return when {
        forms.any {
            it in setOf(
                "announcement_deleted",
                "announcement_delete", "delete_announcement",
                "deleted", "delete", "retract",
                "announcement_retracted",
                // Round 52 Area C (fresh hunt):
                // sender-variant retract names —
                // the announcement must disappear
                // under every one of them.
                "deleted_announcement", "retracted",
                "announcement_removed", "unpublished",
                // Round 54 Area C (F15): remove /
                // unpublish / withdrawn /
                // retract_announcement forms.
                "remove", "announcement_remove",
                "remove_announcement", "unpublish",
                "withdrawn", "announcement_withdrawn",
                "withdraw_announcement",
                "retract_announcement",
                // Round 55 Area C (F14).
                "announcement_removal", "withdraw",
                "unpublish_announcement",
                "announcement_unpublish",
                // Round 56 Area C (F14):
                // cancel / recall forms delete.
                "cancel", "cancelled", "canceled",
                "announcement_cancelled",
                "announcement_canceled",
                "announcement_cancel",
                "cancel_announcement",
                "recall", "recalled",
                "announcement_recalled",
                "announcement_recall",
                "recall_announcement",
                // Round 57 Area C (F14):
                // archive / revoke / expire /
                // void forms delete.
                // deactivate deliberately
                // NOT added — owner decision
                // pending.
                "archive", "archived",
                "announcement_archived",
                "announcement_archive",
                "archive_announcement",
                "revoke", "revoked",
                "announcement_revoked",
                "announcement_revoke",
                "revoke_announcement",
                "expire", "expired",
                "announcement_expired",
                "announcement_expire",
                "expire_announcement",
                "void", "voided",
                "announcement_voided",
                "announcement_void",
                "void_announcement",
                // Round 58 Area C (F3): erase /
                // purge / destroy / takedown /
                // take_down / unpost / annul /
                // invalidate forms delete,
                // announcement twins included.
                // deactivate stays OUT — owner
                // decision pending.
                "erase", "erased",
                "announcement_erased",
                "announcement_erase",
                "erase_announcement",
                "purge", "purged",
                "announcement_purged",
                "announcement_purge",
                "purge_announcement",
                "destroy", "destroyed",
                "announcement_destroyed",
                "announcement_destroy",
                "destroy_announcement",
                "takedown", "take_down",
                "announcement_takedown",
                "announcement_take_down",
                "takedown_announcement",
                "take_down_announcement",
                "unpost", "unposted",
                "announcement_unposted",
                "announcement_unpost",
                "unpost_announcement",
                "annul", "annulled",
                "announcement_annulled",
                "announcement_annul",
                "annul_announcement",
                "invalidate", "invalidated",
                "announcement_invalidated",
                "announcement_invalidate",
                "invalidate_announcement",
                // Round 59 Area C (F3):
                // trash / discard / drop /
                // kill / terminate / clear /
                // wipe / scrub / flush forms
                // delete, announcement twins
                // included. deactivate stays
                // OUT — owner decision.
                "trash", "trashed",
                "announcement_trashed", "announcement_trash",
                "trash_announcement", "discard",
                "discarded", "announcement_discarded",
                "announcement_discard", "discard_announcement",
                "drop", "dropped",
                "announcement_dropped", "announcement_drop",
                "drop_announcement", "kill",
                "killed", "announcement_killed",
                "announcement_kill", "kill_announcement",
                "terminate", "terminated",
                "announcement_terminated", "announcement_terminate",
                "terminate_announcement", "clear",
                "cleared", "announcement_cleared",
                "announcement_clear", "clear_announcement",
                "wipe", "wiped",
                "announcement_wiped", "announcement_wipe",
                "wipe_announcement", "scrub",
                "scrubbed", "announcement_scrubbed",
                "announcement_scrub", "scrub_announcement",
                "flush", "flushed",
                "announcement_flushed", "announcement_flush",
                "flush_announcement",
                // Round 60 Area C (F3):
                // obliterate / shred / dispose /
                // eliminate / expunge /
                // rescind / retire / sunset /
                // unlist / delist / ban forms
                // delete, announcement twins
                // included. deactivate stays
                // OUT — owner decision.
                "obliterate", "obliterated", "announcement_obliterated",
                "announcement_obliterate", "obliterate_announcement", "shred",
                "shredded", "announcement_shredded", "announcement_shred",
                "shred_announcement", "dispose", "disposed",
                "announcement_disposed", "announcement_dispose", "dispose_announcement",
                "eliminate", "eliminated", "announcement_eliminated",
                "announcement_eliminate", "eliminate_announcement", "expunge",
                "expunged", "announcement_expunged", "announcement_expunge",
                "expunge_announcement", "rescind", "rescinded",
                "announcement_rescinded", "announcement_rescind", "rescind_announcement",
                "retire", "retired", "announcement_retired",
                "announcement_retire", "retire_announcement", "sunset",
                "announcement_sunset", "sunset_announcement", "unlist",
                "unlisted", "announcement_unlisted", "announcement_unlist",
                "unlist_announcement", "delist", "delisted",
                "announcement_delisted", "announcement_delist", "delist_announcement",
                "ban", "banned", "announcement_banned",
                "announcement_ban", "ban_announcement",
                // Round 61 Area C (F3):
                // annihilate / demolish /
                // raze / efface forms delete,
                // announcement twins too.
                // deactivate stays OUT —
                // owner decision.
                "annihilate", "annihilated", "announcement_annihilated",
                "announcement_annihilate", "annihilate_announcement", "demolish",
                "demolished", "announcement_demolished", "announcement_demolish",
                "demolish_announcement", "raze", "razed",
                "announcement_razed", "announcement_raze", "raze_announcement",
                "efface", "effaced", "announcement_effaced",
                "announcement_efface", "efface_announcement",
                // Round 62 Area C (F3):
                // eradicate / exterminate /
                // vaporize / scrap / nuke
                // forms delete, announcement
                // twins too. deactivate
                // stays OUT — owner
                // decision.
                "eradicate", "eradicated", "announcement_eradicated",
                "announcement_eradicate", "eradicate_announcement", "exterminate",
                "exterminated", "announcement_exterminated", "announcement_exterminate",
                "exterminate_announcement", "vaporize", "vaporized",
                "announcement_vaporized", "announcement_vaporize", "vaporize_announcement",
                "scrap", "scrapped", "announcement_scrapped",
                "announcement_scrap", "scrap_announcement", "nuke",
                "nuked", "announcement_nuked", "announcement_nuke",
                "nuke_announcement",
                // Round 63 Area C (F3):
                // vaporise / incinerate /
                // disintegrate / pulverize /
                // atomize forms delete,
                // announcement twins too.
                // deactivate stays OUT —
                // owner decision.
                "vaporise", "vaporised", "announcement_vaporised",
                "announcement_vaporise", "vaporise_announcement", "incinerate",
                "incinerated", "announcement_incinerated", "announcement_incinerate",
                "incinerate_announcement", "disintegrate", "disintegrated",
                "announcement_disintegrated", "announcement_disintegrate", "disintegrate_announcement",
                "pulverize", "pulverized", "announcement_pulverized",
                "announcement_pulverize", "pulverize_announcement", "atomize",
                "atomized", "announcement_atomized", "announcement_atomize",
                "atomize_announcement",
                // Round 64 Area C (F2):
                // pulverise / atomise
                // (British) forms delete,
                // announcement twins too.
                // deactivate stays OUT —
                // owner decision.
                "pulverise", "pulverised", "announcement_pulverised",
                "announcement_pulverise", "pulverise_announcement", "atomise",
                "atomised", "announcement_atomised", "announcement_atomise",
                "atomise_announcement"
            )
        } -> "deleted"
        forms.any {
            it in setOf(
                "announcement_paused",
                "announcement_pause", "pause_announcement",
                "paused", "pause",
                // Round 54 Area C (F15).
                "paused_announcement",
                // Round 56 Area C (F14):
                // hide / suspend forms pause.
                "hide", "hidden",
                "announcement_hidden",
                "announcement_hide",
                "hide_announcement",
                "suspend", "suspended",
                "announcement_suspended",
                "announcement_suspend",
                "suspend_announcement",
                // Round 57 Area C (F14):
                // disable / freeze / on_hold
                // forms pause, like hide /
                // suspend.
                "disable", "disabled",
                "announcement_disabled",
                "announcement_disable",
                "disable_announcement",
                "freeze", "frozen",
                "announcement_frozen",
                "announcement_freeze",
                "freeze_announcement",
                "on_hold", "announcement_on_hold",
                "on_hold_announcement",
                "hold", "announcement_hold",
                "hold_announcement",
                // Round 58 Area C (F3): mute /
                // halt / shelve / snooze /
                // block / lock forms pause,
                // announcement twins included.
                "mute", "muted",
                "announcement_muted",
                "announcement_mute",
                "mute_announcement",
                "halt", "halted",
                "announcement_halted",
                "announcement_halt",
                "halt_announcement",
                "shelve", "shelved",
                "announcement_shelved",
                "announcement_shelve",
                "shelve_announcement",
                "snooze", "snoozed",
                "announcement_snoozed",
                "announcement_snooze",
                "snooze_announcement",
                "block", "blocked",
                "announcement_blocked",
                "announcement_block",
                "block_announcement",
                "lock", "locked",
                "announcement_locked",
                "announcement_lock",
                "lock_announcement",
                // Round 59 Area C (F3):
                // postpone / defer / delay /
                // standby forms pause,
                // announcement twins too.
                "postpone", "postponed",
                "announcement_postponed", "announcement_postpone",
                "postpone_announcement", "defer",
                "deferred", "announcement_deferred",
                "announcement_defer", "defer_announcement",
                "delay", "delayed",
                "announcement_delayed", "announcement_delay",
                "delay_announcement",
                "standby", "announcement_standby",
                "standby_announcement",
                // Round 60 Area C (F3): stop /
                // suppress / park / tabled /
                // dormant forms pause,
                // announcement twins too.
                "stop", "stopped", "announcement_stopped",
                "announcement_stop", "stop_announcement", "suppress",
                "suppressed", "announcement_suppressed", "announcement_suppress",
                "suppress_announcement", "park", "parked",
                "announcement_parked", "announcement_park", "park_announcement",
                "tabled", "announcement_tabled", "tabled_announcement",
                "dormant", "announcement_dormant", "dormant_announcement",
                // Round 61 Area C (F3):
                // inactive / hibernate /
                // cease forms pause,
                // announcement twins too.
                "hibernate", "hibernated", "announcement_hibernated",
                "announcement_hibernate", "hibernate_announcement", "cease",
                "ceased", "announcement_ceased", "announcement_cease",
                "cease_announcement", "inactive", "announcement_inactive",
                "inactive_announcement",
                // Round 62 Area C (F3):
                // mothball forms pause,
                // announcement twins too.
                "mothball", "mothballed", "announcement_mothballed",
                "announcement_mothball", "mothball_announcement"
            )
        } -> "paused"
        else -> null
    }
}

/**
 * Round 32 Area C (P4-3): the sync piggyback flag, judged
 * like every sibling FCM field (type is trimmed +
 * case-insensitive since Round 31) — " TRUE " / "True"
 * from a sender variant silently skipped the sync wake.
 */
internal fun fcmSyncRequested(data: Map<String, String>): Boolean =
    // Round 54 Area C (F15): sync_now /
    // sync_requested flag keys, and a
    // sync type/event/action form.
    // Round 58 Area C (F3): the sync form
    // reads kind/command/operation/op/
    // method like the retract form.
    listOf(
        "type", "event", "action", "kind",
        "command", "operation", "op",
        "method",
        // Round 59 Area C (F3): the
        // event_type / message_type /
        // action_type / intent keys.
        "event_type", "eventType",
        "message_type", "messageType",
        "action_type", "actionType",
        "intent",
        // Round 60 Area C (F3):
        // eventName / messageName /
        // notification_type / push_type /
        // msg_type / request_type carry
        // the form too (camel twins).
        "eventName", "event_name",
        "messageName", "message_name",
        "notification_type",
        "notificationType", "push_type",
        "pushType", "msg_type", "msgType",
        "request_type", "requestType",
        // Round 61 Area C (F3):
        // command_type / op_type /
        // payload_type carry the form
        // too (camel twins).
        "command_type", "commandType",
        "op_type", "opType",
        "payload_type", "payloadType",
        // Round 62 Area C (F3):
        // operation_type /
        // instruction_type / task_type
        // carry the form too (camel
        // twins).
        "operation_type", "operationType",
        "instruction_type",
        "instructionType", "task_type",
        "taskType",
        // Round 64 Area C (F2):
        // job_type / event_kind /
        // message_kind / action_name /
        // command_name carry the form
        // too (camel twins).
        "job_type", "jobType",
        "event_kind", "eventKind",
        "message_kind", "messageKind",
        "action_name", "actionName",
        "command_name", "commandName"
    )
        .mapNotNull { data[it] }
        .any {
            normalizeFcmTypeForm(it) in setOf(
                "sync_now", "sync_requested",
                "sync",
                // Round 55 Area C (F14):
                // request_sync / force_sync /
                // sync-request forms.
                "request_sync", "force_sync",
                "sync_request",
                // Round 56 Area C (F14):
                // trigger_sync / resync /
                // start_sync (syncRequest
                // already normalises to
                // sync_request above).
                "trigger_sync", "resync",
                "start_sync",
                // Round 57 Area C (F14):
                // refresh / reload / fetch /
                // update / sync_data /
                // data_sync / force_refresh
                // wake a sync like sync_now.
                "refresh", "reload", "fetch",
                "update", "sync_data",
                "data_sync", "force_refresh",
                "refresh_data", "data_refresh",
                // Round 58 Area C (F3):
                // full_sync / manual_sync /
                // sync_all / pull / download /
                // poll / wake wake a sync.
                "full_sync", "manual_sync",
                "sync_all", "pull", "download",
                "poll", "wake",
                // Round 59 Area C (F3):
                // fetch_all / refresh_all /
                // update_all / check_updates /
                // reload_data / force_update /
                // hard_sync wake a sync.
                "fetch_all", "refresh_all",
                "update_all", "check_updates",
                "reload_data", "force_update",
                "hard_sync",
                // Round 60 Area C (F3):
                // sync_everything / pull_all /
                // download_all / fetch_updates /
                // refresh_now / update_now /
                // force_fetch / full_refresh /
                // deep_sync wake a sync.
                "sync_everything", "pull_all",
                "download_all", "fetch_updates",
                "refresh_now", "update_now",
                "force_fetch", "full_refresh",
                "deep_sync",
                // Round 61 Area C (F3):
                // reload_all / pull_updates /
                // get_updates / hard_refresh
                // wake a sync.
                "reload_all", "pull_updates",
                "get_updates", "hard_refresh",
                // Round 62 Area C (F3):
                // sync_latest / pull_latest /
                // refresh_latest /
                // fetch_latest /
                // check_for_updates wake a
                // sync.
                "sync_latest", "pull_latest",
                "refresh_latest",
                "fetch_latest",
                "check_for_updates",
                // Round 63 Area C (F3):
                // pull_data / update_data /
                // fetch_data /
                // download_data wake a
                // sync.
                "pull_data", "update_data",
                "fetch_data",
                "download_data",
                // Round 64 Area C (F2):
                // get_data / load_data /
                // data_pull wake a sync
                // (fetch / update /
                // download already do).
                "get_data", "load_data",
                "data_pull"
            )
        } ||
    listOf(
        "sync", "syncRequested", "requestSync",
        "sync_now", "sync_requested", "syncNow",
        // Round 55 Area C (F14).
        "request_sync", "force_sync",
        "forceSync", "sync_request",
        // Round 56 Area C (F14): the flag
        // keys beside the type forms.
        "syncRequest", "trigger_sync",
        "triggerSync", "resync",
        "start_sync", "startSync",
        // Round 57 Area C (F14): the flag
        // keys beside the type forms.
        "refresh", "reload", "fetch",
        "update", "sync_data", "syncData",
        "data_sync", "dataSync",
        "force_refresh", "forceRefresh",
        // Round 58 Area C (F3): the flag
        // keys beside the type forms.
        "full_sync", "fullSync",
        "manual_sync", "manualSync",
        "sync_all", "syncAll", "pull",
        "download", "poll", "wake",
        // Round 59 Area C (F3): the flag
        // keys beside the type forms.
        "fetch_all", "fetchAll",
        "refresh_all", "refreshAll",
        "update_all", "updateAll",
        "check_updates", "checkUpdates",
        "reload_data", "reloadData",
        "force_update", "forceUpdate",
        "hard_sync", "hardSync",
        // Round 60 Area C (F3): the flag
        // keys beside the type forms.
        "sync_everything", "syncEverything",
        "pull_all", "pullAll",
        "download_all", "downloadAll",
        "fetch_updates", "fetchUpdates",
        "refresh_now", "refreshNow",
        "update_now", "updateNow",
        "force_fetch", "forceFetch",
        "full_refresh", "fullRefresh",
        "deep_sync", "deepSync",
        // Round 61 Area C (F3): the flag
        // keys beside the type forms.
        "reload_all", "reloadAll",
        "pull_updates", "pullUpdates",
        "get_updates", "getUpdates",
        "hard_refresh", "hardRefresh",
        // Round 62 Area C (F3): the flag
        // keys beside the type forms.
        "sync_latest", "syncLatest",
        "pull_latest", "pullLatest",
        "refresh_latest", "refreshLatest",
        "fetch_latest", "fetchLatest",
        "check_for_updates",
        "checkForUpdates",
        // Round 63 Area C (F3): the flag
        // keys beside the type forms.
        "pull_data", "pullData",
        "update_data", "updateData",
        "fetch_data", "fetchData",
        "download_data", "downloadData",
        // Round 64 Area C (F2): the flag
        // keys beside the type forms.
        "get_data", "getData",
        "load_data", "loadData",
        "data_pull", "dataPull"
    )
        .any { key ->
            data[key]?.trim()?.lowercase() in
                // Round 52 Area C (fresh hunt):
                // enabled/y sync flags beside
                // true/1/yes/on.
                setOf(
                    "true", "1", "yes", "on",
                    "enabled", "y",
                    // Round 57 Area C (F14):
                    // enable / active / ok /
                    // run flag values.
                    "enable", "active", "ok",
                    "run",
                    // Round 58 Area C (F3):
                    // go / start / now /
                    // required / requested /
                    // pending / t flag values.
                    "go", "start", "now",
                    "required", "requested",
                    "pending", "t",
                    // Round 59 Area C (F3):
                    // asap / immediate /
                    // run_now flag values.
                    "asap", "immediate",
                    "run_now", "run now",
                    // Round 63 Area C (F3):
                    // immediately / urgent /
                    // force flag values.
                    "immediately", "urgent",
                    "force",
                    // Round 64 Area C (F2):
                    // instantly / right_now /
                    // at_once flag values.
                    "instantly", "right_now",
                    "right now", "at_once",
                    "at once"
                )
        }

/**
 * Round 32 Area C (P4-3): the pause retract's version,
 * read with the announcement timestamp parser — the raw
 * toLongOrNull read an ISO stamp as 0 and an epoch-
 * SECONDS stamp as a tiny 1970 version, so a pending
 * unpause comparison judged the pause ancient and the
 * retract was dropped (or a stale pause won). First
 * alias carrying a real timestamp wins, like the parser.
 */
internal fun fcmPauseVersionMillis(data: Map<String, String>): Long =
    AnnouncementParser.parseTimestampAlias(
        listOf(
            "updatedAtMillis", "updatedAt",
            "versionMillis", "pushSentVersion",
            "version", "pausedAtMillis", "pausedAt",
            "pauseVersionMillis", "updated_at",
            "updated_at_millis",
            // Round 54 Area C (F15):
            // paused_at / pause_version.
            "paused_at", "paused_at_millis",
            "pause_version", "pause_version_millis"
        ).map { data[it] },
        defaultMillis = 0L
    ).coerceAtLeast(0L)

class AnnouncementMessagingService : FirebaseMessagingService() {

    // S-P3-2: the handler runs on an IO coroutine, not on the FCM thread.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        // Round 10 Area C (P2-1): a token rotation while signed out
        // (or deleting) must not undo the sign-out unsubscribe. The
        // helper gates again at subscribe entry; this keeps the
        // intent explicit at the call site.
        if (AnnouncementNotificationHelper
                .canSubscribeToAnnouncementsTopic(applicationContext)
        ) {
            AnnouncementNotificationHelper
                .resubscribeToAnnouncementsTopic(applicationContext)
        }
    }

    // Fix 119 (Round 7 A-P2-2): cancel the posted tray notification for
    // a paused/deleted announcement. Round 16 Area C (P3-14):
    // the shared tag+legacy helper, same identity as post.
    private fun cancelTrayNotification(context: android.content.Context, announcementId: String) {
        AnnouncementNotificationHelper.cancelTrayNotification(context, announcementId)
    }

    // Round 9 Area C (P3-5): the same owner guard the parsed
    // announcement branch runs, for the delete/pause retract
    // branches that bypassed it. The Firebase check at receipt
    // does not cover the signed-out marker (sign-out in
    // progress, Firebase user not yet cleared), account
    // deletion, or an account switch — a retract landing then
    // removed/paused copies and rewrote history under the
    // wrong account (resolveUserId fallback). Blocked = drop
    // the retract; the clear inside ensureStoreOwner is the
    // teardown, and the cloud fetch after re-login re-syncs.
    private fun fcmOwnerGuardPasses(forDispatch: Boolean = true): Boolean {
        val uid = Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: return false
        val check = AnnouncementScheduledDispatcher.ensureStoreOwner(
            applicationContext, forDispatch = forDispatch
        )
        return check is AnnouncementScheduledDispatcher.StoreOwnerCheck.Allowed &&
            (check.userId == null || check.userId == uid)
    }

    // Round 9 Area C (P3-5): the stored copy is another
    // account's preserved pending work — a retract under this
    // account must not destroy it.
    private fun isOtherAccountPendingCopy(announcementId: String): Boolean {
        val stored = AnnouncementScheduleStore
            .getAnnouncementById(applicationContext, announcementId)
            ?: return false
        if (!stored.isPendingWork) return false
        val uid = Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() }
        val owner = AnnouncementScheduleStore.pendingOwnerOf(
            stored,
            AnnouncementScheduleStore.pendingOwnerUserId(applicationContext)
        )
        return owner != null && owner != uid
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        // Fix R5-S-P2-1 (Round 5): never process pushes with no signed-in
        // user. After sign-out / account deletion a queued or re-delivered
        // push must not post a notification, record history, or re-store
        // the old UID as active (resolveUserId falls back to the latest
        // Room UID and stores it). The unsubscribe in signOutUser stops
        // delivery; this guard covers the pushes that slip through.
        if (Firebase.auth.currentUser == null) return
        // Fix 158 (Round 10 L3-P2-2): the announcement poller piggybacks
        // a sync trigger on every topic send (data sync=true). A data
        // message wakes the app even when it is closed, so pending offline
        // counts flush through SyncWorker without waiting for the next
        // open or the 15-min WorkManager slot (which OEM kills can
        // suppress on Tecno-class phones). Runs BEFORE the type branches
        // below, so delete/pause pushes trigger a sync too, and it never
        // interferes with the announcement handling itself.
        // Fallback, unchanged: opening the app syncs (triggerSync on
        // resume + the 5-minute loop), and the 15-min periodic SyncWorker
        // covers phones that got no announcement push at all.
        if (fcmSyncRequested(message.data)) {
            SyncWorker.enqueueWhenOnline(applicationContext)
        }
        // Fix 71: a delete push carries no notification — it tells this phone
        // to drop the owner's deleted announcement at once, even with the app
        // closed. Handle it before the announcement parse (a tombstoned doc
        // parses to nothing, so the parse path would just drop it silently).
        // Round 31 Area C (P4): type compared
        // case-insensitively (and trimmed) — a sender
        // writing "Announcement_Deleted" fell through to
        // the announcement parse and the retract was lost.
        if (fcmRetractKind(message.data) == "deleted") {
            // Round 9 Area C (P3-5): owner guard, same as the
            // parsed branch below.
            if (!fcmOwnerGuardPasses()) return
            val deletedId = fcmRetractAnnouncementId(message.data)
            if (deletedId.isNotBlank()) {
                val otherAccountPending = isOtherAccountPendingCopy(deletedId)
                val retractUid = Firebase.auth.currentUser?.uid.orEmpty()
                // Fix (Round 11 C-NEW-6): persist the retract SYNCHRONOUSLY
                // before launching the coroutine — no goAsync() on
                // FirebaseMessagingService here, so a process death after
                // onMessageReceived returns would otherwise lose the
                // retract until the next cloud fetch. The commit-based
                // store removal is the durable part (no stored copy = no
                // alarm, no dispatch); the tray cancel is a synchronous
                // system call. The coroutine below still runs the full
                // path (alarm cancel + history removal) for the live
                // process; its removeAnnouncement is a repeat removal and
                // re-marks the same dispatch guard instead of clearing it.
                runCatching { cancelTrayNotification(applicationContext, deletedId) }
                if (!otherAccountPending) {
                    runCatching {
                        AnnouncementScheduleStore.removeAnnouncement(
                            applicationContext, deletedId, syncCommit = true
                        )
                    }
                }
                serviceScope.launch {
                    // Fix 119 (Round 7 A-P2-2): the tray notification stays
                    // tappable otherwise — and tapping it would resurrect
                    // the deleted announcement. Same id formula as the
                    // post path (AnnouncementNotificationHelper).
                    cancelTrayNotification(applicationContext, deletedId)
                    runCatching {
                        // Round 9 Area C (P3-5): this account's
                        // history only — never the resolveUserId
                        // fallback account.
                        AnnouncementHistoryStore.removeAnnouncementById(
                            context = applicationContext,
                            userId = retractUid,
                            announcementId = deletedId
                        )
                    }
                    // Bug-hunt 6 Dec 2026: this dispatcher call was the
                    // one unguarded line in the branch — a throw here
                    // crashed the process on push receipt.
                    runCatching {
                        if (otherAccountPending) {
                            AnnouncementScheduledDispatcher
                                .cancelAlarmOnly(applicationContext, deletedId)
                        } else {
                            AnnouncementScheduledDispatcher.cancelScheduledAnnouncement(
                                applicationContext, deletedId
                            )
                        }
                    }
                }
            }
            return
        }
        // Fix 118 (Round 6 S6-P3-2): a pause retract — the owner paused an
        // announcement that was already pushed. Cancel the scheduled copy
        // and dismiss an on-screen popup, but keep the history entry (the
        // doc still exists; it reappears on unpause).
        if (fcmRetractKind(message.data) == "paused") {
            // Round 9 Area C (P3-5): owner guard, same as the
            // parsed branch below.
            if (!fcmOwnerGuardPasses()) return
            val pausedId = fcmRetractAnnouncementId(message.data)
            // Round 6 Area C (P2): carry the pause's version when
            // the push has one, so a pending unpause stamped newer
            // is preserved instead of retracted (version compare in
            // removeAnnouncementPreservingPending / the dispatcher).
            val pauseVersionMillis = fcmPauseVersionMillis(message.data)
            val storedForPause = if (pausedId.isBlank()) null else
                AnnouncementScheduleStore.getAnnouncementById(applicationContext, pausedId)
            // Round 9 Area C (P2-3): includes the production
            // version-0 pending copy.
            val pendingUnpauseIsNewer = AnnouncementScheduleStore
                .isPendingIntentNewerThanPause(storedForPause, pauseVersionMillis)
            if (pausedId.isNotBlank() && !pendingUnpauseIsNewer) {
                // Fix (Round 11 C-NEW-6): same synchronous retract as the
                // delete branch above — the pause must survive process
                // death too, or the stored copy + alarm fire the paused
                // announcement before the next cloud fetch. The coroutine
                // below still runs the full path (alarm cancel + the
                // paused-id emit for any on-screen popup).
                runCatching { cancelTrayNotification(applicationContext, pausedId) }
                runCatching {
                    // Round 3 Area C (P1): preserve a pending
                    // offline edit — a pause retract must not
                    // delete an unpublished edit with the copy.
                    AnnouncementScheduleStore.removeAnnouncementPreservingPending(
                        applicationContext, pausedId, pauseVersionMillis,
                        syncCommit = true
                    )
                }
                serviceScope.launch {
                    // Fix 119 (Round 7 A-P2-2): cancel the posted tray
                    // notification too — otherwise tapping it resurrects
                    // the paused announcement.
                    cancelTrayNotification(applicationContext, pausedId)
                    // Bug-hunt 6 Dec 2026: both dispatcher/store calls
                    // below were unguarded — a throw in either crashed
                    // the process on push receipt.
                    runCatching {
                        // Round 3 Area C (P1): pause twin — alarm
                        // cancelled, pending edit preserved.
                        AnnouncementScheduledDispatcher.pauseScheduledAnnouncement(
                            applicationContext, pausedId, pauseVersionMillis
                        )
                    }
                    // Fix 135 (Round 9 A1): do NOT call
                    // AnnouncementScheduleStore.removeAnnouncement again
                    // here — cancelScheduledAnnouncement already removed
                    // the stored copy, and a second remove finds no copy,
                    // falls to the version-0 branch, and CLEARS the
                    // dispatched flag Fix 128 just re-marked — so a
                    // redelivered pre-pause push re-posted the paused
                    // announcement. One removal is the whole fix.
                    runCatching {
                        AnnouncementHistoryStore.emitPausedAnnouncementId(pausedId)
                    }
                }
            }
            return
        }
        val parsedItem = AnnouncementParser.parseFromFcmData(
            messageId = message.messageId,
            notificationTitle = message.notification?.title,
            notificationBody = message.notification?.body,
            data = message.data,
            // Round 19 Area C (P3-3): sent time buckets the
            // deterministic no-id seed by day — redelivery
            // dedups, a later-day identical resend does not.
            sentTimeMillis = message.sentTime
        ) ?: return

        // Round 4 Area C (P3): tombstone check before anything is
        // stored or armed. FCM order is not guaranteed — a
        // redelivered pre-delete push arriving after the delete
        // push re-saved the announcement, re-armed its retry
        // worker, and the handler posted it again; only the
        // history record was tombstone-guarded. A deleted id is
        // dropped here (and any stored copy removed), exactly
        // like the delete branch above.
        val currentUserId = Firebase.auth.currentUser?.uid.orEmpty()
        // Round 9 Area C (P3-5): the owner guard runs BEFORE
        // the tombstone removal below too — it used to sit
        // after it, so a stale delivery under a signed-out /
        // switched session still removed the stored copy.
        // Round 8 Area C (P2): owner guard before the synchronous
        // save/enqueue below — the Firebase check at receipt does
        // not cover the signed-out marker (sign-out in progress,
        // Firebase user not yet cleared) or an account switch
        // (the copy landed in the previous account's store and
        // the retry worker armed for it). Blocked = drop the
        // receipt; the clear inside ensureStoreOwner is the
        // teardown. The handler re-checks inside its lock.
        val ownerCheck = AnnouncementScheduledDispatcher.ensureStoreOwner(
            applicationContext,
            forDispatch = !parsedItem.isScheduledForFuture(System.currentTimeMillis())
        )
        if (ownerCheck is AnnouncementScheduledDispatcher.StoreOwnerCheck.Blocked) return
        val ownerUid = (ownerCheck as AnnouncementScheduledDispatcher.StoreOwnerCheck.Allowed)
            .userId
        if (ownerUid != null && ownerUid != currentUserId) return

        // Round 5 Area C (P2): version-aware — an expiry tombstone
        // blocks only its own-or-older version; the owner's extended
        // newer version is delivered. A blocked stale delivery also
        // must not remove/block a newer stored copy (the revival):
        // removal runs only when the stored copy is no newer than
        // the tombstone, and the dispatched guard is marked at the
        // INCOMING version, never the stored newer one.
        val tombstoneEntries = AnnouncementHistoryStore.getTombstonedIds(
            applicationContext, currentUserId
        )
        if (AnnouncementHistoryStore.isTombstoneBlocking(
                tombstoneEntries, parsedItem.id, parsedItem.updatedAtMillis
            )
        ) {
            val storedVersion = AnnouncementScheduleStore
                .getAnnouncementById(applicationContext, parsedItem.id)
                ?.updatedAtMillis
            if (AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(
                    tombstoneEntries, parsedItem.id, storedVersion
                )
            ) {
                runCatching { cancelTrayNotification(applicationContext, parsedItem.id) }
                if (!isOtherAccountPendingCopy(parsedItem.id)) {
                    runCatching {
                        AnnouncementScheduleStore.removeAnnouncement(
                            applicationContext, parsedItem.id,
                            parsedItem.updatedAtMillis, syncCommit = true
                        )
                    }
                }
            }
            return
        }

        // Fix 165 (Round 10 L4-P2-1): persist the receipt synchronously,
        // BEFORE the coroutine below — the handler runs on an IO
        // coroutine with no goAsync() (unavailable on
        // FirebaseMessagingService in this build), so a process death
        // between here and the handler's own save loses the receipt
        // entirely. The store copy is what the retry worker (below) and
        // the next app-start reschedule re-evaluate; the handler still
        // re-checks eligibility before posting, so an ineligible item
        // never posts spuriously. A pending local edit is never
        // overwritten (preservePendingLocalEdit). Expired items are
        // dropped by the store itself; future items are armed by the
        // handler's scheduleOrDispatch path as before.
        runCatching {
            AnnouncementScheduleStore.saveAnnouncement(
                applicationContext, parsedItem, preservePendingLocalEdit = true
            )
        }
        // Fix 165 (Round 10 L4-P2-1): WorkManager retry for the receipt —
        // if the process dies mid-handling, this one-time worker fires
        // after the 10-min gap and re-dispatches any still-due saved
        // item. KEEP dedupes repeat receipts; a handled receipt is a
        // no-op for the worker (dispatched flag set, nothing due).
        AnnouncementFcmRetryWorker.enqueue(applicationContext, parsedItem.id)

        // S-P3-2: the old runBlocking held the FCM messaging thread until
        // the whole handler finished (DB reads + caps + notification), and
        // Firebase kills the service if onMessageReceived takes too long.
        // Hand the work to an IO coroutine and return at once. NOTE: goAsync()
        // is NOT available on FirebaseMessagingService in this build (CI:
        // "Unresolved reference 'goAsync'"), so there is no pending-result
        // keeping the service alive — the work is fast (three small DB
        // aggregates + notification), and the 5-minute pending-announcement
        // retry (fix 25) covers the rare case of the process dying mid-work.
        serviceScope.launch {
            // Round 11 Area C (P3-4): guarded like the delete/
            // pause branches — a throw in the handler (Room /
            // store / notify) was the one unguarded launch and
            // crashed the process on push receipt. Cancellation
            // still propagates (service teardown).
            try {
                AnnouncementNotificationHelper.handleIncomingFcmAnnouncement(
                    context = applicationContext,
                    item = parsedItem
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(
                    "AnnouncementMessagingService",
                    "FCM announcement handling failed",
                    e
                )
            }
        }
    }
}

// Fix 165 (Round 10 L4-P2-1): WorkManager retry for unprocessed FCM
// announcement receipts. Enqueued by AnnouncementMessagingService on
// every announcement receipt; fires once, 10 minutes later (past the
// 10-min show gap), and re-dispatches any saved item that is still due
// and eligible. If the process died mid-handling, the receipt survives
// in the schedule store (saved synchronously by the service) and this
// worker is what recovers it — the FCM coroutine alone had no such
// guarantee (no goAsync() on FirebaseMessagingService in this build).
// A handled receipt is a no-op (dispatched flag set, nothing due); a
// still-capped receipt stays saved for the next app-start reschedule.
// Kept in this file (same package, no new file) — it is only ever
// enqueued from the FCM service.
class AnnouncementFcmRetryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return runCatching {
            // Round 7 Area C (P2): a retry enqueued before sign-out
            // must not dispatch (or arm the midnight retry) signed
            // out or into the next account. The dispatch guard
            // would block the post, but the midnight arm below ran
            // regardless — tear down and finish instead.
            if (WidgetAndFloatingBridge.isSignedOut(applicationContext)) {
                // Round 8 Area C (P3): during account DELETION the
                // signed-out marker is also set — clearing here
                // destroyed the schedule a failed delete then
                // could not restore. Block without clearing (the
                // ensureStoreOwner rule); the delete-failure path
                // reschedules, and a successful delete signs out
                // through signOutUser's teardown.
                // Round 9 Area C (P3-7): during deletion the
                // one-shot retry is NOT consumed — Result.retry
                // keeps it alive past the delete outcome: after
                // a failure it dispatches for the restored
                // owner (partitioned by the dispatch guard);
                // after a success the signed-out teardown below
                // clears and finishes it. Returning success
                // here silently dropped the FCM retry (and its
                // midnight arm) for a cap-blocked receipt.
                if (WidgetAndFloatingBridge.isDeletionInProgress(applicationContext)) {
                    return@runCatching Result.retry()
                }
                AnnouncementScheduledDispatcher
                    .clearScheduledAnnouncementsForSignOut(applicationContext)
                return@runCatching Result.success()
            }
            // Round 1 Area C: the retry is per announcement id (see
            // enqueue) — dispatch that one; a legacy work item with
            // no id still sweeps everything due.
            val announcementId = inputData.getString(KEY_ANNOUNCEMENT_ID)
            AnnouncementScheduledDispatcher.dispatchDueAnnouncements(
                applicationContext,
                specificAnnouncementId = announcementId
            )
            // Fix (Round 11 C-NEW-7): the +10 min retry is one-shot — a
            // daily-cap-suppressed receipt had nothing re-evaluating it at
            // the UTC midnight cap reset while the app stayed closed.
            // See scheduleMidnightRetryIfCapBlocked below.
            scheduleMidnightRetryIfCapBlocked(applicationContext)
            Result.success()
        }.getOrElse { e ->
            // Round 12 Area C (P3-2): cancellation is not a
            // failure to retry — plain getOrDefault swallowed
            // it and reported retry from a cancelled worker.
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.retry()
        }
    }

    // Fix (Round 11 C-NEW-7): after this run, if a non-urgent item is
    // still due + undispatched AND the daily cap is reached, schedule a
    // second one-shot retry at next UTC midnight (same worker class,
    // separate unique work so KEEP dedupes repeats). Urgent items bypass
    // the cap, so they are excluded — a still-due urgent item is blocked
    // by something else (gap/audience), not the cap. A false positive
    // (e.g. a new-version item blocked by the gap instead) costs one extra
    // midnight dispatch run, which re-checks eligibility and no-ops when
    // nothing is due. Chose this over a daily WorkManager dispatch pass:
    // smaller, and it only arms when a cap suppression actually happened.
    private suspend fun scheduleMidnightRetryIfCapBlocked(context: Context) {
        val appContext = context.applicationContext
        // Round 7 Area C (P2): never arm the midnight retry signed
        // out — it would fire into the next account's session.
        if (WidgetAndFloatingBridge.isSignedOut(appContext)) return
        val now = System.currentTimeMillis()
        val retryId = inputData.getString(KEY_ANNOUNCEMENT_ID)
        // Round 9 Area C (P3-7): partition by owner — only the
        // signed-in account's own still-due items arm the
        // midnight retry, and the cap below is that account's.
        // No signed-in uid, no arm (never the fallback user).
        val uid = Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: return
        val stillDue = AnnouncementScheduleStore.hasStillDueForMidnightRetry(
            appContext, uid, retryId, now
        )
        if (!stillDue) return
        // Round 13 R12-C-6: a failed audience resolution used to drop the
        // midnight arm silently (runCatching ... getOrNull() ?: return, no
        // log). Log the failure, and arm the midnight retry anyway when
        // the user id cannot be resolved: the midnight run re-checks
        // eligibility and no-ops when nothing is due, so a false-positive
        // arm is harmless — the same reasoning this function already uses
        // for false positives. The eligibility checks above (due +
        // undispatched + non-urgent) and the cap check below are unchanged.
        val audienceContext = runCatching {
            AnnouncementScheduledDispatcher.resolveAudienceContextFromDatabase(
                context = appContext,
                userIdOverride = uid,
                nowMillis = now
            )
        }.onFailure { e ->
            // Round 12 Area C (P3-2): a cancelled worker must
            // not arm the midnight retry from its dead scope.
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "scheduleMidnightRetryIfCapBlocked: audience resolution failed; arming midnight retry anyway", e)
        }.getOrNull()
        val userId = audienceContext?.first
        if (userId == null) {
            enqueueMidnightRetry(appContext, now, retryId)
            return
        }
        if (!AnnouncementFrequencyStore.isDailyPushCapReached(appContext, userId, now)) return
        enqueueMidnightRetry(appContext, now, retryId)
    }

    companion object {
        private const val TAG = "AnnouncementFcmRetryWorker"
        private const val UNIQUE_FCM_RETRY_WORK = "one_crore_fcm_announcement_retry"
        private const val UNIQUE_FCM_MIDNIGHT_RETRY_WORK = "one_crore_fcm_announcement_retry_midnight"
        const val KEY_ANNOUNCEMENT_ID = "announcement_id"

        // Round 1 Area C: unique work PER announcement id with
        // REPLACE. Before, one global KEEP work meant a second
        // receipt inside the 10-min window got no retry of its own
        // (the pending run predated it / KEEP dropped the enqueue),
        // and a re-receipt never reset the timer.
        fun enqueue(context: Context, announcementId: String? = null) {
            val appContext = context.applicationContext
            val builder = OneTimeWorkRequestBuilder<AnnouncementFcmRetryWorker>()
                .setInitialDelay(10, TimeUnit.MINUTES)
            if (!announcementId.isNullOrBlank()) {
                builder.setInputData(workDataOf(KEY_ANNOUNCEMENT_ID to announcementId))
            }
            val uniqueName = if (announcementId.isNullOrBlank()) {
                UNIQUE_FCM_RETRY_WORK
            } else {
                "${UNIQUE_FCM_RETRY_WORK}_$announcementId"
            }
            try {
                WorkManager.getInstance(appContext)
                    .enqueueUniqueWork(
                        uniqueName,
                        ExistingWorkPolicy.REPLACE,
                        builder.build()
                    )
            } catch (_: IllegalStateException) {
                // Ignored in test environments where WorkManager is intentionally uninitialized
            }
        }

        // Round 7 Area C (P2): sign-out / account-switch teardown
        // — cancel the base works and every per-id variant for the
        // ids that were in the store. A work item for an id no
        // longer stored can survive this, but its doWork guard
        // (signed-out marker / dispatch owner check) stops it
        // posting or re-arming.
        fun cancelAll(context: Context, announcementIds: Collection<String>) {
            val appContext = context.applicationContext
            try {
                val wm = WorkManager.getInstance(appContext)
                wm.cancelUniqueWork(UNIQUE_FCM_RETRY_WORK)
                wm.cancelUniqueWork(UNIQUE_FCM_MIDNIGHT_RETRY_WORK)
                for (id in announcementIds) {
                    if (id.isBlank()) continue
                    wm.cancelUniqueWork("${UNIQUE_FCM_RETRY_WORK}_$id")
                    wm.cancelUniqueWork("${UNIQUE_FCM_MIDNIGHT_RETRY_WORK}_$id")
                }
            } catch (_: IllegalStateException) {
                // Ignored in test environments where WorkManager is intentionally uninitialized
            }
        }

        // Fix (Round 11 C-NEW-7): one-shot retry at the next UTC midnight,
        // when the daily cap resets. Same worker class — doWork just
        // re-dispatches due items, and the cap check there finds the new
        // day empty, so it does not chain another midnight retry. KEEP
        // dedupes: at most one midnight retry is ever pending.
        fun enqueueMidnightRetry(
            context: Context,
            nowMillis: Long = System.currentTimeMillis(),
            announcementId: String? = null
        ) {
            val appContext = context.applicationContext
            // Round 13 Area C (P3-8): derive the date from
            // nowMillis, not the real today — a stale/passed
            // nowMillis (dispatch decision time) computed the
            // delay against a different day, arming the retry
            // a day late (or at 0, re-chaining immediately).
            val nextMidnightUtc = Instant.ofEpochMilli(nowMillis)
                .atZone(ZoneOffset.UTC).toLocalDate().plusDays(1)
                .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            val delayMillis = (nextMidnightUtc - nowMillis).coerceAtLeast(0L)
            val builder = OneTimeWorkRequestBuilder<AnnouncementFcmRetryWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            if (!announcementId.isNullOrBlank()) {
                builder.setInputData(workDataOf(KEY_ANNOUNCEMENT_ID to announcementId))
            }
            val uniqueName = if (announcementId.isNullOrBlank()) {
                UNIQUE_FCM_MIDNIGHT_RETRY_WORK
            } else {
                "${UNIQUE_FCM_MIDNIGHT_RETRY_WORK}_$announcementId"
            }
            try {
                WorkManager.getInstance(appContext)
                    .enqueueUniqueWork(
                        uniqueName,
                        ExistingWorkPolicy.REPLACE,
                        builder.build()
                    )
            } catch (_: IllegalStateException) {
                // Ignored in test environments where WorkManager is intentionally uninitialized
            }
        }
    }
}
