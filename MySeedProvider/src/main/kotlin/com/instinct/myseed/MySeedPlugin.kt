package com.instinct.myseed

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class MySeedPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(MySeedProvider())
    }
}
