package com.instinct.qfilm

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class QFilmPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(QFilmProvider())
    }
}
