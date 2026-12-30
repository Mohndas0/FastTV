package com.fasttv.app

import android.app.Application
import com.fasttv.app.di.FastTvContainer

class FastTvApplication : Application() {
    lateinit var container: FastTvContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = FastTvContainer(this)
    }
}
