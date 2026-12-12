package com.example.testaccessibilitycurrentscreen

/** What the service recognised on screen. VIEWER = the full-screen reel viewer outside the Reels tab. */
enum class Screen { REELS_TAB, HOME, EXPLORE, PROFILE, DM, VIEWER }

/** Where the viewer was opened from. EXTERNAL = straight into the viewer (notification, link). */
enum class Origin { REELS_TAB, HOME, EXPLORE, PROFILE, DM, EXTERNAL, UNKNOWN }

enum class Mode { NONE, ON_PURPOSE, COUNTED, COVER }

/**
 * Which reel time is on purpose and which is aimless. Pure Kotlin; the caller passes the time in ms.
 * A reel opened deliberately is allowed, a swipe to another one is aimless until the viewer is closed.
 */
class ReelViewerPolicy {

    /** Origin of the open viewer, or null while no viewer is open. */
    var origin: Origin? = null
        private set

    private var lastTab: Origin? = null
    private var reel: String? = null
    private var counted = false
    private var purposeMs = 0L
    private var since = 0L
    private var leftAt: Long? = null
    private val openings = ArrayDeque<Long>()

    /**
     * [screen] is null when nothing is recognised, [key] identifies the reel (null while unknown).
     * Returns null when things should stay as they are.
     */
    fun onScreen(screen: Screen?, now: Long, calmOn: Boolean, key: String? = null): Mode? {
        if (screen == Screen.VIEWER) return onViewer(now, calmOn, key)
        // Not recognised: an open viewer was closed, unless the app is only just coming back.
        if (screen == null && (origin == null || leftAt != null)) return null

        origin = null
        leftAt = null
        if (screen != null) lastTab = Origin.valueOf(screen.name)
        return when {
            screen != Screen.REELS_TAB -> Mode.NONE
            calmOn -> Mode.COVER
            else -> Mode.COUNTED
        }
    }

    /** Another app (or the lock screen) came to the front. */
    fun onLeft(now: Long) {
        if (leftAt != null) return
        leftAt = now
        lastTab = null
        if (origin != null && !counted) purposeMs += now - since
    }

    /** How long the open reel may still be on purpose, or null when there is no time limit running. */
    fun purposeLeftMs(now: Long): Long? {
        if (counted || leftAt != null || origin !in LIMITED) return null
        return (PURPOSE_LIMIT_MS - purposeMs - (now - since)).coerceAtLeast(0)
    }

    private fun onViewer(now: Long, calmOn: Boolean, key: String?): Mode {
        leftAt?.let { left ->
            leftAt = null
            since = now
            if (origin != null && now - left > RESUME_MS) {
                origin = Origin.UNKNOWN
                counted = true
            }
        }
        if (origin == null) open(now)
        if (key != null) {
            if (reel == null) reel = key else if (key != reel) counted = true
        }
        if (purposeLeftMs(now) == 0L) counted = true
        return when {
            calmOn && (counted || origin in LIMITED) -> Mode.COVER
            counted -> Mode.COUNTED
            else -> Mode.ON_PURPOSE
        }
    }

    private fun open(now: Long) {
        val from = lastTab ?: Origin.EXTERNAL
        origin = from
        reel = null
        purposeMs = 0
        since = now
        counted = from == Origin.REELS_TAB
        if (counted) return
        while (openings.isNotEmpty() && now - openings.first() >= OPENINGS_WINDOW_MS) openings.removeFirst()
        counted = openings.size >= FREE_OPENINGS
        openings.addLast(now)
    }

    private companion object {
        val LIMITED = setOf(Origin.HOME, Origin.EXPLORE, Origin.PROFILE)
        const val PURPOSE_LIMIT_MS = 3 * 60_000L
        const val RESUME_MS = 60_000L
        const val OPENINGS_WINDOW_MS = 5 * 60_000L
        const val FREE_OPENINGS = 4
    }
}
