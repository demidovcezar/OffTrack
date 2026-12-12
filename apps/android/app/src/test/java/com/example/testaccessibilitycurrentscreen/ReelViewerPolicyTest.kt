package com.example.testaccessibilitycurrentscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReelViewerPolicyTest {

    private val policy = ReelViewerPolicy()
    private var now = 1_000_000L

    private fun see(screen: Screen?, key: String? = null, calmOn: Boolean = false) =
        policy.onScreen(screen, now, calmOn, key)

    private fun viewer(key: String? = "a", calmOn: Boolean = false) = see(Screen.VIEWER, key, calmOn)

    private fun openFrom(screen: Screen, calmOn: Boolean = false): Mode? {
        see(screen)
        return viewer(calmOn = calmOn)
    }

    @Test
    fun reelsTabCountsAtOnce() {
        assertEquals(Mode.COUNTED, see(Screen.REELS_TAB))
        // The tab bar can be hidden while the viewer stays.
        assertEquals(Mode.COUNTED, viewer())
    }

    @Test
    fun firstReelIsOnPurposeFromEveryOtherOrigin() {
        for (screen in listOf(Screen.HOME, Screen.EXPLORE, Screen.PROFILE, Screen.DM)) {
            assertEquals(Mode.ON_PURPOSE, openFrom(screen))
            assertEquals(Origin.valueOf(screen.name), policy.origin)
        }
    }

    @Test
    fun straightIntoTheViewerIsExternal() {
        assertEquals(Mode.ON_PURPOSE, viewer(null))
        assertEquals(Origin.EXTERNAL, policy.origin)
    }

    @Test
    fun swipeCountsAndSoDoesSwipingBack() {
        openFrom(Screen.DM)
        assertEquals(Mode.ON_PURPOSE, viewer(null))
        assertEquals(Mode.COUNTED, viewer("b"))
        assertEquals(Mode.COUNTED, viewer("a"))
    }

    @Test
    fun backOutResets() {
        openFrom(Screen.HOME)
        viewer("b")
        assertEquals(Mode.NONE, see(null))
        assertEquals(Mode.ON_PURPOSE, viewer("b"))
        assertEquals(Origin.HOME, policy.origin)
        assertEquals(Mode.NONE, see(Screen.HOME))
    }

    @Test
    fun unrecognisedScreenOutsideTheViewerChangesNothing() {
        see(Screen.REELS_TAB)
        assertNull(see(null))
    }

    @Test
    fun homeIsOnPurposeForThreeMinutesOnly() {
        openFrom(Screen.HOME)
        now += 179_000
        assertEquals(1_000L, policy.purposeLeftMs(now))
        assertEquals(Mode.ON_PURPOSE, viewer())
        now += 1_000
        assertEquals(Mode.COUNTED, viewer())
    }

    @Test
    fun dmHasNoTimeLimit() {
        openFrom(Screen.DM)
        now += 600_000
        assertNull(policy.purposeLeftMs(now))
        assertEquals(Mode.ON_PURPOSE, viewer())
    }

    @Test
    fun fifthOpeningWithinFiveMinutesIsCounted() {
        repeat(4) {
            assertEquals(Mode.ON_PURPOSE, openFrom(Screen.HOME))
            now += 10_000
        }
        assertEquals(Mode.COUNTED, openFrom(Screen.DM))
        now += 300_000
        assertEquals(Mode.ON_PURPOSE, openFrom(Screen.DM))
    }

    @Test
    fun backWithinAMinuteKeepsTheStateAndTimeAwayIsFree() {
        openFrom(Screen.HOME)
        now += 120_000
        policy.onLeft(now)
        now += 60_000
        assertNull(see(null))
        assertEquals(Mode.ON_PURPOSE, viewer())
        assertEquals(60_000L, policy.purposeLeftMs(now))
    }

    @Test
    fun backAfterAMinuteIsUnknownAndCounted() {
        openFrom(Screen.DM)
        policy.onLeft(now)
        now += 61_000
        assertEquals(Mode.COUNTED, viewer())
        assertEquals(Origin.UNKNOWN, policy.origin)
    }

    @Test
    fun linkOpenedAfterLeavingATabIsExternal() {
        see(Screen.HOME)
        policy.onLeft(now)
        now += 5_000
        assertEquals(Mode.ON_PURPOSE, viewer())
        assertEquals(Origin.EXTERNAL, policy.origin)
    }

    @Test
    fun calmAllowsOneReelFromDmOrOutside() {
        assertEquals(Mode.ON_PURPOSE, openFrom(Screen.DM, calmOn = true))
        assertEquals(Mode.COVER, viewer("b", calmOn = true))
        policy.onLeft(now)
        see(Screen.DM)
        policy.onLeft(now)
        assertEquals(Mode.ON_PURPOSE, viewer(calmOn = true))
    }

    @Test
    fun calmCoversHomeExploreProfileAndReelsAtOnce() {
        for (screen in listOf(Screen.HOME, Screen.EXPLORE, Screen.PROFILE)) {
            assertEquals(Mode.COVER, openFrom(screen, calmOn = true))
        }
        assertEquals(Mode.COVER, see(Screen.REELS_TAB, calmOn = true))
    }
}
