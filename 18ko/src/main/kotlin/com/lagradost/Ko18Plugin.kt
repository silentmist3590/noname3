package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class Ko18Plugin : Plugin() {
    override fun load(context: Context) {
        AutoSub.appContext = context.applicationContext
        registerMainAPI(Ko18Provider())
    }
}
