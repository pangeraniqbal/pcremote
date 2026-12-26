package com.pcremote

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Halaman Wireless Pro Mic + Real Soundboard Injector (v26.2):
 * - Mengalirkan suara mikrofon HP (48 kHz Mono -> Opus 48 kbps + RED 2x) ke VB-CABLE PC.
 * - Mendukung Live Mode (dengan tombol Mute tanpa memutus perangkat di Discord/Game) dan Push-to-Talk.
 * - Dilengkapi VU meter real-time, Gain 50%..250%, Noise Gate, Auto Default PC Mic, & Quick Soundboard strip.
 */
@Composable
fun PhoneMicScreen(onExit: () -> Unit) {
    BackHandler(onBack = onExit)

    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val hf = LocalHapticFeedback.current
    val landscape = isLandscape()

    val st by Core.conn.state.collectAsStateWithLifecycle()
    val drivers by Core.conn.drivers.collectAsStateWithLifecycle()
    val micActive by Core.conn.phoneMicActive.collectAsStateWithLifecycle()
    val micMuted by Core.conn.phoneMicMuted.collectAsStateWithLifecycle()
    val micMode by Core.conn.phoneMicMode.collectAsStateWithLifecycle()
    val micStatus by Core.conn.phoneMicStatus.collectAsStateWithLifecycle()
    val soundProg by Core.conn.soundProg.collectAsStateWithLifecycle()
    val micPrefs by Core.store.micPrefs.collectAsStateWithLifecycle(initialValue = MicPrefs())
    val macros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())

    val online = st is Conn.Online
    val soundMacros = remember(macros) {
        macros.filter { m -> m.steps.any { it.kind == "sound" } }
    }

    var gainDrag by remember { mutableStateOf<Float?>(null) }
    val shownGain = gainDrag ?: micPrefs.gain
    var pendingStartPtt by remember { mutableStateOf(false) }

    LaunchedEffect(online) {
        if (online) Core.conn.requestDriversStatus()
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            if (online) {
                Core.conn.setPhoneMic(true, initialMuted = pendingStartPtt)
            }
        } else {
            Core.toasts.tryEmit("Microphone permission is required")
        }
    }

    fun requestStartMic(pttMode: Boolean) {
        if (!online) {
            Core.toasts.tryEmit("Not connected to PC")
            return
        }
        if (drivers.loaded && !drivers.vbcable) {
            Core.toasts.tryEmit("Install Extra Drivers (VB-CABLE) in AllDeck on PC first")
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            Core.conn.setPhoneMic(true, initialMuted = pttMode)
        } else {
            pendingStartPtt = pttMode
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val statusDotColor by animateColorAsState(
        targetValue = when {
            !online -> Danger
            micActive && micMuted -> Warn
            micActive -> Good
            drivers.loaded && !drivers.vbcable -> Warn
            else -> Line
        },
        animationSpec = tween(180),
        label = "micStatusDot",
    )
    val statusText = when {
        !online -> "Offline"
        micActive && micMuted -> if (micPrefs.ptt) "PTT Ready" else "Muted"
        micActive -> when (micMode) {
            "udp" -> "Live · UDP"
            "ws" -> "Live · WS"
            else -> "Connecting…"
        }
        drivers.loaded && !drivers.vbcable -> "Driver Needed"
        else -> "Idle"
    }

    val heroBlock: @Composable (Modifier) -> Unit = { mod ->
        val ptt = micPrefs.ptt
        val btnSize = if (landscape) 104.dp else 124.dp
        val ringBoxSize = if (landscape) 164.dp else 196.dp
        val isTalking = micActive && !micMuted
        val btnBg by animateColorAsState(
            targetValue = when {
                isTalking -> Accent
                micActive && micMuted -> Surf2
                else -> Surf
            },
            animationSpec = tween(150),
            label = "micBtnBg",
        )
        val btnIconTint by animateColorAsState(
            targetValue = when {
                isTalking -> Ink
                micActive && micMuted -> Warn
                else -> Ink
            },
            animationSpec = tween(150),
            label = "micBtnTint",
        )

        Column(
            modifier = mod,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (landscape) 10.dp else 14.dp, Alignment.CenterVertically),
        ) {
            Box(
                modifier = Modifier.size(ringBoxSize),
                contentAlignment = Alignment.Center,
            ) {
                MicVuHaloRing(
                    micActive = micActive,
                    micMuted = micMuted,
                    btnSize = btnSize,
                    modifier = Modifier.fillMaxSize(),
                )

                if (ptt && micActive) {
                    Box(
                        modifier = Modifier
                            .size(btnSize)
                            .clip(CircleShape)
                            .background(btnBg)
                            .pointerInput(micActive, ptt) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    hf.performHapticFeedback(HapticFeedbackType.LongPress)
                                    Core.conn.setPhoneMicMuted(false)
                                    try {
                                        waitForUpOrCancellation()
                                    } finally {
                                        Core.conn.setPhoneMicMuted(true)
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (micMuted) Icons.Default.MicOff else Icons.Default.Mic,
                            contentDescription = "Hold to Talk",
                            tint = btnIconTint,
                            modifier = Modifier.size(if (landscape) 40.dp else 46.dp),
                        )
                    }
                } else {
                    val (btnInt, btnScale) = rememberPressInteraction(0.93f)
                    Box(
                        modifier = Modifier
                            .scaleLayer(btnScale)
                            .size(btnSize)
                            .clip(CircleShape)
                            .background(btnBg)
                            .clickable(interactionSource = btnInt, indication = LocalIndication.current) {
                                hf.performHapticFeedback(HapticFeedbackType.LongPress)
                                if (micActive) {
                                    Core.conn.setPhoneMic(false)
                                } else {
                                    requestStartMic(pttMode = ptt)
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (micActive && micMuted) Icons.Default.MicOff else Icons.Default.Mic,
                            contentDescription = if (micActive) "Stop Wireless Mic" else "Start Wireless Mic",
                            tint = btnIconTint,
                            modifier = Modifier.size(if (landscape) 40.dp else 46.dp),
                        )
                    }
                }
            }

            Text(
                text = when {
                    !micActive && ptt -> "Tap to Connect PTT"
                    !micActive -> "Tap to Start Mic"
                    ptt && micMuted -> "Hold Button to Talk"
                    ptt -> "Talking…"
                    micMuted -> "Muted · Tap to Stop"
                    else -> "Live · Tap to Stop"
                },
                color = if (isTalking) Ink else Muted,
                fontSize = if (landscape) 13.5.sp else 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            if (micActive) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!ptt) {
                        val (mInt, mScale) = rememberPressInteraction(0.94f)
                        Row(
                            modifier = Modifier
                                .scaleLayer(mScale)
                                .height(38.dp)
                                .clip(CircleShape)
                                .background(if (micMuted) Warn.copy(alpha = 0.2f) else Surf)
                                .border(
                                    1.dp,
                                    if (micMuted) Warn.copy(alpha = 0.65f) else Line,
                                    CircleShape,
                                )
                                .clickable(interactionSource = mInt, indication = LocalIndication.current) {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    Core.conn.setPhoneMicMuted(!micMuted)
                                }
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                if (micMuted) Icons.Default.Mic else Icons.Default.MicOff,
                                null,
                                tint = if (micMuted) Warn else Ink,
                                modifier = Modifier.size(17.dp),
                            )
                            Text(
                                if (micMuted) "Unmute" else "Mute",
                                color = if (micMuted) Warn else Ink,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    } else {
                        val (dInt, dScale) = rememberPressInteraction(0.94f)
                        Row(
                            modifier = Modifier
                                .scaleLayer(dScale)
                                .height(38.dp)
                                .clip(CircleShape)
                                .background(Surf)
                                .border(1.dp, Danger.copy(alpha = 0.45f), CircleShape)
                                .clickable(interactionSource = dInt, indication = LocalIndication.current) {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    Core.conn.setPhoneMic(false)
                                }
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(Icons.Default.Stop, null, tint = Danger, modifier = Modifier.size(17.dp))
                            Text("Disconnect", color = Danger, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }

    val controlsBlock: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (online && drivers.loaded && !drivers.vbcable) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf)
                        .border(1.dp, Warn.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Default.Warning, null, tint = Warn, modifier = Modifier.size(20.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("VB-CABLE Required", color = Ink, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Click Extra Drivers in AllDeck on Windows to install.",
                            color = Muted,
                            fontSize = 12.sp,
                        )
                    }
                }
            } else if (!micActive && micStatus.err.isNotBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf)
                        .border(1.dp, Danger.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Default.Warning, null, tint = Danger, modifier = Modifier.size(18.dp))
                    Text(micStatus.err, color = Danger, fontSize = 12.sp, modifier = Modifier.weight(1f))
                }
            }

            V2SegmentedControl(
                options = listOf("Live", "Push-to-Talk"),
                selectedIndex = if (micPrefs.ptt) 1 else 0,
                onSelect = { idx ->
                    val nextPtt = idx == 1
                    scope.launch {
                        Core.store.setMicPrefs(
                            gain = micPrefs.gain,
                            noiseGate = micPrefs.noiseGate,
                            ptt = nextPtt,
                            autoDefault = micPrefs.autoDefault,
                            soundToMic = micPrefs.soundToMic,
                        )
                    }
                    if (micActive) {
                        Core.conn.setPhoneMicMuted(nextPtt)
                    }
                },
                height = 42.dp,
                fontSize = 13.5.sp,
                modifier = Modifier.fillMaxWidth(),
            )

            GroupedCard(radius = 16.dp) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Mic Gain", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        Text(
                            "${(shownGain * 100f).roundToInt()}%",
                            color = Muted,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    CleanSlider(
                        value = shownGain,
                        valueRange = 0.5f..2.5f,
                        onValueChange = { v -> gainDrag = v },
                        onValueChangeFinished = {
                            gainDrag?.let { v ->
                                scope.launch {
                                    Core.store.setMicPrefs(
                                        gain = v,
                                        noiseGate = micPrefs.noiseGate,
                                        ptt = micPrefs.ptt,
                                        autoDefault = micPrefs.autoDefault,
                                        soundToMic = micPrefs.soundToMic,
                                    )
                                }
                            }
                            gainDrag = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                InsetDivider(startInset = 16.dp)
                MicToggleRow(
                    title = "Noise Gate",
                    checked = micPrefs.noiseGate,
                    onCheckedChange = { next ->
                        scope.launch {
                            Core.store.setMicPrefs(
                                gain = micPrefs.gain,
                                noiseGate = next,
                                ptt = micPrefs.ptt,
                                autoDefault = micPrefs.autoDefault,
                                soundToMic = micPrefs.soundToMic,
                            )
                        }
                    },
                )
                InsetDivider(startInset = 16.dp)
                MicToggleRow(
                    title = "Auto Default PC Mic",
                    checked = micPrefs.autoDefault,
                    onCheckedChange = { next ->
                        scope.launch {
                            Core.store.setMicPrefs(
                                gain = micPrefs.gain,
                                noiseGate = micPrefs.noiseGate,
                                ptt = micPrefs.ptt,
                                autoDefault = next,
                                soundToMic = micPrefs.soundToMic,
                            )
                        }
                        Core.conn.updateMicConfig(next, micPrefs.soundToMic)
                    },
                )
                InsetDivider(startInset = 16.dp)
                MicToggleRow(
                    title = "Soundboard to Mic",
                    checked = micPrefs.soundToMic,
                    onCheckedChange = { next ->
                        scope.launch {
                            Core.store.setMicPrefs(
                                gain = micPrefs.gain,
                                noiseGate = micPrefs.noiseGate,
                                ptt = micPrefs.ptt,
                                autoDefault = micPrefs.autoDefault,
                                soundToMic = next,
                            )
                        }
                        Core.conn.updateMicConfig(micPrefs.autoDefault, next)
                    },
                )
            }

            if (soundMacros.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        V2SectionLabel("Quick Soundboard", Modifier.weight(1f))
                        if (soundProg.playing) {
                            Row(
                                Modifier
                                    .height(26.dp)
                                    .clip(CircleShape)
                                    .background(Surf)
                                    .border(1.dp, Danger.copy(alpha = 0.5f), CircleShape)
                                    .clickable {
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        Core.conn.stopSounds()
                                    }
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Default.Stop, null, tint = Danger, modifier = Modifier.size(13.dp))
                                Text("Stop", color = Danger, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        soundMacros.forEach { m ->
                            val isPlayingThis = soundProg.playing && soundProg.name.equals(m.name, ignoreCase = true)
                            val (sInt, sScale) = rememberPressInteraction(0.94f)
                            val bg by animateColorAsState(if (isPlayingThis) Accent else Surf, tween(150), label = "qsBg")
                            Row(
                                Modifier
                                    .scaleLayer(sScale)
                                    .height(38.dp)
                                    .clip(CircleShape)
                                    .background(bg)
                                    .clickable(interactionSource = sInt, indication = LocalIndication.current) {
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        Core.conn.macroRun(m, macros)
                                    }
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    Icons.Default.VolumeUp,
                                    null,
                                    tint = if (isPlayingThis) Ink else AccentTint,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    m.name,
                                    color = Ink,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        // Header
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = if (landscape) 8.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            V2IconCircleBtn(
                icon = Icons.Default.ArrowBack,
                contentDescription = "Back",
                onClick = onExit,
                size = 40.dp,
                iconSize = 20.dp,
            )
            Text(
                "Wireless Mic",
                color = Ink,
                fontSize = if (landscape) 19.sp else 21.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(
                Modifier
                    .height(30.dp)
                    .clip(CircleShape)
                    .background(Surf)
                    .padding(horizontal = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(statusDotColor))
                Text(
                    statusText,
                    color = if (micActive && !micMuted) Ink else Muted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }

        if (landscape) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                heroBlock(Modifier.weight(0.44f).fillMaxHeight())
                Column(
                    Modifier
                        .weight(0.56f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    controlsBlock()
                }
            }
        } else {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                heroBlock(Modifier.fillMaxWidth().padding(top = 6.dp))
                controlsBlock()
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

/**
 * VU-meter ring terisolasi: hanya composable Canvas ini yang mengamati phoneMicLevel (20–50 Hz),
 * sehingga seluruh tombol, slider Gain, dan kartu Quick Soundboard di PhoneMicScreen bebas recomposition!
 */
@Composable
private fun MicVuHaloRing(
    micActive: Boolean,
    micMuted: Boolean,
    btnSize: Dp,
    modifier: Modifier = Modifier,
) {
    val micLevel by Core.conn.phoneMicLevel.collectAsStateWithLifecycle()
    val smoothLevelState = animateFloatAsState(
        targetValue = if (micActive && !micMuted) micLevel.coerceIn(0f, 1f) else 0f,
        animationSpec = tween(55),
        label = "micVuLevel",
    )
    Canvas(modifier) {
        val smoothLevel = smoothLevelState.value
        val baseR = (btnSize.toPx() * 0.5f)
        val maxExtra = (size.minDimension * 0.5f) - baseR
        if (micActive) {
            val ringColor = if (micMuted) Warn else AccentTint
            drawCircle(
                color = ringColor.copy(alpha = if (micMuted) 0.22f else 0.25f),
                radius = baseR + 10.dp.toPx(),
                style = Stroke(width = 2.dp.toPx()),
            )
            if (!micMuted && smoothLevel > 0.01f) {
                drawCircle(
                    color = Accent.copy(alpha = (0.14f + smoothLevel * 0.24f).coerceAtMost(0.42f)),
                    radius = baseR + maxExtra * (0.28f + smoothLevel * 0.72f),
                )
                drawCircle(
                    color = AccentTint.copy(alpha = (0.30f + smoothLevel * 0.55f).coerceAtMost(0.85f)),
                    radius = baseR + maxExtra * (0.18f + smoothLevel * 0.55f),
                    style = Stroke(width = 2.5.dp.toPx()),
                )
            }
        } else {
            drawCircle(
                color = Line.copy(alpha = 0.45f),
                radius = baseR + 8.dp.toPx(),
                style = Stroke(width = 1.5.dp.toPx()),
            )
        }
    }
}

@Composable
private fun MicToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            title,
            color = Ink,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IosSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
