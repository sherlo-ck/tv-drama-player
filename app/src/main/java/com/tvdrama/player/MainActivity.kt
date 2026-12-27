package com.tvdrama.player

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.tvdrama.player.ui.screens.MainTvShell
import com.tvdrama.player.ui.theme.TvDramaTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 电视端播放时防止系统自动息屏
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val repo = (application as TvDramaApp).repository
        setContent {
            TvDramaTheme {
                MainTvShell(repository = repo)
            }
        }
    }
}
