package com.tvdrama.player.data.local

import android.content.Context
import com.tvdrama.player.data.model.AspectMode

class AppPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("tv_drama_prefs", Context.MODE_PRIVATE)

    var playbackSpeed: Float
        get() = prefs.getFloat(KEY_SPEED, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_SPEED, value).apply()

    var aspectMode: AspectMode
        get() {
            val raw = prefs.getString(KEY_ASPECT, AspectMode.FIT_BLUR.name)
            return runCatching { AspectMode.valueOf(raw ?: AspectMode.FIT_BLUR.name) }
                .getOrDefault(AspectMode.FIT_BLUR)
        }
        set(value) = prefs.edit().putString(KEY_ASPECT, value.name).apply()

    var autoNextEpisode: Boolean
        get() = prefs.getBoolean(KEY_AUTO_NEXT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_NEXT, value).apply()

    var demoSourceEnabled: Boolean
        get() = prefs.getBoolean(KEY_DEMO_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_DEMO_ENABLED, value).apply()

    var hongguoSourceEnabled: Boolean
        get() = prefs.getBoolean(KEY_HONGGUO_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_HONGGUO_ENABLED, value).apply()

    companion object {
        private const val KEY_SPEED = "playback_speed"
        private const val KEY_ASPECT = "aspect_mode"
        private const val KEY_AUTO_NEXT = "auto_next_episode"
        private const val KEY_DEMO_ENABLED = "demo_source_enabled"
        private const val KEY_HONGGUO_ENABLED = "hongguo_source_enabled"
    }
}
