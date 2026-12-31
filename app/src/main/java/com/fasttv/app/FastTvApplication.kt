package com.fasttv.app

import android.app.Application
import com.fasttv.app.di.FastTvContainer
import com.fasttv.app.util.ForegroundActivityTracker

class FastTvApplication : Application() {
    lateinit var container: FastTvContainer
        private set

    override fun onCreate() {
        super.onCreate()
        val activityTracker = ForegroundActivityTracker()
        registerActivityLifecycleCallbacks(activityTracker)
        container = FastTvContainer(this, activityTracker)
    }
}
