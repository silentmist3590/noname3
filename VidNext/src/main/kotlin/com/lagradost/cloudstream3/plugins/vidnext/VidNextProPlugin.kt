package com.lagradost.cloudstream3.plugins.vidnext

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VidNextProPlugin : Plugin() {
    override fun load(context: Context) {
        VidNextProProvider.appContext = context.applicationContext
        registerMainAPI(VidNextProProvider())
    }
}
