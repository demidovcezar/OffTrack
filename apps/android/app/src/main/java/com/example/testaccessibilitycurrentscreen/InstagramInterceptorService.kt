package com.example.testaccessibilitycurrentscreen

import android.accessibilityservice.AccessibilityService
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Records how long the user stays in Instagram Reels. After [INTERVENTION_AFTER_MS] in one visit it asks
 * "Ai terminat?" once; "Gata, ies" sends the user home, "Mod calm" covers Reels until they leave Instagram.
 * A reel opened on purpose is recorded as such, without card, until the user swipes on ([ReelViewerPolicy]).
 * Non-Instagram foreground changes are needed to detect when the Reels session (and calm mode) ends.
 */
class InstagramInterceptorService : AccessibilityService() {

    private var activeStart: Long? = null
    private var activeOnPurpose = false
    private var lastNotifiedAt = 0L
    private var calmOn = false
    private var ignoreReelsUntil = 0L
    private val policy = ReelViewerPolicy()
    private var lastLoggedScreen: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val overlays by lazy { Overlays(this) }

    private val askUser = Runnable {
        if (activeStart == null || calmOn || overlays.interventionShowing) return@Runnable
        overlays.showIntervention(
            CityNumbers.minutesToNextRuin(this),
            { answerLeave() },
            { answerCalm() },
            { answerSnooze() }
        )
    }

    /** The 3 minutes of an on-purpose reel are over, even if Instagram sent no event meanwhile. */
    private val purposeOver = Runnable {
        apply(policy.onScreen(Screen.VIEWER, SystemClock.elapsedRealtime(), calmOn) ?: return@Runnable)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Reels events",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply { description = "Alerts when Instagram Reels is opened" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        // Resume an interval that was still open when the service last stopped.
        val open = ReelsEventStore.openSession(this)
        activeStart = open?.start
        activeOnPurpose = open?.onPurpose == true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val packageName = event.packageName?.toString() ?: return

        if (packageName != INSTAGRAM_PACKAGE) {
            // Our own overlays are windows of this package: they must not look like leaving Instagram.
            if (packageName == this.packageName && (overlays.interventionShowing || overlays.calmShowing)) return
            // The keyboard opens over Instagram: typing a message is not leaving it.
            if (packageName == keyboardPackage()) return
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                policy.onLeft(SystemClock.elapsedRealtime())
                exitReels()
                // The status bar and notification shade are not "leaving Instagram".
                if (packageName != SYSTEM_UI_PACKAGE) calmOn = false
            }
            return
        }

        if (isClipsTabClick(event)) {
            policy.onScreen(Screen.REELS_TAB, SystemClock.elapsedRealtime(), calmOn)
            handler.removeCallbacks(purposeOver)
            enterReels("Reels tab pressed")
            return
        }

        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            return
        }

        val root = rootInActiveWindow ?: return
        // A dialog or another app's window can be the active one: it says nothing about the screen below.
        if (root.packageName?.toString() != INSTAGRAM_PACKAGE) return

        val screen = screenOf(root)
        // Exactly one author visible: mid-swipe there are two, and then the reel is not known yet.
        // shortcut: two reels in a row by one author look like one; use the pager position if that matters.
        val reel = if (screen == Screen.VIEWER) {
            visibleNodes(root, REEL_AUTHOR_ID).singleOrNull()?.text?.toString()
        } else {
            null
        }
        val mode = policy.onScreen(screen, SystemClock.elapsedRealtime(), calmOn, reel)
        logScreen(root, screen, reel)
        apply(mode ?: return)
    }

    private fun apply(mode: Mode) {
        handler.removeCallbacks(purposeOver)
        when (mode) {
            Mode.NONE -> exitReels()
            Mode.ON_PURPOSE -> watchOnPurpose()
            Mode.COUNTED, Mode.COVER -> enterReels("Reels screen open")
        }
    }

    /** null = not recognised (thread without a tab bar, comments, loading). */
    private fun screenOf(root: AccessibilityNodeInfo): Screen? {
        if (isTabSelected(root, CLIPS_TAB_ID)) return Screen.REELS_TAB
        if (visibleNodes(root, REEL_VIEWER_ID).isNotEmpty()) return Screen.VIEWER
        if (visibleNodes(root, DM_COMPOSER_ID).isNotEmpty()) return Screen.DM
        return TABS.entries.firstOrNull { isTabSelected(root, it.key) }?.value
    }

    private fun visibleNodes(root: AccessibilityNodeInfo, viewId: String): List<AccessibilityNodeInfo> =
        root.findAccessibilityNodeInfosByViewId(viewId).orEmpty().filter { it.isVisibleToUser }

    /** For `adb logcat -s InstagramInterceptor`: which screen was seen and which of our ids are on it. No texts. */
    private fun logScreen(root: AccessibilityNodeInfo, screen: Screen?, reel: String?) {
        val ids = (TABS.keys + listOf(CLIPS_TAB_ID, REEL_VIEWER_ID, REEL_AUTHOR_ID, DM_COMPOSER_ID))
            .filter { visibleNodes(root, it).isNotEmpty() }
            .joinToString { it.substringAfter('/') }
        val line = "screen=$screen origin=${policy.origin} reel=${reel?.hashCode()} ids=$ids"
        if (line == lastLoggedScreen) return
        lastLoggedScreen = line
        Log.d(TAG, line)
    }

    private fun keyboardPackage(): String? =
        Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')

    private fun enterReels(reason: String) {
        if (System.currentTimeMillis() < ignoreReelsUntil) return
        if (calmOn) {
            // Calm mode: Reels are covered and no time is recorded.
            closeSession()
            if (!overlays.calmShowing) overlays.showCalm({ goToMessages() }, { leaveInstagram() })
            return
        }
        if (activeStart != null && !activeOnPurpose) return
        startSession(onPurpose = false)
        handler.postDelayed(askUser, INTERVENTION_AFTER_MS)
        notifyReelsDetected(reason)
    }

    /** An allowed reel: its time is recorded as on purpose, with no card and no calm screen. */
    private fun watchOnPurpose() {
        if (System.currentTimeMillis() < ignoreReelsUntil) return
        handler.removeCallbacks(askUser)
        overlays.hideIntervention()
        overlays.hideCalm()
        if (activeStart == null || !activeOnPurpose) startSession(onPurpose = true)
        policy.purposeLeftMs(SystemClock.elapsedRealtime())?.let { handler.postDelayed(purposeOver, it) }
    }

    /** The store closes whatever session is still open. */
    private fun startSession(onPurpose: Boolean) {
        val now = System.currentTimeMillis()
        activeStart = now
        activeOnPurpose = onPurpose
        ReelsEventStore.start(this, now, onPurpose)
    }

    private fun exitReels() {
        handler.removeCallbacks(askUser)
        handler.removeCallbacks(purposeOver)
        overlays.hideIntervention()
        overlays.hideCalm()
        closeSession()
    }

    private fun closeSession() {
        if (activeStart == null) return
        activeStart = null
        ReelsEventStore.closeOpen(this, System.currentTimeMillis())
        Log.d(TAG, "Reels session closed")
    }

    /** "Gata, ies": remember the decision and send the user home. */
    private fun answerLeave() {
        DecisionStore.add(this, DECISION_LEAVE)
        // Instagram may still report Reels for a moment while it goes away: do not start a new visit.
        ignoreReelsUntil = System.currentTimeMillis() + LEAVE_GRACE_MS
        exitReels()
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    /** "Mod calm": the visit ends, Reels are covered until the user leaves Instagram. */
    private fun answerCalm() {
        DecisionStore.add(this, DECISION_CALM)
        calmOn = true
        handler.removeCallbacks(askUser)
        overlays.hideIntervention()
        closeSession()
        overlays.showCalm({ goToMessages() }, { leaveInstagram() })
    }

    /** "Mai stau 10 min": ask once more later if the visit goes on. */
    private fun answerSnooze() {
        overlays.hideIntervention()
        handler.postDelayed(askUser, SNOOZE_MS)
    }

    /** "Du-mă la mesaje": press Instagram's messages tab (the calm screen goes away when Reels are left). */
    private fun goToMessages() {
        // A tab hidden behind the reel viewer would take the click and change nothing: go back instead.
        var node = rootInActiveWindow?.let { visibleNodes(it, DIRECT_TAB_ID).firstOrNull() }
        while (node != null && !node.isClickable) node = node.parent
        val clicked = node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        if (!clicked) performGlobalAction(GLOBAL_ACTION_BACK)
    }

    /** "Ies din Instagram": calm ends and the user goes home. */
    private fun leaveInstagram() {
        calmOn = false
        overlays.hideCalm()
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    private fun isClipsTabClick(event: AccessibilityEvent): Boolean {
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return false
        val source = event.source ?: return false
        return source.viewIdResourceName == CLIPS_TAB_ID ||
            source.parent?.viewIdResourceName == CLIPS_TAB_ID
    }

    private fun isTabSelected(root: AccessibilityNodeInfo, viewId: String): Boolean {
        // Instagram puts `selected` on the tab's icon child, not on the tab itself.
        val tabs = root.findAccessibilityNodeInfosByViewId(viewId)
        return !tabs.isNullOrEmpty() && tabs.any { it.isSelected || it.hasSelectedChild() }
    }

    private fun AccessibilityNodeInfo.hasSelectedChild(): Boolean {
        for (i in 0 until childCount) {
            val child = getChild(i) ?: continue
            if (child.isSelected || child.hasSelectedChild()) return true
        }
        return false
    }

    private fun notifyReelsDetected(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotifiedAt < NOTIFY_COOLDOWN_MS) return
        lastNotifiedAt = now

        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "$reason, but notifications are not allowed")
            return
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Reels detected")
            .setContentText("Instagram Reels is open")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        Log.d(TAG, "Reels detected: $reason")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        calmOn = false
        exitReels()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        calmOn = false
        exitReels()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "InstagramInterceptor"
        private const val INSTAGRAM_PACKAGE = "com.instagram.android"
        private const val CLIPS_TAB_ID = "$INSTAGRAM_PACKAGE:id/clips_tab"
        private const val CHANNEL_ID = "reels_events"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFY_COOLDOWN_MS = 1000L
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val DIRECT_TAB_ID = "$INSTAGRAM_PACKAGE:id/direct_tab"
        // TODO: no id here is verified on a real device (ARCHITECTURE §7: check with `adb shell uiautomator dump`).
        private const val REEL_VIEWER_ID = "$INSTAGRAM_PACKAGE:id/clips_viewer_view_pager"
        private const val REEL_AUTHOR_ID = "$INSTAGRAM_PACKAGE:id/clips_author_username"
        private const val DM_COMPOSER_ID = "$INSTAGRAM_PACKAGE:id/row_thread_composer_edittext"

        private const val DECISION_LEAVE = "leave"
        private const val DECISION_CALM = "calm"
        private const val INTERVENTION_AFTER_MS = 75_000L // ARCHITECTURE §7: drift after 75 s on Reels
        private const val SNOOZE_MS = 10 * 60_000L
        private const val LEAVE_GRACE_MS = 2_000L

        private val TABS = mapOf(
            "$INSTAGRAM_PACKAGE:id/feed_tab" to Screen.HOME,
            "$INSTAGRAM_PACKAGE:id/search_tab" to Screen.EXPLORE,
            "$INSTAGRAM_PACKAGE:id/profile_tab" to Screen.PROFILE,
            DIRECT_TAB_ID to Screen.DM
        )
    }
}
