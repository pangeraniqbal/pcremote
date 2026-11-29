package com.pcremote

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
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
