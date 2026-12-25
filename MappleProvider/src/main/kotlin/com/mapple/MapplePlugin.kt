package com.mapple

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MapplePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(MappleProvider())
    }
}
