package com.example.widget

import com.example.safeGetString

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.RemoteViews
import com.example.MainActivity
import com.example.R
import com.example.floating.FloatingCounterManager
import com.example.ui.components.formatNumber

class OneCroreWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        // Round 5 Area A P3: same push lock as
        // updateAllWidgetsWithCounts — a system update must not
        // interleave with a counts push.
        // Round 6 Area A P3: the cached-counts READ also runs
        // inside the lock, and the push is recorded in the dedup
        // state. Reading outside let a stale cache snapshot land
        // after a newer push; not recording it meant the next
        // updateAllWidgetsWithCounts with the pre-update numbers
        // deduped away, leaving the stale system-update values
        // on screen.
        synchronized(pushLock) {
        val (cachedToday, cachedTotal) = WidgetAndFloatingBridge.getCachedCounts(context)
        val isFloatingRunning = FloatingCounterManager.isRunning(context)
        for (appWidgetId in appWidgetIds) {
            // Round 4 Area A P3: a FRESH RemoteViews per widget id —
            // RemoteViews is a mutable action list, and handing the
            // same instance to several ids lets one widget's update
            // alias another's (stale counts/buttons on the second
            // widget until the next push).
            val views = buildRemoteViews(
                context, cachedToday, cachedTotal,
                isFloatingRunning = isFloatingRunning,
                small = isSmallWidget(appWidgetManager, appWidgetId)
            )
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
        lastPushedToday = cachedToday
        lastPushedTotal = cachedTotal
        lastPushedFloating = isFloatingRunning
        lastPushedUserId = WidgetAndFloatingBridge.getStoredActiveUserId(context)
        }
        // Also refresh asynchronously from the local Room database to guarantee exact live values
        WidgetAndFloatingBridge.refreshWidgetsFromDatabaseAsync(context)
    }

    // Fix 157: resize par layout badle — chhota size compact layout,
    // bara size poora. Dedup reset lazmi warna same counts par purana
    // layout chipka rehta tha.
    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        synchronized(pushLock) {
            lastPushedToday = null
            lastPushedTotal = null
            lastPushedFloating = null
        }
        onUpdate(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        // Round 2 Area A P3-15: this receiver is exported (the
        // system sends APPWIDGET_UPDATE), so any app could broadcast
        // the custom actions and toggle the floating pill. Custom
        // actions are honoured only with the per-install token our
        // own PendingIntent carries.
        if (intent.action == ACTION_WIDGET_ENABLE_FLOATING_BROADCAST ||
            intent.action == ACTION_WIDGET_REFRESH
        ) {
            val expected = widgetActionToken(context)
            // Round 13 Area A P3-8: blank = token could not be
            // persisted; custom actions stay disabled rather
            // than trusting an unverified token.
            if (expected.isBlank() ||
                intent.getStringExtra(EXTRA_WIDGET_TOKEN) != expected
            ) return
        }
        when (intent.action) {
            ACTION_WIDGET_ENABLE_FLOATING_BROADCAST -> {
                handleFloatingButtonFromWidget(context)
            }
            ACTION_WIDGET_REFRESH -> {
                WidgetAndFloatingBridge.refreshWidgetsFromDatabaseAsync(context)
            }
        }
    }

    companion object {
        // Round 5 Area A P3: push dedup state + token creation
        // are touched from the main thread, the bridge IO scope
        // and broadcast receivers concurrently. Unsynchronized,
        // two pushes interleaved (older counts landing after
        // newer, dedup vars describing neither) and two first
        // token calls minted DIFFERENT tokens — the PendingIntent
        // carried one, prefs kept the other, every widget tap
        // failed the token check.
        private val pushLock = Any()
        private val tokenLock = Any()
        private var lastPushedToday: Long? = null
        private var lastPushedTotal: Long? = null
        private var lastPushedFloating: Boolean? = null
        // Round 2 Area A P2-6: the dedup is keyed by owner too — the
        // same numbers for a different user are a different push
        // (and a stale push for the previous user is dropped below).
        private var lastPushedUserId: String? = null

        // Round 28 Area A F2 test seam: what the launcher
        // was last told (today, total, owner).
        internal fun lastPushedWidgetStateForTest():
            Triple<Long?, Long?, String?> = synchronized(pushLock) {
                Triple(lastPushedToday, lastPushedTotal, lastPushedUserId)
            }
        const val EXTRA_WIDGET_TOKEN = "extra_one_crore_widget_token"
        private const val TOKEN_PREFS_NAME = "one_crore_widget_token_prefs"
        private const val KEY_WIDGET_TOKEN = "widget_action_token"

        // Round 13 Area A P3-8: a token whose commit() failed
        // lives only in prefs memory — embedding it in a
        // PendingIntent unverified meant every widget tap
        // failed the token check after process death, with no
        // retry. Track it so later calls retry the commit;
        // until it persists, callers get "" and embed nothing.
        private var unverifiedWidgetToken: String? = null

        /** Retry a token commit; true only when it persisted. */
        internal fun persistWidgetToken(
            attempts: Int = 3,
            commit: () -> Boolean
        ): Boolean {
            repeat(attempts.coerceAtLeast(1)) {
                if (commit()) return true
            }
            return false
        }

        /**
         * Round 39 Area A F2: a stored token is
         * trusted only in the exact shape this
         * app mints — a canonical 36-char UUID
         * (8-4-4-4-12 hex, as UUID.toString
         * writes). A corrupt/legacy mega-string
         * in prefs was embedded whole in every
         * widget PendingIntent extra (parcel
         * TransactionTooLarge / dead buttons)
         * and never regenerated. Pure for tests.
         */
        internal fun isValidWidgetToken(
            token: String?
        ): Boolean {
            if (token == null || token.length != 36) {
                return false
            }
            for (i in token.indices) {
                val c = token[i]
                val ok = if (i == 8 || i == 13 ||
                    i == 18 || i == 23
                ) {
                    c == '-'
                } else {
                    c in '0'..'9' || c in 'a'..'f' ||
                        c in 'A'..'F'
                }
                if (!ok) return false
            }
            return true
        }

        /** Only a persisted, well-formed token
         *  may be embedded. */
        internal fun shouldEmbedWidgetToken(token: String): Boolean =
            isValidWidgetToken(token)

        internal fun widgetActionToken(context: Context): String =
            synchronized(tokenLock) { widgetActionTokenLocked(context) }

        private fun widgetActionTokenLocked(context: Context): String {
            val prefs = context.applicationContext
                .getSharedPreferences(TOKEN_PREFS_NAME, Context.MODE_PRIVATE)
            // Round 39 Area A F2: a malformed
            // stored token (any length/shape)
            // reads as missing — regenerate and
            // persist over it below, exactly
            // like the no-token path, instead of
            // embedding it forever. (An
            // unverified token is always a fresh
            // UUID, so it passes the shape check
            // and still retries its commit.)
            val existing = prefs.safeGetString(KEY_WIDGET_TOKEN, null)
                ?.takeIf { isValidWidgetToken(it) }
            if (existing != null && existing != unverifiedWidgetToken) {
                return existing
            }
            val token = existing ?: java.util.UUID.randomUUID().toString()
            // Round 3 Area A P3: commit, not apply — a PendingIntent
            // carrying this token can outlive the process, and an
            // async apply lost on process death made every widget
            // tap fail the token check after restart.
            // P3-8: the commit result was ignored — retry it,
            // and never hand out a token that did not persist.
            val persisted = persistWidgetToken {
                prefs.edit().putString(KEY_WIDGET_TOKEN, token).commit()
            }
            return if (persisted) {
                unverifiedWidgetToken = null
                token
            } else {
                unverifiedWidgetToken = token
                ""
            }
        }

        private fun Intent.putWidgetToken(context: Context) {
            val token = widgetActionToken(context)
            if (shouldEmbedWidgetToken(token)) {
                putExtra(EXTRA_WIDGET_TOKEN, token)
            }
        }

        // Round 2 Area A P3-15: MainActivity is exported; only the
        // three known widget actions may ride its intent extra.
        fun sanitizeWidgetAction(action: String?): String? =
            action?.takeIf {
                it == ACTION_WIDGET_ADD_CUSTOM ||
                    it == ACTION_WIDGET_OPEN_COUNTER ||
                    it == ACTION_WIDGET_ENABLE_FLOATING
            }

        // Round 3 Area A P3: the whitelist alone let any app drive
        // MainActivity's widget actions (e.g. enable the floating
        // pill) by sending the extra itself. The action is honoured
        // only with the per-install token our PendingIntents carry.
        fun verifiedWidgetAction(context: Context, intent: Intent?): String? {
            val action = sanitizeWidgetAction(
                intent?.getStringExtra(EXTRA_WIDGET_ACTION)
            ) ?: return null
            val expected = widgetActionToken(context)
            return if (expected.isNotBlank() &&
                intent?.getStringExtra(EXTRA_WIDGET_TOKEN) == expected
            ) {
                action
            } else {
                null
            }
        }
        const val EXTRA_WIDGET_ACTION = "extra_one_crore_widget_action"
        const val ACTION_WIDGET_ADD_CUSTOM = "widget_action_add_custom"
        const val ACTION_WIDGET_OPEN_COUNTER = "widget_action_open_counter"
        const val ACTION_WIDGET_ENABLE_FLOATING = "widget_action_enable_floating"

        const val ACTION_WIDGET_ENABLE_FLOATING_BROADCAST =
            "com.example.widget.ACTION_WIDGET_ENABLE_FLOATING_BROADCAST"
        const val ACTION_WIDGET_REFRESH =
            "com.example.widget.ACTION_WIDGET_REFRESH"

        private const val REQ_ADD_CUSTOM = 3101
        private const val REQ_OPEN_COUNTER = 3102
        private const val REQ_FLOATING = 3103
        private const val REQ_ROOT_OPEN = 3104

        fun handleFloatingButtonFromWidget(context: Context): Boolean {
            val appContext = context.applicationContext
            // R3-P2-16: the widget toggle is the MAIN floating button, but a
            // GROUP pill may be the one running. Toggling while any pill is
            // running must stop it — the old isMainRunning check missed the
            // group pill and startFloatingButton then replaced it with Main.
            if (FloatingCounterManager.isRunning(appContext)) {
                FloatingCounterManager.stopFloatingButton(appContext)
                return false
            }
            // R3-P2-27: never start the pill before any sign-in — taps made
            // under the fallback id were orphaned on sign-in. Open the app
            // instead so the user can sign in first.
            if (!WidgetAndFloatingBridge.hasRealUserId(appContext)) {
                val launchIntent = Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                runCatching { appContext.startActivity(launchIntent) }
                updateAllWidgetsState(appContext)
                return false
            }
            return if (FloatingCounterManager.canDrawOverlays(appContext)) {
                FloatingCounterManager.startFloatingButton(appContext)
            } else {
                FloatingCounterManager.setPendingStartAfterPermission(appContext, true)
                val launchIntent = Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(EXTRA_WIDGET_ACTION, ACTION_WIDGET_ENABLE_FLOATING)
                    putWidgetToken(appContext)
                }
                val startedMain = runCatching {
                    appContext.startActivity(launchIntent)
                    true
                }.getOrDefault(false)
                if (!startedMain) {
                    FloatingCounterManager.openOverlayPermissionSettings(appContext)
                }
                updateAllWidgetsState(appContext)
                false
            }
        }

        internal fun isSmallWidget(manager: AppWidgetManager, id: Int): Boolean {
            val o = runCatching { manager.getAppWidgetOptions(id) }.getOrNull() ?: return false
            val w = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
            val h = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
            return (w in 1 until 150) || (h in 1 until 110)
        }

        fun buildRemoteViews(
            context: Context,
            todayCount: Long,
            totalCount: Long,
            // R3-P2-16: the widget shows the ON state whenever ANY pill is
            // running, not only Main — a running group pill used to read OFF.
            isFloatingRunning: Boolean = FloatingCounterManager.isRunning(context),
            small: Boolean = false
        ): RemoteViews {
            val appContext = context.applicationContext
            val views = RemoteViews(
                appContext.packageName,
                if (small) R.layout.widget_one_crore_small else R.layout.widget_one_crore
            )

            views.setTextViewText(R.id.widget_today_count, formatNumber(com.example.boundedDisplayCount(todayCount)))
            // Round 44 Area A F6: total renders
            // clamped to the sane bound, never raw.
            views.setTextViewText(R.id.widget_total_count, formatNumber(com.example.boundedDisplayTotal(totalCount)))

            // Round 29 Area A F4: spoken names for the
            // three buttons (real <Button> elements in
            // the layout now, so TalkBack also gets the
            // button class — RemoteViews has no public
            // className setter). The floating toggle's
            // description carries its state, set below
            // with the ON/OFF rendering.
            if (!small) views.setContentDescription(
                R.id.widget_btn_add_custom,
                "Add custom amount"
            )
            views.setContentDescription(
                R.id.widget_btn_open_counter,
                "Open counter"
            )

            // 1. "Add Custom" -> opens the Counter page with the Add Custom Amount dialog open
            val addCustomIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_WIDGET_ACTION, ACTION_WIDGET_ADD_CUSTOM)
                putWidgetToken(appContext)
            }
            val addCustomPendingIntent = PendingIntent.getActivity(
                appContext,
                REQ_ADD_CUSTOM,
                addCustomIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (!small) views.setOnClickPendingIntent(R.id.widget_btn_add_custom, addCustomPendingIntent)

            // 2. "Open Counter" -> opens the Counter page directly
            val openCounterIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_WIDGET_ACTION, ACTION_WIDGET_OPEN_COUNTER)
                putWidgetToken(appContext)
            }
            val openCounterPendingIntent = PendingIntent.getActivity(
                appContext,
                REQ_OPEN_COUNTER,
                openCounterIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_open_counter, openCounterPendingIntent)

            // 3. "Floating Button" / "Floating ON" -> toggles the floating button ON/OFF
            if (!small && isFloatingRunning) {
                views.setInt(
                    R.id.widget_btn_floating,
                    "setBackgroundResource",
                    R.drawable.bg_widget_black_pill
                )
                views.setTextColor(R.id.widget_btn_floating, Color.WHITE)
                views.setTextViewText(R.id.widget_btn_floating, "Floating ON")
                views.setContentDescription(
                    R.id.widget_btn_floating,
                    "Floating button on. Tap to turn off"
                )
            } else if (!small) {
                views.setInt(
                    R.id.widget_btn_floating,
                    "setBackgroundResource",
                    R.drawable.bg_widget_white_pill
                )
                views.setTextColor(R.id.widget_btn_floating, Color.BLACK)
                views.setTextViewText(R.id.widget_btn_floating, "Floating Button")
                views.setContentDescription(
                    R.id.widget_btn_floating,
                    "Floating button off. Tap to turn on"
                )
            }
            val floatingBroadcastIntent = Intent(appContext, OneCroreWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_ENABLE_FLOATING_BROADCAST
                putWidgetToken(appContext)
            }
            val floatingPendingIntent = PendingIntent.getBroadcast(
                appContext,
                REQ_FLOATING,
                floatingBroadcastIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (!small) views.setOnClickPendingIntent(R.id.widget_btn_floating, floatingPendingIntent)

            // Tapping the counts header also opens the Counter screen.
            // Round 31 Area A F7: the root is clickable, so
            // it needs a spoken name too — TalkBack landed
            // on a nameless clickable covering the counts.
            views.setContentDescription(
                R.id.widget_root,
                "Open counter"
            )
            views.setOnClickPendingIntent(R.id.widget_root, openCounterPendingIntent)

            return views
        }

        fun updateAllWidgetsState(context: Context) {
            val appContext = context.applicationContext
            // Round 7 Area A P3: read+push under the push lock
            // (reentrant) — reading the cache outside let a
            // stale snapshot land after a newer counts push
            // and dedup then froze it on screen.
            synchronized(pushLock) {
                val (cachedToday, cachedTotal) =
                    WidgetAndFloatingBridge.getCachedCounts(appContext)
                updateAllWidgetsWithCounts(appContext, cachedToday, cachedTotal)
            }
        }

        fun updateAllWidgetsWithCounts(
            context: Context,
            todayCount: Long,
            totalCount: Long,
            // Round 2 Area A P2-6: owner of these counts. A push for
            // a user who is no longer active (switch/sign-out raced
            // the collector) is dropped instead of rendering the
            // previous user's numbers on the widget.
            userId: String? = null
        ) {
            // Round 5 Area A P3: the whole check-push-record
            // sequence is one critical section (see pushLock).
            synchronized(pushLock) {
            val appContext = context.applicationContext
            val activeUserId = WidgetAndFloatingBridge.getStoredActiveUserId(appContext)
            val ownerId = userId?.trim()?.takeIf { it.isNotBlank() }
            if (ownerId != null && ownerId != activeUserId) return
            val effectiveUserId = ownerId ?: activeUserId
            // Round 44 Area A F6: clamp once at the
            // push choke — cache, dedup state and
            // render all carry the bounded total.
            val safeToday =
                com.example.boundedDisplayCount(todayCount)
            val safeTotal =
                com.example.boundedDisplayTotal(totalCount)
            WidgetAndFloatingBridge.cacheLatestCounts(
                appContext, safeToday, safeTotal, userId = effectiveUserId
            )
            // R3-P2-16: same as buildRemoteViews — ON whenever any pill runs.
            val isFloatingRunning = FloatingCounterManager.isRunning(appContext)
        if (lastPushedToday == safeToday && lastPushedTotal == safeTotal && lastPushedFloating == isFloatingRunning && lastPushedUserId == effectiveUserId) return
            runCatching {
                val manager = AppWidgetManager.getInstance(appContext) ?: return
                val component = ComponentName(appContext, OneCroreWidgetProvider::class.java)
                val ids = manager.getAppWidgetIds(component)
                if (ids != null && ids.isNotEmpty()) {
                    for (id in ids) {
                        // Round 4 Area A P3: fresh RemoteViews per
                        // id (see onUpdate) — never share one
                        // instance across widgets.
                        manager.updateAppWidget(
                            id,
                            buildRemoteViews(
                                context = appContext,
                                todayCount = safeToday,
                                totalCount = safeTotal,
                                isFloatingRunning = isFloatingRunning,
                                small = isSmallWidget(manager, id)
                            )
                        )
                    }
                } else {
                    manager.updateAppWidget(
                        component,
                        buildRemoteViews(
                            context = appContext,
                            todayCount = safeToday,
                            totalCount = safeTotal,
                            isFloatingRunning = isFloatingRunning
                        )
                    )
                }
                // C-P3-7: remember the push ONLY after it succeeded. The old
                // code recorded it first, so one failed push froze the widget
                // on stale numbers until the counts changed or the process
                // died — the dedup guard kept skipping every retry.
                lastPushedToday = safeToday
                lastPushedTotal = safeTotal
                lastPushedFloating = isFloatingRunning
                lastPushedUserId = effectiveUserId
            }
            }
        }
    }
}
