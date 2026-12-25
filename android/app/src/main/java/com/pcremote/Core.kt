package com.pcremote

import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow

/** Singleton tingkat-aplikasi: koneksi tetap hidup walau Activity dibuat ulang. */
object Core {
    lateinit var store: Store
    lateinit var conn: ConnectionManager
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val tab = mutableIntStateOf(0)
    val showSettings = mutableStateOf(false)
    val macroEditorOpen = mutableStateOf(false)
    val editingMacro = mutableStateOf<Macro?>(null)
    val padKb = mutableStateOf(false)
    val padGyro = mutableStateOf(false)
    val screenFullscreen = mutableStateOf(false)
    val screenCropEditing = mutableStateOf(false)
    val screenCropReturnToSplit = mutableStateOf(false)
    val screenCropPrevTarget = mutableStateOf<ScreenTargetState?>(null)
    val gamepadMode = mutableStateOf(false)
    val extDisplayMode = mutableStateOf(false)
    val snapScannerMode = mutableStateOf(false)
    val phoneMicMode = mutableStateOf(false)
    val webcamMode = mutableStateOf(false)
    @Volatile var mainActivityVisible = false
    val volHudTick = mutableIntStateOf(0)
    val toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)

    fun isInitialized(): Boolean = ::conn.isInitialized

    fun init(ctx: Context) {
        if (::conn.isInitialized) return
        val app = ctx.applicationContext
        store = Store(app)
        conn = ConnectionManager(app, store, scope)
    }
}
