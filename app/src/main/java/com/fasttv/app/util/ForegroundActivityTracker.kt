package com.fasttv.app.util

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import java.lang.ref.WeakReference

/**
 * Tracks whether a Fast TV Activity is currently resumed/visible in the foreground so
 * background HTTP requests (/api/v1/play-stream) never silently fail under Android 10+ BAL rules.
 */
class ForegroundActivityTracker : Application.ActivityLifecycleCallbacks {
    @Volatile
    private var resumedActivityRef: WeakReference<Activity>? = null

    fun getResumedActivity(): Activity? {
        val activity = resumedActivityRef?.get() ?: return null
        if (activity.isFinishing || activity.isDestroyed) {
            return null
        }
        return activity
    }

    fun hasVisibleActivity(): Boolean = getResumedActivity() != null

    fun hasBalExemption(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return true
        }
        return try {
            Settings.canDrawOverlays(context)
        } catch (_: Exception) {
            false
        }
    }

    override fun onActivityResumed(activity: Activity) {
        resumedActivityRef = WeakReference(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumedActivityRef?.get() === activity) {
            resumedActivityRef = null
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (resumedActivityRef?.get() === activity) {
            resumedActivityRef = null
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
