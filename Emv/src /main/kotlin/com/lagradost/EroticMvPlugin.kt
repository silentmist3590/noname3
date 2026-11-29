package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class EroticMvPlugin : Plugin() {
    override fun load(context: Context) {
        EmvLog.init(context)
        EmvPrefs.ctx = context.applicationContext
        registerMainAPI(EroticMvProvider())
        openSettings = { ctx -> EmvPrefs.showSettings(ctx) }
    }
}
android {
    namespace = "com.lagradost"
}
