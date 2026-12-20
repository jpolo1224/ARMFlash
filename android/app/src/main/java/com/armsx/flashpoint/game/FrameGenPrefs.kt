package com.armsx.flashpoint.game

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Frame generation's settings for native Flash (FrameGenUi edits them, in both builds since
 * 2026-12-19, as in ARMSX2).
 *
 * One small JSON file, read fresh every time, instead of the shared "settings" preferences:
 * Config (the main process) and the pause menu (the :game process) both change these, and each
 * process's SharedPreferences keeps its own copy and writes all of it back.
 */
data class FrameGenSettings(
    val enabled: Boolean = false,
    /** Frames shown per rendered frame: 2, 3 or 4. */
    val multiplier: Int = 2,
    /** Motion detail, 25..100 percent; 100 is automatic. */
    val motion: Int = 100,
    /** The half-precision shaders (takes effect at the next game). On by default, as in ARMSX2 and
     *  ARMSX3; only Lossless.dll files from before Lossless Scaling 3.3 have them. */
    val fp16: Boolean = true,
    /** Vary the generated frames to hold the screen's refresh rate. */
    val adaptive: Boolean = false,
    /** The user's own shader file, copied into the app's files ("" for none). */
    val dll: String = "",
    /** 0 LSFG 3.1, 1 LSFG 4 (needs a Lossless.dll from Lossless Scaling 3.3 or later). */
    val model: Int = 0,
    /** Performance Mode: LSFG 4 tracks motion smaller, with one motion level fewer. */
    val performance: Boolean = true,
    /** What the import read from [dll]: its shader count (0 = not read yet), and whether LSFG 4 came with it. */
    val dllShaders: Int = 0,
    val dllLsfg4: Boolean = false,
)

object FrameGenPrefs {
    /** Why frame generation cannot run (the native library's numbers). */
    object Reason {
        const val AVAILABLE = 0
        const val NOT_COMPILED_IN = 1
        const val NOT_VULKAN = 2
        const val GPU_UNSUPPORTED = 3
        const val NO_DLL = 4
        const val DLL_UNREADABLE = 5
        const val INIT_FAILED = 6
    }

    private fun file(ctx: Context) = File(ctx.filesDir, "framegen.json")

    fun load(ctx: Context): FrameGenSettings = runCatching {
        val o = JSONObject(file(ctx).readText())
        FrameGenSettings(
            enabled = o.optBoolean("enabled", false),
            multiplier = o.optInt("multiplier", 2).coerceIn(2, 4),
            motion = o.optInt("motion", 100).coerceIn(25, 100),
            // Half Precision is on by default, as in ARMSX2 and ARMSX3. Until version 2 of this file
            // it was off by default and saved with every other change, so an old "off" is the old
            // default, not a choice: settings from before then start with it on.
            fp16 = if (o.optInt("version", 1) >= 2) o.optBoolean("fp16", true) else true,
            adaptive = o.optBoolean("adaptive", false),
            dll = o.optString("dll", ""),
            model = o.optInt("model", 0).coerceIn(0, 1),
            performance = o.optBoolean("performance", true),
            dllShaders = o.optInt("dllShaders", 0),
            dllLsfg4 = o.optBoolean("dllLsfg4", false),
        )
    }.getOrDefault(FrameGenSettings())

    fun save(ctx: Context, s: FrameGenSettings) {
        val o = JSONObject()
            .put("version", 2)
            .put("enabled", s.enabled).put("multiplier", s.multiplier).put("motion", s.motion)
            .put("fp16", s.fp16).put("adaptive", s.adaptive).put("dll", s.dll)
            .put("model", s.model).put("performance", s.performance)
            .put("dllShaders", s.dllShaders).put("dllLsfg4", s.dllLsfg4)
        val f = file(ctx)
        val tmp = File(f.path + ".tmp")
        runCatching { tmp.writeText(o.toString()); tmp.renameTo(f) }
    }

    /** For the native player: key=value lines, with the screen's refresh rate. */
    fun native(ctx: Context, displayHz: Float): String {
        val s = load(ctx)
        return buildString {
            append("enabled=").append(if (s.enabled) 1 else 0).append('\n')
            append("multiplier=").append(s.multiplier).append('\n')
            append("motion=").append(s.motion).append('\n')
            append("fp16=").append(if (s.fp16) 1 else 0).append('\n')
            append("adaptive=").append(if (s.adaptive) 1 else 0).append('\n')
            append("dll=").append(s.dll).append('\n')
            append("model=").append(s.model).append('\n')
            append("performance=").append(if (s.performance) 1 else 0).append('\n')
            append("cache=").append(ctx.cacheDir.path).append('\n')
            append("display=").append(displayHz).append('\n')
        }
    }
}

/**
 * The frame generation library's import check (libarmflash_lsfg.so, ARMSX2's InspectDll): reads
 * and translates every shader in a Lossless.dll, as a game would. Slow; never on the main thread.
 */
object FrameGenNative {
    private val loaded: Boolean by lazy { runCatching { System.loadLibrary("armflash_lsfg"); true }.getOrDefault(false) }

    @JvmStatic private external fun inspect(path: String): Int

    /** The shader count (0 = no usable shaders), with bit 16 set when LSFG 4 is among them. */
    fun inspectDll(path: String): Int = if (!loaded) 0 else runCatching { inspect(path) }.getOrDefault(0)
}
