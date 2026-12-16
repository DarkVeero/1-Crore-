package com.example.announcements

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.safeGetBoolean
import com.example.qa.remainingTimeoutMillis
import com.example.qa.truncateSurrogateSafe
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.auth
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

data class AnnouncementLaunchRequest(
    val announcementId: String,
    val fallbackTitle: String? = null,
    val fallbackBody: String? = null,
    val fallbackUrl: String? = null,
    val fallbackIsUrgent: Boolean = false,
    // Fix 256: banner for the offline fallback popup (tap with no live doc).
    val fallbackImageUrl: String? = null,
    // Fix 298: carry the show-once state so a stale tray tap can be
    // refused on the next day instead of resurrecting the popup.
    val fallbackShowOnce: Boolean = false,
    val fallbackStartAtMillis: Long = 0L,
    val fallbackUpdatedAtMillis: Long = 0L
)

object AnnouncementNotificationHelper {
    const val TOPIC_ANNOUNCEMENTS = "announcements"
    const val CHANNEL_ID = "one_crore_announcements"
    const val EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION = "extra_from_announcement_notification"
    const val EXTRA_ANNOUNCEMENT_ID = "extra_announcement_id"
    const val EXTRA_ANNOUNCEMENT_TITLE = "extra_announcement_title"
    const val EXTRA_ANNOUNCEMENT_BODY = "extra_announcement_body"
    const val EXTRA_ANNOUNCEMENT_URL = "extra_announcement_url"
    const val EXTRA_ANNOUNCEMENT_URGENT = "extra_announcement_urgent"
    // Fix 256: banner URL carried on the tap intent, so the offline
    // fallback popup shows the picture too.
    const val EXTRA_ANNOUNCEMENT_IMAGE_URL = "extra_announcement_image_url"
    // Fix 298: show-once state carried on the tap intent, so a stale
    // tray tap can be refused after the start day (PKT).
    const val EXTRA_ANNOUNCEMENT_SHOW_ONCE = "extra_announcement_show_once"
    const val EXTRA_ANNOUNCEMENT_START_AT = "extra_announcement_start_at"
    const val EXTRA_ANNOUNCEMENT_UPDATED_AT = "extra_announcement_updated_at"

    private const val PREFS_NAME = "one_crore_announcement_push_prefs"
    private const val KEY_TOPIC_SUBSCRIBED = "topic_announcements_subscribed"
    private const val KEY_PERMISSION_REQUESTED = "post_notifications_permission_requested"
    // R4-D11: retries for a failed topic subscribe (30s, 2m, 5m). Before this,
    // a failure was swallowed entirely and the next attempt only happened on
    // the next Home open.
    private const val MAX_TOPIC_SUBSCRIBE_RETRIES = 3
    // Round 14 Area C (P2-3): TOTAL banner-download deadline.
    // The per-read timeout alone never bounds a trickle (a
    // byte inside every read window held the notification
    // path indefinitely); the read loop checks this monotonic
    // deadline, disconnects in the finally, and falls back to
    // the text-only notification.
    internal const val BANNER_TOTAL_DEADLINE_MILLIS = 15_000L
    private val topicRetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.announcement_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.announcement_channel_desc)
            }
            manager.createNotificationChannel(channel)
        }
    }

    fun ensureSubscribedToAnnouncementsTopic(context: Context) {
        subscribeToAnnouncementsTopic(context, attempt = 0)
    }

    // Fix 117 (Round 6 A-P3-7): a token rotation must re-subscribe
    // regardless of the recorded flag — the old code returned early on
    // the flag, so a rotated token never re-subscribed and a lost
    // server-side subscription was never repaired.
    fun resubscribeToAnnouncementsTopic(context: Context) {
        subscribeToAnnouncementsTopic(context, attempt = 0, force = true)
    }

    // Round 10 Area C (P2-1): subscribing is a signed-in-only act.
    // Sign-out unsubscribes (Fix R5-S-P2-1), but every cold start
    // re-subscribed unconditionally (OneCroreApp), the failure-retry
    // coroutine never re-checked, and onNewToken force-resubscribed —
    // so a signed-out (or deleting) phone silently rejoined the topic
    // and pushes kept arriving. The gate is the pure rule below,
    // checked at subscribe entry (which the retry re-enters) and
    // again when the async subscribe lands.
    internal fun shouldSubscribeToAnnouncementsTopic(
        signedInUid: String?,
        signedOutMarker: Boolean,
        deletionInProgress: Boolean
    ): Boolean = !signedInUid.isNullOrBlank() &&
        !signedOutMarker && !deletionInProgress

    internal fun canSubscribeToAnnouncementsTopic(context: Context): Boolean {
        val appContext = context.applicationContext
        val uid = runCatching {
            Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() }
        }.getOrNull()
        return shouldSubscribeToAnnouncementsTopic(
            signedInUid = uid,
            signedOutMarker = WidgetAndFloatingBridge.isSignedOut(appContext),
            deletionInProgress =
                WidgetAndFloatingBridge.isDeletionInProgress(appContext)
        )
    }

    private fun subscribeToAnnouncementsTopic(context: Context, attempt: Int, force: Boolean = false) {
        val appContext = context.applicationContext
        // Round 10 Area C (P2-1): signed out / deleting — never
        // (re)subscribe, and never queue a retry that would. The
        // next sign-in re-subscribes via Home / cold start.
        if (!canSubscribeToAnnouncementsTopic(appContext)) return
        // Already subscribed (and recorded) — no need to subscribe again.
        if (!force && isTopicSubscribedRecorded(appContext)) return
        try {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                FirebaseApp.initializeApp(appContext)
            }
            FirebaseMessaging.getInstance()
                .subscribeToTopic(TOPIC_ANNOUNCEMENTS)
                .addOnSuccessListener {
                    // Round 10 Area C (P2-1): a sign-out / deletion
                    // landing while this subscribe was in flight
                    // already ran its unsubscribe — possibly BEFORE
                    // this subscribe reached the server. Re-check:
                    // if the gate now fails, undo the subscription
                    // instead of recording it.
                    if (canSubscribeToAnnouncementsTopic(appContext)) {
                        markTopicSubscribed(appContext)
                    } else {
                        unsubscribeFromAnnouncementsTopic(appContext)
                    }
                }
                .addOnFailureListener {
                    // Round 11 Area C (P2-3): force rides the retry
                    // — a token-rotation resubscribe that failed
                    // used to retry WITHOUT force and early-return
                    // on the recorded flag, never repairing the
                    // lost server-side subscription.
                    scheduleTopicSubscribeRetry(appContext, attempt, force)
                }
        } catch (_: Exception) {
            // Safe no-op in headless unit test environments without Play Services
            scheduleTopicSubscribeRetry(appContext, attempt, force)
        }
    }

    private fun scheduleTopicSubscribeRetry(
        context: Context,
        failedAttempt: Int,
        force: Boolean = false
    ) {
        val nextAttempt = failedAttempt + 1
        if (nextAttempt > MAX_TOPIC_SUBSCRIBE_RETRIES) return
        val delayMillis = when (nextAttempt) {
            1 -> 30_000L
            2 -> 120_000L
            else -> 300_000L
        }
        topicRetryScope.launch {
            delay(delayMillis)
            // Round 11 Area C (P2-3): preserve force (see above).
            subscribeToAnnouncementsTopic(context, nextAttempt, force)
        }
    }

    fun isTopicSubscribedRecorded(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .safeGetBoolean(KEY_TOPIC_SUBSCRIBED, false)
    }

    internal fun markTopicSubscribed(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TOPIC_SUBSCRIBED, true)
            .apply()
    }

    // Fix R5-S-P2-1 (Round 5): leave the announcements topic on sign-out.
    // The old code never unsubscribed, so pushes kept arriving after
    // sign-out / account deletion — and the handler's resolveUserId then
    // re-stored the old UID as active, undoing the sign-out cleanup. The
    // recorded flag is cleared FIRST so a failed network call cannot leave
    // the phone subscribed-but-unrecorded; the next sign-in re-subscribes
    // via ensureSubscribedToAnnouncementsTopic. Fire-and-forget: the
    // receive guard in AnnouncementMessagingService drops any push that
    // slips through before the unsubscribe lands.
    fun unsubscribeFromAnnouncementsTopic(context: Context) {
        val appContext = context.applicationContext
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TOPIC_SUBSCRIBED, false).apply()
        runCatching {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                FirebaseApp.initializeApp(appContext)
            }
            FirebaseMessaging.getInstance().unsubscribeFromTopic(TOPIC_ANNOUNCEMENTS)
        }
    }

    // Round 1 Area C: permission granted is not delivery. With
    // notifications switched off for the app (or this channel set to
    // None), notify() silently drops the tray item — the caller used
    // to mark the announcement dispatched anyway and it was lost.
    fun canDeliverNotification(context: Context): Boolean {
        if (!canPostNotifications(context)) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? android.app.NotificationManager
            val channel = manager?.getNotificationChannel(CHANNEL_ID)
            if (channel != null &&
                channel.importance == android.app.NotificationManager.IMPORTANCE_NONE
            ) {
                return false
            }
        }
        return true
    }

    fun canPostNotifications(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    // Fix 254 (2 Dec 2026): ask on EVERY Home open until granted — the
    // owner's order ("LAZMI ... ye main cheez hai hamari"). The old
    // once-only flag is gone as a gate: this now returns true whenever
    // the permission is still missing. The flag below survives as
    // "asked at least once", which is what tells a first-time request
    // apart from a permanently-denied one (see
    // isNotificationPermissionPermanentlyDenied).
    fun shouldRequestNotificationPermissionOnHomeOpen(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return !canPostNotifications(context)
    }

    fun hasAskedNotificationPermissionBefore(context: Context): Boolean {
        // Round 33 Area C (P3-2): corrupt-typed flag reads
        // as the default — this runs on every Home open,
        // so one bad value crashed Home itself.
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.safeGetBoolean(KEY_PERMISSION_REQUESTED, false)
    }

    // True once the system will no longer show its dialog: the user
    // denied twice (or "Don't ask again"). Then the app must show its
    // OWN dialog with a Settings button instead of launching the
    // system dialog again (which would silently auto-deny).
    fun isNotificationPermissionPermanentlyDenied(activity: Activity, context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (canPostNotifications(context)) return false
        if (!hasAskedNotificationPermissionBefore(context)) return false
        return !ActivityCompat.shouldShowRequestPermissionRationale(
            activity,
            Manifest.permission.POST_NOTIFICATIONS
        )
    }

    fun markNotificationPermissionRequested(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PERMISSION_REQUESTED, true)
            .apply()
    }

    /**
     * Round 16 Area C (P3-14): cancel an announcement's tray
     * copy by its full-id tag, plus the legacy hash id an
     * older build posted under. ONE helper for every cancel
     * site (FCM retract, dispatcher purge/sign-out, owner
     * delete) so the formulas can never drift apart again.
     */
    fun cancelTrayNotification(context: Context, announcementId: String) {
        if (announcementId.isBlank()) return
        runCatching {
            val nm = context.applicationContext
                .getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            nm.cancel(
                announcementTrayTag(announcementId),
                ANNOUNCEMENT_TRAY_NOTIFICATION_ID
            )
            // Round 31 Area C (P4): never cancel a
            // reserved tray id (1001/2001/2002/4000/7001)
            // a legacy hash happens to land on.
            legacyTrayCancelId(announcementId)?.let { nm.cancel(it) }
        }
    }

    /**
     * Round 29 Area C (P3): retract EVERY posted
     * announcement tray item, not only the ids still in
     * the schedule store. Sign-out teardown cancelled
     * store ids, but a posted item whose copy had left
     * the store (cap-evicted at post time, pruned after
     * dispatch) survived sign-out/delete — its title/body
     * (audience-targeted: inactive / daily-target
     * incomplete) and its tap intent stayed in the tray
     * for the next account, the reminder tray's old hole.
     * Identity is the announcement channel (API 26+,
     * which also catches legacy untagged hash-id copies)
     * or the tagged id-4000 form; other notifications
     * (reminders 2001/2002) are untouched.
     *
     * Round 30 Area C (P3): below API 26 there is no
     * channel identity (minSdk 23), so a legacy untagged
     * hash-id copy whose id had left the schedule store
     * survived sign-out on API 23-25. It is now cancelled
     * by deriving the hash id from every persisted copy
     * of an announcement id — schedule store, history
     * entries/tombstones (all users), dispatched guard.
     * NotificationManager.cancelAll() was rejected: this
     * also runs on the account-switch path
     * (ensureStoreOwner), where the NEW account's
     * reminder/Top-3 tray items may already be live, and
     * the update tray (7001) is device-level even at
     * sign-out. A legacy copy whose id is persisted
     * NOWHERE is underivable pre-26 and remains — the
     * documented residual; every announcement this
     * build dispatches is recorded in history/store, so
     * only a pre-history-era copy can be in that state.
     * The failed-delete restore path never reaches here:
     * ensureStoreOwner blocks without clearing while a
     * deletion is in progress.
     */
    fun cancelAllTrayNotifications(context: Context) {
        runCatching {
            val appContext = context.applicationContext
            val nm = appContext
                .getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            // Round 31 Area C (P3-4): guarded apart from
            // the pre-26 sweep below — a throw here must
            // not skip the legacy cancels.
            runCatching {
                for (active in nm.activeNotifications) {
                    val isAnnouncement =
                        (active.id == ANNOUNCEMENT_TRAY_NOTIFICATION_ID &&
                            active.tag?.startsWith("announcement:") == true) ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                                active.notification.channelId == CHANNEL_ID)
                    if (isAnnouncement) nm.cancel(active.tag, active.id)
                }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                // Round 31 Area C (P3-4): each id source
                // is guarded on its own — one corrupt
                // prefs value (ClassCastException from a
                // mistyped store) aborted the whole sweep
                // inside the outer runCatching and NO
                // legacy copy was cancelled. Corrupt =
                // empty for that source only.
                val knownIds = buildSet {
                    addAll(
                        runCatching {
                            AnnouncementScheduleStore
                                .getAllAnnouncements(appContext)
                                .map { it.id }
                        }.getOrDefault(emptyList())
                    )
                    addAll(
                        runCatching {
                            AnnouncementScheduleStore
                                .allDispatchedAnnouncementIds(appContext)
                        }.getOrDefault(emptySet())
                    )
                    addAll(
                        runCatching {
                            AnnouncementHistoryStore
                                .allKnownAnnouncementIds(appContext)
                        }.getOrDefault(emptySet())
                    )
                }
                for (id in knownIds) {
                    if (id.isBlank()) continue
                    nm.cancel(
                        announcementTrayTag(id),
                        ANNOUNCEMENT_TRAY_NOTIFICATION_ID
                    )
                    // Round 31 Area C (P4): skip reserved
                    // ids a legacy hash lands on.
                    legacyTrayCancelId(id)?.let { nm.cancel(it) }
                }
            }
        }
    }

    fun extractLaunchRequestFromIntent(intent: Intent?): AnnouncementLaunchRequest? {
        if (intent == null) return null
        val extras = intent.extras ?: return null
        val type = extras.getString("type")?.trim()
        val fromExtraFlag = extras.getBoolean(EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION, false)
        // Round 16 Area C (P3-5): first NON-BLANK / first VALID
        // alias — a blank primary extra shadowed the real one.
        // P3-6: URLs go through the strict https/no-userinfo
        // rule, not a scheme prefix check.
        // Round 40 Area C (NEW6): first STORABLE
        // alias — an invalid primary extra no longer
        // shadows a valid id and kills the tap.
        val rawId = firstStorableAnnouncementId(
            extras.getString(EXTRA_ANNOUNCEMENT_ID),
            extras.getString("announcementId"),
            extras.getString("announcement_id"),
            extras.getString("id")
        )

        // Round 38 Area C (NEW-2): fallback title/body
        // carry the same caps the parser and the
        // PendingIntent builder already apply — a
        // spoofed intent's mega extras rode whole into
        // the launch request (render/share/log paths).
        // Round 53 Area A (F1): clean-then-select
        // like the parser — a controls-only extra
        // shadowed the real fallback alias and
        // reached the launch request unstripped.
        val title = firstCleanSingleLineString(
            extras.getString(EXTRA_ANNOUNCEMENT_TITLE),
            extras.getString("title"),
            extras.getString("gcm.notification.title")
        )?.truncateSurrogateSafe(MAX_ANNOUNCEMENT_TITLE_LENGTH)

        val body = firstCleanMultilineString(
            extras.getString(EXTRA_ANNOUNCEMENT_BODY),
            extras.getString("body"),
            extras.getString("message"),
            extras.getString("gcm.notification.body")
        )?.truncateSurrogateSafe(MAX_ANNOUNCEMENT_BODY_LENGTH)

        val url = firstValidAnnouncementUrl(
            extras.getString(EXTRA_ANNOUNCEMENT_URL),
            extras.getString("buttonUrl"),
            extras.getString("url"),
            extras.getString("link")
        )

        val isUrgentRaw = extras.getBoolean(EXTRA_ANNOUNCEMENT_URGENT, false) ||
            extras.getString("isUrgent")?.trim()?.equals("true", ignoreCase = true) == true ||
            extras.getString("urgent")?.trim()?.equals("true", ignoreCase = true) == true

        val imageUrl = firstValidAnnouncementUrl(
            extras.getString(EXTRA_ANNOUNCEMENT_IMAGE_URL),
            extras.getString("imageUrl")
        )

        // Fix 298: show-once state for the stale-tap refusal (see the
        // tap path). Reads the tap-intent extras first, with the raw
        // FCM data keys as fallback.
        val showOnce = extras.getBoolean(EXTRA_ANNOUNCEMENT_SHOW_ONCE, false) ||
            extras.getString("showOnce")?.trim()?.equals("true", ignoreCase = true) == true
        // Round 42 Area C (F25): ISO-string launch
        // stamps parse like the announcement parser.
        val startAtMillis = extras.getLong(EXTRA_ANNOUNCEMENT_START_AT, 0L).takeIf { it > 0L }
            ?: AnnouncementParser.parseTimestampAlias(
                listOf(
                    extras.getString("startAtMillis"),
                    extras.getString("startAt")
                ),
                defaultMillis = 0L
            ).takeIf { it > 0L }
            ?: 0L
        val updatedAtMillis = extras.getLong(EXTRA_ANNOUNCEMENT_UPDATED_AT, 0L).takeIf { it > 0L }
            ?: AnnouncementParser.parseTimestampAlias(
                listOf(
                    extras.getString("updatedAtMillis"),
                    extras.getString("updatedAt")
                ),
                defaultMillis = 0L
            ).takeIf { it > 0L }
            ?: 0L

        val isAnnouncementType = type.equals("announcement", ignoreCase = true)
        if (!fromExtraFlag && !isAnnouncementType && rawId == null) {
            return null
        }
        // Round 1 Area C (launch-extras spoof): no id, no request.
        // A title/body-only intent (any app can send one to the
        // exported MainActivity) must not mint a popup; with an id,
        // the ViewModel validates it against the stored/fetched
        // announcement before anything shows.
        val effectiveId = rawId ?: return null
        // Round 38 Area C (NEW-2): an id no Firestore
        // doc can carry (mega, slash, "." / "..",
        // reserved shape) mints no launch request at
        // all — see OrderedIdListStore.isValidAnnouncementId.
        if (!OrderedIdListStore.isValidAnnouncementId(effectiveId)) {
            return null
        }

        return AnnouncementLaunchRequest(
            announcementId = effectiveId,
            fallbackTitle = title,
            fallbackBody = body,
            fallbackUrl = url,
            fallbackIsUrgent = isUrgentRaw,
            fallbackImageUrl = imageUrl,
            // Fix 298: show-once state for the stale-tap refusal.
            fallbackShowOnce = showOnce,
            fallbackStartAtMillis = startAtMillis,
            fallbackUpdatedAtMillis = updatedAtMillis
        )
    }

    fun buildLaunchAppPendingIntent(
        context: Context,
        announcementId: String? = null,
        title: String? = null,
        body: String? = null,
        url: String? = null,
        isUrgent: Boolean = false,
        imageUrl: String? = null,
        // Fix 298: show-once state for the stale-tap refusal.
        showOnce: Boolean = false,
        startAtMillis: Long = 0L,
        updatedAtMillis: Long = 0L
    ): PendingIntent {
        val appContext = context.applicationContext
        // Round 13 Area C (P3-2): bounded extras — an unbounded
        // title/body/URL in a PendingIntent risks
        // TransactionTooLarge and renders whole on tap.
        // Round 53 Area A (F1): extras carry the
        // cleaned text — a controls-only title/
        // body reads absent, never unstripped.
        val cleanTitle = firstCleanSingleLineString(title)
            ?.truncateSurrogateSafe(MAX_ANNOUNCEMENT_TITLE_LENGTH)
        val cleanBody = firstCleanMultilineString(body)
            ?.truncateSurrogateSafe(MAX_ANNOUNCEMENT_BODY_LENGTH)
        val cleanUrl = url?.trim()?.takeIf { isValidHttpUrlWithHost(it) }
        val cleanImageUrl = imageUrl?.trim()?.takeIf { isValidHttpUrlWithHost(it) }
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            // Round 16 Area C (P3-14): data URI carries the
            // full id into PendingIntent identity (filterEquals
            // ignores extras) — a request-code hash collision
            // no longer merges two announcements' taps.
            data = android.net.Uri.parse(
                announcementPendingIntentData(
                    "launch",
                    announcementId ?: "${cleanTitle.orEmpty()}:${cleanBody.orEmpty()}"
                )
            )
            putExtra(EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION, true)
            if (!announcementId.isNullOrBlank()) {
                putExtra(EXTRA_ANNOUNCEMENT_ID, announcementId)
            }
            if (!cleanTitle.isNullOrBlank()) {
                putExtra(EXTRA_ANNOUNCEMENT_TITLE, cleanTitle)
            }
            if (!cleanBody.isNullOrBlank()) {
                putExtra(EXTRA_ANNOUNCEMENT_BODY, cleanBody)
            }
            if (!cleanUrl.isNullOrBlank()) {
                putExtra(EXTRA_ANNOUNCEMENT_URL, cleanUrl)
            }
            if (!cleanImageUrl.isNullOrBlank()) {
                putExtra(EXTRA_ANNOUNCEMENT_IMAGE_URL, cleanImageUrl)
            }
            if (isUrgent) {
                putExtra(EXTRA_ANNOUNCEMENT_URGENT, true)
            }
            // Fix 298: show-once state for the stale-tap refusal.
            if (showOnce) {
                putExtra(EXTRA_ANNOUNCEMENT_SHOW_ONCE, true)
            }
            if (startAtMillis > 0L) {
                putExtra(EXTRA_ANNOUNCEMENT_START_AT, startAtMillis)
            }
            if (updatedAtMillis > 0L) {
                putExtra(EXTRA_ANNOUNCEMENT_UPDATED_AT, updatedAtMillis)
            }
        }
        val seed = announcementId ?: "${cleanTitle.orEmpty()}:${cleanBody.orEmpty()}"
        val requestCode = (seed.hashCode() and 0x7FFFFFFF).coerceAtLeast(1)
        return PendingIntent.getActivity(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    // Round 11 Area C (P3-1): pure tray-post gate for the
    // notify()-time re-check. Signed out or deleting never
    // posts. With an expected account, every identity signal
    // present must agree with it — a Firebase uid or stored
    // active uid naming someone else means the account switched
    // during the banner download. No expected account (legacy
    // direct call, nothing stored at entry) keeps the old
    // signed-out-only behaviour.
    internal fun shouldPostTrayNotification(
        signedOut: Boolean,
        deletionInProgress: Boolean,
        expectedUserId: String?,
        storedActiveUserId: String?,
        firebaseUid: String?
    ): Boolean {
        if (signedOut || deletionInProgress) return false
        val expected = expectedUserId?.takeIf { it.isNotBlank() }
            ?: return true
        val stored = storedActiveUserId?.takeIf { it.isNotBlank() }
        val firebase = firebaseUid?.takeIf { it.isNotBlank() }
        if (stored != null && stored != expected) return false
        if (firebase != null && firebase != expected) return false
        // Identity vanished entirely (signed out without the
        // marker) — not this account's tray any more.
        return stored != null || firebase != null
    }

    fun showAnnouncementPushNotification(
        context: Context,
        title: String,
        body: String,
        announcementId: String? = null,
        url: String? = null,
        isUrgent: Boolean = false,
        imageUrl: String? = null,
        // Fix 298: show-once state for the stale-tap refusal.
        showOnce: Boolean = false,
        startAtMillis: Long = 0L,
        updatedAtMillis: Long = 0L,
        // Round 11 Area C (P3-1): the account this post belongs
        // to, re-checked at notify() (see shouldPostTrayNotification).
        expectedUserId: String? = null,
        // Round 18 Area C (P3-5): caller gate re-run AFTER the
        // banner download (up to the 15s deadline), just
        // before notify() — expiry / show-once / audience /
        // tombstone judged at entry can all go stale in that
        // window. False = do not post.
        // Round 19 Area C (P3-1): the gate is suspending so
        // it can RE-RESOLVE the audience from the database
        // at post time instead of judging against the
        // pre-download snapshot. This function is already
        // blocking (banner download), so the gate runs in
        // runBlocking; its reads are short Room aggregates.
        prePostGate: (suspend () -> Boolean)? = null
    ): Boolean {
        // Snapshot the active account when the caller did not
        // name one, so a switch during the banner download is
        // still caught at notify().
        val expectedUid = expectedUserId?.takeIf { it.isNotBlank() }
            ?: WidgetAndFloatingBridge.getStoredActiveUserId(
                context.applicationContext
            )
        // Round 13 Area C (P3-2): tray text bounded like the
        // parser/form caps, surrogate-safe.
        // Round 53 Area A (F1): judge after the
        // clean — a controls-only title fell back
        // to an invisible tray title instead of
        // the app name, and a controls-only body
        // posted an empty-looking tray item.
        val cleanTitle = firstCleanSingleLineString(title)
            ?.truncateSurrogateSafe(MAX_ANNOUNCEMENT_TITLE_LENGTH)
            ?: context.getString(R.string.app_name)
        val cleanBody = firstCleanMultilineString(body)
            ?.truncateSurrogateSafe(MAX_ANNOUNCEMENT_BODY_LENGTH)
            .orEmpty()
        if (cleanBody.isEmpty() &&
            firstCleanSingleLineString(title) == null
        ) return false

        ensureNotificationChannel(context)
        if (!canDeliverNotification(context)) return false

        val pendingIntent = buildLaunchAppPendingIntent(
            context = context,
            announcementId = announcementId,
            title = cleanTitle,
            body = cleanBody,
            url = url,
            isUrgent = isUrgent,
            imageUrl = imageUrl,
            showOnce = showOnce,
            startAtMillis = startAtMillis,
            updatedAtMillis = updatedAtMillis
        )
        // Fix 256: with a banner, the tray notification shows the picture
        // (BigPictureStyle); without one — or when the download fails —
        // it falls back to the text-only style exactly as before.
        val picture = downloadNotificationPicture(imageUrl)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(cleanTitle)
            .setContentText(cleanBody)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
        if (picture != null) {
            builder.setStyle(
                NotificationCompat.BigPictureStyle()
                    .bigPicture(picture)
                    .setBigContentTitle(cleanTitle)
                    .setSummaryText(cleanBody)
            )
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(cleanBody))
        }
        val notification = builder.build()

        // Round 16 Area C (P3-14): tray identity is the TAG
        // (full id), not hashCode()+4000 — two ids colliding
        // in 32 bits overwrote each other's tray copy. The
        // legacy hash id is cancelled at post time below so
        // an older build's copy does not duplicate.
        val traySeed = announcementId ?: "$cleanTitle:$cleanBody"
        val trayTag = announcementTrayTag(traySeed)
        // Round 8 Area C (P3): re-check sign-out at the notify()
        // itself. Every caller checked earlier, but the banner
        // download above can take seconds — a sign-out (or the
        // deletion marker) landing in that window still posted
        // the tray notification into the signed-out session.
        // Round 11 Area C (P3-1): deletion and an account switch
        // in that same window are re-checked too — the post
        // belongs to expectedUid and must not land in another
        // account's tray (or a deleting account's).
        val appContext = context.applicationContext
        if (!shouldPostTrayNotification(
                signedOut = WidgetAndFloatingBridge.isSignedOut(appContext),
                deletionInProgress =
                    WidgetAndFloatingBridge.isDeletionInProgress(appContext),
                expectedUserId = expectedUid,
                storedActiveUserId =
                    WidgetAndFloatingBridge.getStoredActiveUserId(appContext),
                firebaseUid = runCatching {
                    Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() }
                }.getOrNull()
            )
        ) {
            return false
        }
        // Round 18 Area C (P3-5): the caller's fresh gate,
        // after the download, at the post itself. A gate
        // that throws fails closed.
        if (prePostGate != null &&
            !runCatching { runBlocking { prePostGate() } }
                .getOrDefault(false)
        ) {
            return false
        }
        return try {
            val nm = NotificationManagerCompat.from(context)
            // Round 31 Area C (P4): reserved-id guard,
            // as in cancelTrayNotification — posting an
            // announcement must not cancel the update
            // tray (7001) on a hash collision.
            legacyTrayCancelId(traySeed)?.let { nm.cancel(it) }
            nm.notify(trayTag, ANNOUNCEMENT_TRAY_NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    // Fix 256: fetch the announcement banner for the tray notification.
    // Runs on the caller's background thread — never on main (guarded).
    // The bytes are capped and downscaled to 1024px so a phone photo
    // cannot blow up the notification path. Any failure (offline, bad
    // URL, slow host, oversized) returns null and the notification
    // falls back to the text-only style.
    private fun downloadNotificationPicture(imageUrl: String?): android.graphics.Bitmap? {
        // P3-6: strict https/no-userinfo via the shared rule.
        // Round 40 Area C (NEW9): fetch the encoded
        // form of an IRI banner.
        val url = imageUrl?.let { httpsUrlForOpening(it) }
            ?: return null
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return null
        // Round 14 Area C (P2-3): monotonic total deadline.
        val deadlineElapsedMillis =
            android.os.SystemClock.elapsedRealtime() + BANNER_TOTAL_DEADLINE_MILLIS
        return runCatching {
            // Round 42 Area C (F18): redirects are
            // followed manually (max 3), each hop
            // re-validated strict-https/public-host —
            // an auto-follow could land on loopback/
            // LAN. Content-Type must be image/* when
            // the server declares one.
            var currentUrl = url
            var openConnection: java.net.HttpURLConnection? = null
            var redirects = 0
            while (true) {
                val candidate = java.net.URL(currentUrl)
                    .openConnection()
                    as java.net.HttpURLConnection
                candidate.instanceFollowRedirects = false
                candidate.connectTimeout =
                    remainingTimeoutMillis(
                        deadlineElapsedMillis,
                        android.os.SystemClock
                            .elapsedRealtime(), 5_000
                    )
                candidate.readTimeout =
                    remainingTimeoutMillis(
                        deadlineElapsedMillis,
                        android.os.SystemClock
                            .elapsedRealtime(), 8_000
                    )
                candidate.doInput = true
                candidate.connect()
                val code = candidate.responseCode
                if (code in 301..308 && code != 304) {
                    val location = candidate
                        .getHeaderField("Location")
                    candidate.disconnect()
                    if (location.isNullOrBlank() ||
                        ++redirects > 3
                    ) return@runCatching null
                    val resolved = java.net.URL(
                        java.net.URL(currentUrl), location
                    ).toString()
                    currentUrl = httpsUrlForOpening(resolved)
                        ?: return@runCatching null
                    continue
                }
                openConnection = candidate
                break
            }
            val connection = openConnection
                ?: return@runCatching null
            // Round 12 Area C (P3-4): disconnect on EVERY path —
            // non-OK, oversized, undecodable and thrown alike.
            // The connection was never disconnected, so each
            // banner fetch held its socket until GC/timeout.
            try {
                if (android.os.SystemClock.elapsedRealtime() >=
                    deadlineElapsedMillis
                ) {
                    return@runCatching null
                }
                connection.readTimeout = remainingTimeoutMillis(
                    deadlineElapsedMillis,
                    android.os.SystemClock.elapsedRealtime(), 8_000
                )
                if (connection.responseCode != java.net.HttpURLConnection.HTTP_OK) {
                    return@runCatching null
                }
                val contentType = connection.contentType
                    ?.substringBefore(';')?.trim()
                    ?.lowercase()
                if (contentType != null &&
                    !contentType.startsWith("image/")
                ) {
                    return@runCatching null
                }
                val bytes = connection.inputStream.use { stream ->
                    val buffer = ByteArray(8192)
                    val out = java.io.ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        // Trickle guard (see deadline above):
                        // check BEFORE the blocking read and cap
                        // that read at the remaining time.
                        if (android.os.SystemClock.elapsedRealtime() >=
                            deadlineElapsedMillis
                        ) return@runCatching null
                        connection.readTimeout = remainingTimeoutMillis(
                            deadlineElapsedMillis,
                            android.os.SystemClock.elapsedRealtime(), 8_000
                        )
                        val read = stream.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > 4 * 1024 * 1024) return@runCatching null
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
                val bounds = android.graphics.BitmapFactory.Options()
                    .apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory
                    .decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    return@runCatching null
                }
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                var sampleSize = 1
                while (longest / sampleSize > 1024) sampleSize *= 2
                val options = android.graphics.BitmapFactory.Options()
                    .apply { inSampleSize = sampleSize }
                android.graphics.BitmapFactory
                    .decodeByteArray(bytes, 0, bytes.size, options)
            } finally {
                runCatching { connection.disconnect() }
            }
        }.getOrNull()
    }

    suspend fun handleIncomingFcmAnnouncement(
        context: Context,
        item: AnnouncementItem,
        nowMillis: Long = System.currentTimeMillis(),
        userIdOverride: String? = null,
        audienceContextOverride: AnnouncementAudienceContext? = null
    ): Boolean {
        val appContext = context.applicationContext
        val (resolvedUserId, resolvedAudience) = if (userIdOverride != null && audienceContextOverride != null) {
            userIdOverride to audienceContextOverride
        } else {
            val (dbUserId, dbAudience) = AnnouncementScheduledDispatcher.resolveAudienceContextFromDatabase(
                context = appContext,
                userIdOverride = userIdOverride,
                nowMillis = nowMillis
            )
            dbUserId to (audienceContextOverride ?: dbAudience)
        }

        // Round 8 Area C (P2): the FCM handler had NO store-owner
        // guard of its own — the service checked Firebase once at
        // receipt, then this handler ran async: a sign-out or
        // account switch in between posted to (and recorded
        // history/caps for) the previous account, and a switch
        // inherited the old store copies. ensureStoreOwner now
        // gates the handler, and re-checks inside the dispatch
        // lock below (the audience resolution + tombstone read
        // above the lock are the race window). A uid that no
        // longer matches the resolved audience user blocks: the
        // eligibility/history below belong to that user. Future
        // items keep the arming compromise (identity unproven at
        // boot still arms; fire-time dispatch decides) — the
        // signed-out marker blocks and clears either way.
        fun ownerGuardPasses(): Boolean {
            val check = AnnouncementScheduledDispatcher.ensureStoreOwner(
                appContext,
                forDispatch = !item.isScheduledForFuture(nowMillis),
                uidOverride = userIdOverride
            )
            return check is AnnouncementScheduledDispatcher.StoreOwnerCheck.Allowed &&
                (check.userId == null || check.userId == resolvedUserId)
        }
        if (!ownerGuardPasses()) return false

        // Round 4 Area C (P3): a tombstoned (deleted) announcement
        // is never saved, armed or posted — a redelivered
        // pre-delete push used to resurrect it through every path
        // below (future save included). The service checks too;
        // this covers direct handler calls and the race where the
        // delete lands between the service check and here.
        // Round 5 Area C (P2): version-aware expiry tombstone, and a
        // blocked stale delivery never removes/blocks a newer stored
        // copy (see AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone).
        val tombstoneEntries =
            AnnouncementHistoryStore.getTombstonedIds(appContext, resolvedUserId)
        if (AnnouncementHistoryStore.isTombstoneBlocking(
                tombstoneEntries, item.id, item.updatedAtMillis
            )
        ) {
            val storedVersion = AnnouncementScheduleStore
                .getAnnouncementById(appContext, item.id)?.updatedAtMillis
            if (AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(
                    tombstoneEntries, item.id, storedVersion
                )
            ) {
                // Round 9 Area C (P3-5): never destroy another
                // account's preserved pending copy here.
                val storedCopy = AnnouncementScheduleStore
                    .getAnnouncementById(appContext, item.id)
                val pendingOwner = storedCopy?.takeIf { it.isPendingWork }?.let {
                    AnnouncementScheduleStore.pendingOwnerOf(
                        it,
                        AnnouncementScheduleStore.pendingOwnerUserId(appContext)
                    )
                }
                if (pendingOwner == null || pendingOwner == resolvedUserId) {
                    AnnouncementScheduleStore.removeAnnouncement(
                        appContext, item.id, item.updatedAtMillis
                    )
                }
            }
            return false
        }

        // R4-D6: do NOT save the announcement before the decision. Saving first
        // persisted announcements that were never eligible (wrong audience) or
        // already done (milestone), so they lingered in the store and could be
        // re-dispatched later when eligibility changed. The future path saves
        // via scheduleOrDispatchAnnouncement; the show path saves below.
        if (item.isScheduledForFuture(nowMillis)) {
            // Round 8 Area C (P2): owner re-check inside the
            // dispatch lock, same as the immediate path — a
            // sign-out/switch landing during the tombstone read
            // must not leave this future copy saved/armed under
            // the previous account.
            AnnouncementScheduledDispatcher.withDispatchLock {
                if (ownerGuardPasses()) {
                    AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(
                        context = appContext,
                        item = item,
                        nowMillis = nowMillis
                    )
                }
            }
            return false
        }

        // Fix 168 (Round 10 L4-P3-2): the whole check-then-mark sequence
        // below runs under the dispatcher's mutex (withDispatchLock).
        // Before this, dispatchMutex guarded only the dispatcher runs,
        // and this FCM path ran unguarded — two concurrent redeliveries
        // could both pass wasPushDispatched, both post, and both mark.
        // The audience resolution above stays outside the lock (a
        // snapshot read, no shared-state mutation); everything from the
        // milestone check to the mark is atomic against dispatcher runs.
        // Value returns inside the block (bare `return` is not allowed
        // in the lock lambda).
        return AnnouncementScheduledDispatcher.withDispatchLock {
            // Round 8 Area C (P2): owner re-check INSIDE the lock —
            // the check at handler entry raced the audience/
            // tombstone reads; a sign-out/switch landing there
            // still posted. Inside the lock this is atomic
            // against dispatcher runs (the notify() sign-out
            // re-check covers the banner-download window after).
            if (!ownerGuardPasses()) {
                false
            } else if (MilestoneAnnouncementManager.isMilestoneAnnouncementId(item.id) &&
                (AnnouncementScheduleStore.wasPushDispatched(appContext, item.id) ||
                    MilestoneAnnouncementManager.isMilestoneCompletedForUser(appContext, resolvedUserId, item.id))
            ) {
                false
            } else if (!AnnouncementFrequencyStore.isEligibleForPush(
                    context = appContext,
                    userId = resolvedUserId,
                    announcement = item,
                    nowMillis = nowMillis,
                    audienceContext = resolvedAudience
                )
            ) {
                // R3-P2-38: do NOT mark dispatched on eligibility failure — the
                // reason is often transient (daily cap, 10-min gap). Marking here
                // lost the push forever when notification permission was later
                // granted or the cap reset. (Fix 165 below saves the item
                // instead, so the dispatcher — which re-checks eligibility —
                // can retry it when the cap resets.)
                // Fix 165 (Round 10 L4-P2-1): the item MUST be in the
                // store, or "not marked dispatched" is still "lost forever":
                // the poller already marked this version sent, so no
                // redelivery is coming. Save it (without overwriting a
                // pending local edit) so the dispatcher re-evaluates it when
                // the cap/gap resets — dispatchDueAnnouncements re-checks
                // eligibility on every run, so a still-ineligible item never
                // posts spuriously. An acted-on version is the one permanent
                // suppression: saving that would only linger until expiry.
                if (!AnnouncementFrequencyStore.hasActedOnVersion(appContext, resolvedUserId, item)) {
                    AnnouncementScheduleStore.saveAnnouncement(appContext, item, preservePendingLocalEdit = true)
                }
                false
            } else if (AnnouncementScheduleStore.wasPushDispatched(appContext, item.id, item.updatedAtMillis)) {
                // Fix R5-A-P3-8 (Round 5): the immediate FCM path never checked
                // wasPushDispatched, so a redelivered push could show the same
                // announcement twice. The milestone branch above already checks
                // it; this covers every other announcement. A failed post does
                // not mark dispatched (R3-P2-38), so a genuine retry still works.
                // Fix 119 (Round 7 A-P2-1): version-aware — a re-push of a newer
                // version (an edit, or an unpause) must flow.
                false
            } else {
                // R4-D6: only now — the announcement passed every check and is about
                // to be shown — does it belong in the store.
                // Fix R5-S-P3-1 (Round 5): a push must not overwrite a pending
                // local edit of the same announcement.
                AnnouncementScheduleStore.saveAnnouncement(appContext, item, preservePendingLocalEdit = true)
                // Round 20 Area C (P3-3): the stored copy as
                // the banner download starts; the pre-post
                // gate below requires it unchanged at the
                // post (pause / edit / retract / delete
                // during the download blocks).
                // Round 21 Area C (P3-1): unchanged is not
                // enough — the baseline must BE the incoming
                // announcement. saveAnnouncement preserves a
                // newer stored copy / pending local edit
                // instead of overwriting it, so a stale
                // delivery's baseline differed from the
                // incoming item, yet the gate passed on
                // current == baseline and the post (and the
                // eligibility / dispatched / tombstone
                // judgements) ran on the STALE incoming
                // content — resurrecting the pre-edit /
                // pre-pause form, then marking its older
                // version dispatched. The dispatcher never
                // has this hole (its gate is current ==
                // item, the stored copy it judges). A
                // differing baseline now fails the delivery
                // outright: nothing posts, nothing is
                // marked or recorded, and the preserved
                // copy stays for the dispatcher / the
                // service's retry worker to judge on its
                // OWN content, version and owner. Two
                // baselines are still the incoming
                // announcement: identical content + version
                // differing only in the local-only pending
                // flags/owner saveAnnouncement itself
                // rewrites, and no baseline at all (the
                // save was cap-evicted — no copy supersedes
                // the delivery, and the gate still requires
                // it absent at the post).
                val storedBaseline =
                    AnnouncementScheduleStore.getAnnouncementById(appContext, item.id)
                val baselineSupersedesIncoming = storedBaseline != null &&
                    (storedBaseline.updatedAtMillis != item.updatedAtMillis ||
                        !AnnouncementScheduleStore.sameAnnouncementContent(
                            storedBaseline, item
                        ))
                val shown = if (baselineSupersedesIncoming) {
                    false
                } else showAnnouncementPushNotification(
                    context = appContext,
                    title = item.title,
                    body = item.body,
                    announcementId = item.id,
                    url = item.buttonUrl,
                    isUrgent = item.isUrgent,
                    imageUrl = item.imageUrl,
                    // Fix 298: show-once state for the stale-tap refusal.
                    showOnce = item.showOnce,
                    startAtMillis = item.effectiveStartAtMillis,
                    updatedAtMillis = item.updatedAtMillis,
                    // Round 11 Area C (P3-1): tray re-check uid.
                    expectedUserId = resolvedUserId,
                    // Round 20 Area C (P3-3): the dispatcher's
                    // pre-post gate, twinned onto the FCM
                    // immediate path — it had none, so the
                    // banner download (up to the 15s deadline)
                    // straddled expiry, an audience change
                    // (daily target completed meanwhile),
                    // show-once/cap consumption by a popup,
                    // and a retract/pause/delete, and the tray
                    // post landed on entry-time judgements.
                    // Re-judge everything fresh at the post:
                    // owner, stored copy unchanged, window,
                    // milestone, tombstone, dispatched, and
                    // eligibility (expiry / show-once /
                    // audience / caps) on a re-resolved
                    // audience. A caller-supplied audience
                    // override is the caller's asserted
                    // snapshot and stays (production passes
                    // none, so production re-resolves).
                    prePostGate = {
                        val postNowMillis = maxOf(
                            nowMillis, System.currentTimeMillis()
                        )
                        val current = AnnouncementScheduleStore
                            .getAnnouncementById(appContext, item.id)
                        val gatePasses = ownerGuardPasses() &&
                            current == storedBaseline &&
                            postNowMillis in
                                item.effectiveStartAtMillis..item.endAtMillis &&
                            !(MilestoneAnnouncementManager
                                .isMilestoneAnnouncementId(item.id) &&
                                (AnnouncementScheduleStore
                                    .wasPushDispatched(appContext, item.id) ||
                                    MilestoneAnnouncementManager
                                        .isMilestoneCompletedForUser(
                                            appContext, resolvedUserId, item.id
                                        ))) &&
                            !AnnouncementScheduleStore.wasPushDispatched(
                                appContext, item.id, item.updatedAtMillis
                            ) &&
                            !AnnouncementHistoryStore.isTombstoneBlocking(
                                AnnouncementHistoryStore.getTombstonedIds(
                                    appContext, resolvedUserId
                                ),
                                item.id, item.updatedAtMillis
                            )
                        if (!gatePasses) {
                            false
                        } else {
                            val (postUserId, postAudience) =
                                if (audienceContextOverride != null) {
                                    resolvedUserId to resolvedAudience
                                } else {
                                    AnnouncementScheduledDispatcher
                                        .resolveAudienceContextFromDatabase(
                                            context = appContext,
                                            userIdOverride = resolvedUserId,
                                            nowMillis = postNowMillis
                                        )
                                }
                            postUserId == resolvedUserId &&
                                AnnouncementFrequencyStore.isEligibleForPush(
                                    context = appContext,
                                    userId = resolvedUserId,
                                    announcement = item,
                                    nowMillis = postNowMillis,
                                    audienceContext = postAudience
                                )
                        }
                    }
                )
                if (shown) {
                    // R3-P2-38: mark dispatched only once the push was actually
                    // posted — a failed post (e.g. permission denied) must not
                    // consume the announcement. Fix 119 (Round 7 A-P2-1): stamp
                    // the version, so a later re-push of a newer version flows.
                    AnnouncementScheduleStore.markPushDispatched(appContext, item.id, item.updatedAtMillis)
                    // Fix 73: record the push as a show of THIS announcement too,
                    // so maxShowsPerDay counts pushes (not just popups).
                    AnnouncementFrequencyStore.recordPushShown(appContext, resolvedUserId, item, nowMillis)
                    AnnouncementHistoryStore.recordAnnouncement(
                        context = appContext,
                        userId = resolvedUserId,
                        announcement = item,
                        status = AnnouncementHistoryStore.STATUS_PUSHED,
                        recordedAtMillis = nowMillis
                    )
                }
                shown
            }
        }
    }

    fun resetForTest(context: Context) {
        AnnouncementScheduledDispatcher.resetForTest(context)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
