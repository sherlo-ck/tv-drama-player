package com.tvdrama.player

import android.app.Application
import com.tvdrama.player.data.local.AppDatabase
import com.tvdrama.player.data.local.AppPrefs
import com.tvdrama.player.data.source.DramaRepository
import com.tvdrama.player.data.source.hongguo.HongguoDramaSource

class TvDramaApp : Application() {
    lateinit var repository: DramaRepository
        private set

    override fun onCreate() {
        super.onCreate()
        val db = AppDatabase.getInstance(this)
        val prefs = AppPrefs(this)
        val hongguoSource = HongguoDramaSource(this)
        repository = DramaRepository(dao = db.dramaDao(), prefs = prefs, hongguoSource = hongguoSource)
    }

    override fun onTerminate() {
        if (::repository.isInitialized) {
            repository.shutdown()
        }
        super.onTerminate()
    }
}
