package com.tvdrama.player.data.local

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tvdrama.player.data.model.AspectMode
import com.tvdrama.player.data.model.VideoQuality

class AppPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("tv_drama_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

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

    var preferredQuality: VideoQuality
        get() = VideoQuality.fromCode(prefs.getString(KEY_QUALITY, VideoQuality.AUTO.code))
        set(value) = prefs.edit().putString(KEY_QUALITY, value.code).apply()

    var demoSourceEnabled: Boolean
        get() = prefs.getBoolean(KEY_DEMO_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_DEMO_ENABLED, value).apply()

    var hongguoSourceEnabled: Boolean
        get() = prefs.getBoolean(KEY_HONGGUO_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_HONGGUO_ENABLED, value).apply()

    fun getSearchHistory(): List<String> {
        val raw = prefs.getString(KEY_SEARCH_HISTORY, null) ?: return emptyList()
        val type = object : TypeToken<List<String>>() {}.type
        return runCatching {
            gson.fromJson<List<String>>(raw, type)
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?.take(MAX_SEARCH_HISTORY)
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    fun addSearchHistory(keyword: String): List<String> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return getSearchHistory()
        val updated = buildList {
            add(clean)
            for (item in getSearchHistory()) {
                if (!item.equals(clean, ignoreCase = false)) add(item)
                if (size >= MAX_SEARCH_HISTORY) break
            }
        }
        saveSearchHistory(updated)
        return updated
    }

    fun removeSearchHistory(keyword: String): List<String> {
        val updated = getSearchHistory().filterNot { it == keyword }
        saveSearchHistory(updated)
        return updated
    }

    fun clearSearchHistory(): List<String> {
        prefs.edit().remove(KEY_SEARCH_HISTORY).apply()
        return emptyList()
    }

    private fun saveSearchHistory(list: List<String>) {
        prefs.edit().putString(KEY_SEARCH_HISTORY, gson.toJson(list)).apply()
    }

    companion object {
        private const val KEY_SPEED = "playback_speed"
        private const val KEY_ASPECT = "aspect_mode"
        private const val KEY_AUTO_NEXT = "auto_next_episode"
        private const val KEY_QUALITY = "preferred_quality"
        private const val KEY_DEMO_ENABLED = "demo_source_enabled"
        private const val KEY_HONGGUO_ENABLED = "hongguo_source_enabled"
        private const val KEY_SEARCH_HISTORY = "search_history"
        private const val MAX_SEARCH_HISTORY = 16
    }
}
