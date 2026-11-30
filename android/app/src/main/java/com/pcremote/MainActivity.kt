package com.pcremote

import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        // Android 11+ (API 30+, termasuk Android 16): adjustNothing menjaga sisi kiri layar PC tetap utuh saat keyboard muncul,
        // sementara WindowInsets.ime tetap aktif penuh untuk panel kanan & mode portrait.
        @Suppress("DEPRECATION")
        window.setSoftInputMode(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            else WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
        Core.init(applicationContext)
        setContent { AppTheme { App() } }
    }

    // Koneksi hanya aktif saat aplikasi terlihat -> hemat baterai; tetap hidup bila Speaker HP aktif.
    override fun onStart() {
        super.onStart()
        Core.conn.start()
        Core.conn.resumeScreenIfWanted()
    }

    override fun onResume() {
        super.onResume()
        Core.conn.onAppResume()
        Core.conn.resumeScreenIfWanted()
    }

    override fun onStop() {
        super.onStop()
        if (!Core.conn.audioStream.value) {
            Core.conn.stop()
        } else {
            Core.conn.pauseScreenForBackground()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            Core.conn.setScreenStream(false)
            Core.conn.setPhoneSpeaker(false)
            Core.conn.stop()
        }
    }

    // Tombol volume fisik HP = volume PC (di halaman Musik, hanya saat Speaker HP tidak aktif agar tidak berebut volume speaker HP)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (Core.tab.intValue == 0 && Core.conn.state.value is Conn.Online && !Core.conn.audioStream.value) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> { Core.conn.stepVol(5); return true }
                KeyEvent.KEYCODE_VOLUME_DOWN -> { Core.conn.stepVol(-5); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
