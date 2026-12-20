package com.armsx.flashpoint.game

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.widthIn
import com.armsx.flashpoint.ui.ArrowSlider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.armsx.flashpoint.ui.Chip
import com.armsx.flashpoint.ui.ConfigRow
import com.armsx.flashpoint.ui.Fp
import com.armsx.flashpoint.ui.sliderPadKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/*
 * LSFG frame generation's settings, ported from ARMSX2's LsfgSection (ui/common/LsfgSection.kt,
 * ARMSX2 team) with its wording: a switch, the multiplier, the model (LSFG 3.1 or LSFG 4),
 * adaptive pacing, Performance Mode, Half Precision, Motion Detail, the Lossless.dll picker with
 * what the import found, and why it cannot run when it cannot. FrameGenCard is the pause menu's
 * (native Flash), FrameGenConfig is Config's; both edit FrameGenPrefs.
 *
 * In both builds since 2026-12-19, as in ARMSX2 (ab36e9071a).
 *
 * Nothing proprietary ships with ARMFlash: the interpolation shaders are read at run time out of
 * the user's own Lossless.dll, picked here and copied into the app's files.
 */

private object T {
    const val LABEL = "Frame Generation (LSFG)"
    const val DESCRIPTION = "Insert interpolated frames between rendered ones. Native Flash only. Needs Vulkan, an Adreno 7xx or newer GPU (or a 6xx running a Turnip driver), and your own copy of Lossless Scaling."
    const val MULTIPLIER = "Generated Frames"
    const val MULTIPLIER_DESCRIPTION = "Frames displayed for each frame the game renders. Higher is smoother but adds latency and GPU load. A game that already runs at the screen's rate gets no extra frames."
    const val FP16 = "Half Precision"
    const val FP16_DESCRIPTION = "Use the half-precision (fp16) shaders, which phone GPUs often run much faster. Only Lossless.dll files from before Lossless Scaling 3.3 include them; with a newer file, frame generation runs at full precision and this setting has no effect. Some drivers handle fp16 badly: if generated frames look wrong, turn this off. Turning it on takes effect the next time a game starts, and the performance overlay shows fp16 while it is in use."
    const val MODEL = "Frame Generation Model"
    const val MODEL_LSFG31 = "LSFG 3.1"
    const val MODEL_LSFG4 = "LSFG 4"
    const val MODEL_DESCRIPTION = "LSFG 4 is Lossless Scaling's newer model. It follows large camera movements better and rebuilds what moving objects uncover more cleanly, with less ghosting and fewer halos. That takes more work for the first generated frame, so it is a little heavier than LSFG 3.1 at x2. Each further frame at x3 and x4 costs less, so the gap narrows as the multiplier goes up. It needs the Lossless.dll from Lossless Scaling 3.3 or later; with an older import, LSFG 3.1 runs instead. Switching takes effect right away."
    const val MODEL_UNAVAILABLE = "LSFG 4 is not in the imported file. Import Lossless.dll from Lossless Scaling 3.3 or later to use it."
    const val PERFORMANCE = "Performance Mode"
    const val PERFORMANCE_DESCRIPTION = "LSFG 4: track motion at a smaller size, with one motion level fewer. Cheaper on the GPU, slightly softer around fast motion. LSFG 3.1 always runs its lighter 3.1p shaders here."
    const val ADAPTIVE = "Adaptive frame pacing"
    const val ADAPTIVE_DESCRIPTION = "Vary how many frames are generated to hold a steady on-screen rate, instead of always multiplying by the same amount. Helps most in games whose frame rate moves. Targets your display’s refresh rate."
    const val MOTION = "Motion Detail"
    const val MOTION_DESCRIPTION = "Resolution of the motion analysis. At Auto it follows the screen at the detail the movement needs. Lower is much cheaper and blurs fine detail in the generated frames."
    const val MOTION_AUTO = "Auto"
    const val DLL = "Lossless.dll"
    const val DLL_NONE = "Not selected. Tap to choose your Lossless.dll"
    const val DLL_SELECTED = "Selected. Tap to choose a different file"
    const val DLL_READING = "Reading shaders\u2026"
    const val DLL_IMPORTED = "Imported: %1\$d shaders, %2\$s. Tap to choose a different file"
    const val DLL_READY = "Ready: %1\$s. Tap to choose a different file"
    const val DLL_MODELS_BOTH = "LSFG 3.1 and LSFG 4"
    const val DLL_MODELS_LSFG31 = "LSFG 3.1 only (LSFG 4 needs Lossless Scaling 3.3 or later)"
    const val DLL_IMPORT_FAILED = "Could not read the selected file."
    const val DLL_NOT_A_DLL = "That file is not a readable Lossless.dll."
    const val REQUIREMENTS_TITLE = "Frame Generation requirements"
    const val REQUIREMENTS_BODY = "Frame generation uses Lossless Scaling’s own interpolation shaders. ARMFlash does not include them: you must own Lossless Scaling and supply its Lossless.dll yourself (in your Steam folder, steamapps/common/Lossless Scaling).\n\nIt runs on native Flash with the Vulkan renderer, on an Adreno 7xx or newer GPU, or an Adreno 6xx running a Turnip driver. On anything else it stays off."
    const val REQUIREMENTS_ACCEPT = "I understand"
    const val CANCEL = "Cancel"
    const val STATUS = "Status"
    const val NOT_BUILT = "Frame generation is not included in this build."
    const val NOT_VULKAN = "Frame generation requires the Vulkan renderer. Set Graphics to Vulkan or Auto for this game."
    const val GPU = "Frame generation requires an Adreno 7xx or newer GPU, or an Adreno 6xx running a Turnip driver."
    const val NO_DLL = "Select your Lossless.dll to enable frame generation."
    const val BAD_DLL = "The selected file is not a readable Lossless.dll."
    const val INIT_FAILED = "Frame generation could not start on this device. Check the log for details."
    const val CONFIG_NOTE = "For every native Flash game. The pause menu changes the same settings while a game runs."
}

private fun reasonText(reason: Int): String = when (reason) {
    FrameGenPrefs.Reason.AVAILABLE -> ""
    FrameGenPrefs.Reason.NOT_COMPILED_IN -> T.NOT_BUILT
    FrameGenPrefs.Reason.NOT_VULKAN -> T.NOT_VULKAN
    FrameGenPrefs.Reason.GPU_UNSUPPORTED -> T.GPU
    FrameGenPrefs.Reason.NO_DLL -> T.NO_DLL
    FrameGenPrefs.Reason.DLL_UNREADABLE -> T.BAD_DLL
    else -> T.INIT_FAILED
}

/** Where an imported Lossless.dll lives: copied out of the pick, because the native side reads it as a file. */
private fun dllTarget(ctx: Context): File = File(File(ctx.filesDir, "lsfg").apply { mkdirs() }, "Lossless.dll")

/** What an import gave: an error to show, or the shaders it holds and whether LSFG 4 is among them. */
private class Imported(val error: String?, val shaders: Int = 0, val lsfg4: Boolean = false)

/**
 * Copies the pick into a scratch file, reads and translates every shader in it as a game would
 * (ARMSX2's import check), and moves it over the import only once it passes, so a bad pick leaves
 * the working import alone. Off the main thread: the copy is several megabytes and the check
 * translates every shader. The byte count, not just "no exception": a provider handing back an
 * empty stream copies zero bytes without failing.
 */
private fun importDll(ctx: Context, uri: Uri): Imported {
    val target = dllTarget(ctx)
    val scratch = File(target.path + ".new")
    val copied = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input -> scratch.outputStream().use { input.copyTo(it) } } ?: 0L
    }.getOrDefault(0L) > 0L
    if (!copied) { scratch.delete(); return Imported(T.DLL_IMPORT_FAILED) }
    // A .txt, a truncated download or some other DLL is caught here instead of failing quietly
    // inside a frame later.
    val found = FrameGenNative.inspectDll(scratch.path)
    if (found and 0xFFFF == 0) { scratch.delete(); return Imported(T.DLL_NOT_A_DLL) }
    if (!scratch.renameTo(target)) {
        runCatching { scratch.copyTo(target, overwrite = true) }
        scratch.delete()
        if (!target.isFile) return Imported(T.DLL_IMPORT_FAILED)
    }
    return Imported(null, found and 0xFFFF, found and 0x10000 != 0)
}

/**
 * The picker and what it is doing, shared by the pause menu and Config: [reading] while an import
 * is checked, [error] when it failed, [imported] once one passed in this visit. [onImported] gets the
 * settings with the new file and what it holds.
 */
private class DllImport(val launch: () -> Unit, val reading: Boolean, val error: String?, val imported: Boolean)

@Composable
private fun rememberDllImport(current: () -> FrameGenSettings, onImported: (FrameGenSettings) -> Unit): DllImport {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var imported by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        reading = true
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { importDll(ctx, uri) }
            reading = false
            error = result.error
            if (result.error == null) {
                imported = true
                onImported(current().copy(dll = dllTarget(ctx).path, dllShaders = result.shaders, dllLsfg4 = result.lsfg4))
            }
        }
    }
    return DllImport({ if (!reading) picker.launch(arrayOf("*/*")) }, reading, error, imported)
}

/**
 * A DLL imported before the import said what it holds: read it once, off the main thread, and keep
 * the answer with the settings, so the model row knows whether LSFG 4 is there.
 */
@Composable
private fun InspectOldImport(s: FrameGenSettings, onRead: (FrameGenSettings) -> Unit) {
    androidx.compose.runtime.LaunchedEffect(s.dll, s.dllShaders) {
        if (s.dll.isBlank() || s.dllShaders > 0) return@LaunchedEffect
        val found = withContext(Dispatchers.IO) { FrameGenNative.inspectDll(s.dll) }
        if (found and 0xFFFF > 0) onRead(s.copy(dllShaders = found and 0xFFFF, dllLsfg4 = found and 0x10000 != 0))
    }
}

/** The Lossless.dll row's text: what the import holds, or what it is doing. */
private fun dllStatus(s: FrameGenSettings, import: DllImport): String = when {
    import.error != null -> import.error
    import.reading -> T.DLL_READING
    s.dll.isBlank() -> T.DLL_NONE
    s.dllShaders <= 0 -> T.DLL_SELECTED
    else -> {
        val models = if (s.dllLsfg4) T.DLL_MODELS_BOTH else T.DLL_MODELS_LSFG31
        if (import.imported) T.DLL_IMPORTED.format(s.dllShaders, models) else T.DLL_READY.format(models)
    }
}

/** LSFG 4 picked with a DLL from before Lossless Scaling 3.3 (only once the DLL has been read). */
private fun lsfg4Missing(s: FrameGenSettings) = s.model == 1 && s.dll.isNotBlank() && s.dllShaders > 0 && !s.dllLsfg4

/** Both builds have frame generation (Config's section asks; ARMSX2 brought it to Play 2026-12-19). */
const val HAS_FRAME_GEN = true

/** The pause menu's frame generation card (native Flash). Changes apply at once, except Half Precision. */
@Composable
fun FrameGenCard(host: OverlayHost) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var s by remember { mutableStateOf(FrameGenPrefs.load(ctx)) }
    var showRequirements by remember { mutableStateOf(false) }
    // Asked again on every change: it moves with the file just picked and the switch just thrown.
    var reason by remember { mutableStateOf(host.frameGenReason()) }
    var status by remember { mutableStateOf(host.frameGenStatus()) }

    fun set(n: FrameGenSettings) {
        s = n
        FrameGenPrefs.save(ctx, n)
        host.frameGenChanged()
        scope.launch {
            kotlinx.coroutines.delay(400) // the player applies it on its own thread
            reason = host.frameGenReason()
            status = host.frameGenStatus()
        }
    }

    // Same path as before when one was already picked, new bytes behind it: the library sees the
    // file's new size and time and reads it afresh.
    val import = rememberDllImport({ s }) { set(it) }
    InspectOldImport(s) { s = it; FrameGenPrefs.save(ctx, it) }

    SectionCard(T.LABEL) {
        Text(T.DESCRIPTION, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        // The requirements fire on the way ON only, and before the switch commits.
        MenuSwitchRow(T.LABEL, s.enabled) { on -> if (on) showRequirements = true else set(s.copy(enabled = false)) }
        if (showRequirements) {
            Spacer(Modifier.height(6.dp))
            Requirements(
                onDismiss = { showRequirements = false },
                onAccept = {
                    showRequirements = false
                    set(s.copy(enabled = true))
                    // Straight into the picker when there is nothing to run against.
                    if (s.dll.isBlank()) import.launch()
                },
            )
        }
        if (s.enabled) {
            Spacer(Modifier.height(8.dp))
            Text(T.MULTIPLIER, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2, 3, 4).forEach { m -> OptionChip("x$m", s.multiplier == m) { set(s.copy(multiplier = m)) } }
            }
            Hint(T.MULTIPLIER_DESCRIPTION)
            Spacer(Modifier.height(6.dp))
            Text(T.MODEL, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OptionChip(T.MODEL_LSFG31, s.model == 0) { set(s.copy(model = 0)) }
                OptionChip(T.MODEL_LSFG4, s.model == 1) { set(s.copy(model = 1)) }
            }
            // Said under the row, in red, so it is seen without reading the description. LSFG 3.1
            // runs meanwhile.
            if (lsfg4Missing(s)) {
                Text(T.MODEL_UNAVAILABLE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 4.dp, top = 3.dp))
            }
            Hint(T.MODEL_DESCRIPTION)
            Spacer(Modifier.height(6.dp))
            MenuSwitchRow(T.ADAPTIVE, s.adaptive) { set(s.copy(adaptive = it)) }
            Hint(T.ADAPTIVE_DESCRIPTION)
            Spacer(Modifier.height(6.dp))
            MenuSwitchRow(T.PERFORMANCE, s.performance) { set(s.copy(performance = it)) }
            Hint(T.PERFORMANCE_DESCRIPTION)
            Spacer(Modifier.height(6.dp))
            MenuSwitchRow(T.FP16, s.fp16) { set(s.copy(fp16 = it)) }
            Hint(T.FP16_DESCRIPTION)
            Spacer(Modifier.height(6.dp))
            var motion by remember(s.motion) { mutableStateOf(s.motion) }
            Text("${T.MOTION}  " + if (motion >= 100) T.MOTION_AUTO else "$motion%", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            ArrowSlider(
                motion.toFloat(), { motion = it.roundToInt() }, valueRange = 25f..100f, step = 5f,
                onValueChangeFinished = { set(s.copy(motion = motion)) },
                sliderModifier = Modifier.sliderPadKeys().menuFocus(RoundedCornerShape(12.dp)),
            )
            Hint(T.MOTION_DESCRIPTION)
            Spacer(Modifier.height(6.dp))
            MenuCycleRow(T.DLL, dllStatus(s, import)) { import.launch() }
            // Say WHY, not just "off": only some of these are something the user can act on.
            val why = reasonText(reason)
            if (why.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            } else if (status.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("${T.STATUS}: $status", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * What the user has to own and what hardware this needs, shown before the switch commits. Inline,
 * not a dialog: a dialog is its own window and would strand a controller user (ARMSX2's reason).
 */
@Composable
private fun Requirements(onDismiss: () -> Unit, onAccept: () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(T.REQUIREMENTS_TITLE, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(6.dp))
            Text(T.REQUIREMENTS_BODY, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) { MenuCycleRow(T.CANCEL, "", onDismiss) }
                Column(Modifier.weight(1f)) { MenuCycleRow(T.REQUIREMENTS_ACCEPT, "", onAccept) }
            }
        }
    }
}

/** Config's frame generation section: the same settings, for every native Flash game. */
@Composable
fun FrameGenConfig() {
    val ctx = LocalContext.current
    var s by remember { mutableStateOf(FrameGenPrefs.load(ctx)) }
    var showRequirements by remember { mutableStateOf(false) }
    fun set(n: FrameGenSettings) { s = n; FrameGenPrefs.save(ctx, n) }
    val import = rememberDllImport({ s }) { set(it) }
    InspectOldImport(s) { set(it) }

    Text(T.CONFIG_NOTE, color = Fp.TextDim, fontSize = 12.sp)
    ConfigRow(T.LABEL, T.DESCRIPTION) {
        Switch(s.enabled, { on -> if (on) showRequirements = true else set(s.copy(enabled = false)) })
    }
    if (showRequirements) {
        Surface(shape = RoundedCornerShape(10.dp), color = Fp.Accent.copy(alpha = 0.14f), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Column(Modifier.padding(12.dp)) {
                Text(T.REQUIREMENTS_TITLE, color = Fp.Strong, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Spacer(Modifier.height(6.dp))
                Text(T.REQUIREMENTS_BODY, color = Fp.TextDim, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Chip(T.CANCEL, false) { showRequirements = false }
                    Chip(T.REQUIREMENTS_ACCEPT, true) {
                        showRequirements = false
                        set(s.copy(enabled = true))
                        if (s.dll.isBlank()) import.launch()
                    }
                }
            }
        }
    }
    if (!s.enabled) return
    ConfigRow(T.MULTIPLIER, T.MULTIPLIER_DESCRIPTION) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(2, 3, 4).forEach { m -> Chip("x$m", s.multiplier == m) { set(s.copy(multiplier = m)) } }
        }
    }
    ConfigRow(T.MODEL, T.MODEL_DESCRIPTION) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip(T.MODEL_LSFG31, s.model == 0) { set(s.copy(model = 0)) }
            Chip(T.MODEL_LSFG4, s.model == 1) { set(s.copy(model = 1)) }
        }
    }
    if (lsfg4Missing(s)) Text(T.MODEL_UNAVAILABLE, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
    ConfigRow(T.ADAPTIVE, T.ADAPTIVE_DESCRIPTION) { Switch(s.adaptive, { set(s.copy(adaptive = it)) }) }
    ConfigRow(T.PERFORMANCE, T.PERFORMANCE_DESCRIPTION) { Switch(s.performance, { set(s.copy(performance = it)) }) }
    ConfigRow(T.FP16, T.FP16_DESCRIPTION) { Switch(s.fp16, { set(s.copy(fp16 = it)) }) }
    var motion by remember(s.motion) { mutableStateOf(s.motion) }
    ConfigRow(T.MOTION + "  " + if (motion >= 100) T.MOTION_AUTO else "$motion%", T.MOTION_DESCRIPTION) {}
    ArrowSlider(
        motion.toFloat(), { motion = it.roundToInt() }, valueRange = 25f..100f, step = 5f,
        onValueChangeFinished = { set(s.copy(motion = motion)) },
        modifier = Modifier.widthIn(max = 500.dp), sliderModifier = Modifier.sliderPadKeys(),
    )
    ConfigRow(T.DLL, dllStatus(s, import)) {
        Chip(if (s.dll.isBlank()) "Choose" else "Change", false) { import.launch() }
    }
}
