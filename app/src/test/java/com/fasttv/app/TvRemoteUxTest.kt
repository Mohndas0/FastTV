package com.fasttv.app

import android.view.KeyEvent
import android.view.SoundEffectConstants
import com.fasttv.app.ui.NavDestination
import com.fasttv.app.ui.NavRailTabSwitcher
import com.fasttv.app.ui.components.TvRemoteSoundEffectMapper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TvRemoteUxTest {

    @Test
    fun mapsDirectionalKeysToExactNavigationSoundConstants() {
        assertEquals(
            SoundEffectConstants.NAVIGATION_UP,
            TvRemoteSoundEffectMapper.soundEffectForKeyDown(KeyEvent.KEYCODE_DPAD_UP, repeatCount = 0)
        )
        assertEquals(
            SoundEffectConstants.NAVIGATION_DOWN,
            TvRemoteSoundEffectMapper.soundEffectForKeyDown(KeyEvent.KEYCODE_DPAD_DOWN, repeatCount = 0)
        )
        assertEquals(
            SoundEffectConstants.NAVIGATION_LEFT,
            TvRemoteSoundEffectMapper.soundEffectForKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, repeatCount = 0)
        )
        assertEquals(
            SoundEffectConstants.NAVIGATION_RIGHT,
            TvRemoteSoundEffectMapper.soundEffectForKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, repeatCount = 0)
        )
        // Repeated directional key holds continue to emit navigation feedback
        assertEquals(
            SoundEffectConstants.NAVIGATION_DOWN,
            TvRemoteSoundEffectMapper.soundEffectForKeyDown(KeyEvent.KEYCODE_DPAD_DOWN, repeatCount = 2)
        )
        assertEquals(
            SoundEffectConstants.NAVIGATION_UP,
            TvRemoteSoundEffectMapper.soundEffectForKeyDown(KeyEvent.KEYCODE_DPAD_UP, repeatCount = 1)
        )
    }

    @Test
    fun mapsCenterAndEnterKeysToClickOnlyOnInitialPress() {
        val clickKeys = listOf(
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER
        )
        for (keyCode in clickKeys) {
            assertEquals(
                "Expected CLICK for keyCode=$keyCode with repeatCount=0",
                SoundEffectConstants.CLICK,
                TvRemoteSoundEffectMapper.soundEffectForKeyDown(keyCode, repeatCount = 0)
            )
            assertNull(
                "Expected null for repeated keyCode=$keyCode with repeatCount=1",
                TvRemoteSoundEffectMapper.soundEffectForKeyDown(keyCode, repeatCount = 1)
            )
            assertNull(
                "Expected null for repeated keyCode=$keyCode with repeatCount=2",
                TvRemoteSoundEffectMapper.soundEffectForKeyDown(keyCode, repeatCount = 2)
            )
        }
    }

    @Test
    fun ignoresUnmappedKeys() {
        assertNull(TvRemoteSoundEffectMapper.soundEffectForKeyDown(KeyEvent.KEYCODE_BACK, repeatCount = 0))
        assertNull(TvRemoteSoundEffectMapper.soundEffectForKeyDown(KeyEvent.KEYCODE_VOLUME_UP, repeatCount = 0))
        assertNull(TvRemoteSoundEffectMapper.soundEffectForKeyDown(KeyEvent.KEYCODE_A, repeatCount = 0))
    }

    @Test
    fun shouldSwitchOnFocusValidatesRailStateAndTarget() {
        assertFalse(NavRailTabSwitcher.shouldSwitchOnFocus(null, NavDestination.LIBRARY, isRailFocused = true))
        assertFalse(NavRailTabSwitcher.shouldSwitchOnFocus(NavDestination.LIBRARY, NavDestination.LIBRARY, isRailFocused = true))
        assertFalse(NavRailTabSwitcher.shouldSwitchOnFocus(NavDestination.SETTINGS, NavDestination.LIBRARY, isRailFocused = false))
        assertTrue(NavRailTabSwitcher.shouldSwitchOnFocus(NavDestination.DOWNLOADS, NavDestination.LIBRARY, isRailFocused = true))
    }

    @Test
    fun awaitDebouncedSwitchWaitsDebounceDuration() = runTest {
        assertTrue(NavRailTabSwitcher.DEBOUNCE_MS in 90L..120L)

        var result: NavDestination? = null
        var completed = false
        val job = launch {
            result = NavRailTabSwitcher.awaitDebouncedSwitch(
                focusedDestination = NavDestination.CLEANER,
                currentDestination = NavDestination.LIBRARY,
                isRailFocused = true
            )
            completed = true
        }

        advanceTimeBy(NavRailTabSwitcher.DEBOUNCE_MS - 1)
        runCurrent()
        assertFalse("Should not complete before debounce elapses", completed)
        assertNull(result)

        advanceTimeBy(1)
        runCurrent()
        assertTrue("Should complete once debounce elapses", completed)
        assertEquals(NavDestination.CLEANER, result)
        job.cancel()
    }

    @Test
    fun rapidRailScrollingOnlyActivatesFinalDestination() = runTest {
        var current = NavDestination.LIBRARY
        val activated = mutableListOf<NavDestination>()
        var pendingJob: Job? = null

        fun onRailFocus(dest: NavDestination) {
            pendingJob?.cancel()
            pendingJob = launch {
                val target = NavRailTabSwitcher.awaitDebouncedSwitch(
                    focusedDestination = dest,
                    currentDestination = current,
                    isRailFocused = true
                ) ?: return@launch
                current = target
                activated.add(target)
            }
        }

        onRailFocus(NavDestination.DOWNLOADS)
        advanceTimeBy(30)
        onRailFocus(NavDestination.CLEANER)
        advanceTimeBy(30)
        onRailFocus(NavDestination.SETTINGS)
        advanceTimeBy(NavRailTabSwitcher.DEBOUNCE_MS - 1)
        runCurrent()
        assertTrue("No intermediate tab should activate yet", activated.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(NavDestination.SETTINGS), activated)
        assertEquals(NavDestination.SETTINGS, current)
    }

    @Test
    fun focusLossBeforeDebouncePreventsTabSwitch() = runTest {
        var isRailFocused = true
        val current = NavDestination.LIBRARY
        var activated: NavDestination? = null

        val job = launch {
            val target = NavRailTabSwitcher.awaitDebouncedSwitch(
                focusedDestination = NavDestination.DOWNLOADS,
                currentDestination = current,
                isRailFocused = isRailFocused
            ) ?: return@launch
            if (isRailFocused) {
                activated = target
            }
        }

        advanceTimeBy(NavRailTabSwitcher.DEBOUNCE_MS / 2)
        isRailFocused = false
        job.cancel()
        advanceTimeBy(NavRailTabSwitcher.DEBOUNCE_MS)
        runCurrent()
        assertNull(activated)
    }

    @Test
    fun shouldRefreshDestinationOnlyForCleanerAndLibrary() {
        assertTrue(NavRailTabSwitcher.shouldRefreshDestination(NavDestination.LIBRARY, NavDestination.CLEANER))
        assertTrue(NavRailTabSwitcher.shouldRefreshDestination(NavDestination.SETTINGS, NavDestination.LIBRARY))
        assertFalse(NavRailTabSwitcher.shouldRefreshDestination(NavDestination.LIBRARY, NavDestination.LIBRARY))
        assertTrue(NavRailTabSwitcher.shouldRefreshDestination(NavDestination.LIBRARY, NavDestination.LIBRARY, forceRefresh = true))
        assertFalse(NavRailTabSwitcher.shouldRefreshDestination(NavDestination.LIBRARY, NavDestination.DOWNLOADS))
        assertFalse(NavRailTabSwitcher.shouldRefreshDestination(NavDestination.LIBRARY, NavDestination.SETTINGS))
        assertFalse(NavRailTabSwitcher.shouldRefreshDestination(NavDestination.SETTINGS, NavDestination.SETTINGS, forceRefresh = true))
    }
}
