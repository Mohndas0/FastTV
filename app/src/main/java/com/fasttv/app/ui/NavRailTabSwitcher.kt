package com.fasttv.app.ui

import kotlinx.coroutines.delay

object NavRailTabSwitcher {
    const val DEBOUNCE_MS: Long = 100L

    fun shouldSwitchOnFocus(
        focusedDestination: NavDestination?,
        currentDestination: NavDestination,
        isRailFocused: Boolean
    ): Boolean = isRailFocused &&
        focusedDestination != null &&
        focusedDestination != currentDestination

    suspend fun awaitDebouncedSwitch(
        focusedDestination: NavDestination?,
        currentDestination: NavDestination,
        isRailFocused: Boolean,
        debounceMs: Long = DEBOUNCE_MS
    ): NavDestination? {
        if (!shouldSwitchOnFocus(focusedDestination, currentDestination, isRailFocused)) {
            return null
        }
        delay(debounceMs)
        return focusedDestination
    }

    fun shouldRefreshDestination(
        previous: NavDestination?,
        next: NavDestination,
        forceRefresh: Boolean = false
    ): Boolean = (forceRefresh || previous != next) &&
        (next == NavDestination.CLEANER || next == NavDestination.LIBRARY)
}
