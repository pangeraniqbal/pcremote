package com.pcremote

import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        // Android 11+ (API 30+, termasuk Android 16): adjustNothing agar inset IME dikelola presisi oleh Compose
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
        Core.mainActivityVisible = true
        Core.conn.start()
        Core.conn.resumeScreenIfWanted()
    }

    override fun onResume() {
        super.onResume()
        Core.mainActivityVisible = true
        Core.conn.onAppResume()
        Core.conn.resumeScreenIfWanted()
    }

    override fun onStop() {
        super.onStop()
        Core.mainActivityVisible = false
        if (Core.conn.webcamActive.value) {
            Core.conn.setWebcamStream(false)
        }
        if (!Core.conn.audioStream.value && !Core.conn.phoneMicActive.value) {
            Core.conn.stop()
        } else {
            Core.conn.pauseScreenForBackground()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            if (Core.gamepadMode.value || Core.conn.gamepadKeepAlive.value) Core.conn.closeGamepad()
            if (Core.extDisplayMode.value) Core.conn.stopExtDisplay()
            Core.snapScannerMode.value = false
            Core.phoneMicMode.value = false
            Core.webcamMode.value = false
            Core.conn.setWebcamStream(false)
            Core.conn.setPhoneMic(false)
            Core.conn.setScreenStream(false)
            Core.conn.setPhoneSpeaker(false)
            Core.conn.stop()
        }
    }

    private var volUpConsumed = false
    private var volDownConsumed = false

    private fun shouldControlPcVolume(): Boolean =
        Core.isInitialized() &&
            Core.tab.intValue == 0 &&
            !Core.showSettings.value &&
            !Core.macroEditorOpen.value &&
            !Core.screenFullscreen.value &&
            !Core.gamepadMode.value &&
            !Core.extDisplayMode.value &&
            !Core.snapScannerMode.value &&
            !Core.phoneMicMode.value &&
            !Core.webcamMode.value &&
            Core.conn.state.value is Conn.Online &&
            !Core.conn.audioStream.value

    // Tombol volume fisik HP mengatur volume Windows HANYA di halaman Musik & saat Speaker HP tidak aktif.
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (shouldControlPcVolume()) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    volUpConsumed = true
                    Core.conn.stepVol(5)
                    Core.volHudTick.intValue++
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    volDownConsumed = true
                    Core.conn.stepVol(-5)
                    Core.volHudTick.intValue++
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && volUpConsumed) {
            volUpConsumed = false
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && volDownConsumed) {
            volDownConsumed = false
            return true
        }
        return super.onKeyUp(keyCode, event)
    }
}
