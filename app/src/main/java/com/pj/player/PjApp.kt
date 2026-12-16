package com.pj.player

import android.app.Application

class PjApp : Application() {
    override fun onCreate() { super.onCreate(); Prefs.init(this)
        MusicTags.init(this) }
}
