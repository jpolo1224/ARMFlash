package com.armsx.flashpoint.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.View
import android.view.WindowManager
import java.lang.ref.WeakReference

/**
 * TV mode, as in ARMSX2 and ARMSX3: when a TV or monitor is connected, ARMFlash moves to it, and
 * the controllers play there.
 *
 * Why not just mirror: a handheld like the Odin 3 leaves a mirrored TV "inactive". The TV gets a
 * copy of the handheld panel at its own refresh clock while the app paces itself to the panel's, so
 * the picture judders and falls behind. A window ON the TV is composed for the TV and paced by it.
 *
 * The library moves (Android can't move a task to another display, so it opens anew in a task of
 * its own on the TV and the handheld's closes). Games open in the library's task, so they start on
 * the TV with it. A game already running when the TV is plugged in stays where it is (moving it
 * would start it over); the library moves once it ends.
 *
 * On the Odin the TV's window never gets the input focus, so the handheld shows [TvRemoteActivity],
 * which passes every key, stick and touch on to whatever is on the TV. Games run in the `:game`
 * process, which has a remote screen of its own ([GameTvRemoteActivity]).
 */
object TvMode {
    private const val TAG = "ARMFlash"
    private const val PREFS = "tvmode"
    private const val KEY_ON = "on"
    const val EXTRA_TV_MOVE = "com.armsx.flashpoint.TV_MOVE"

    private val handler = Handler(Looper.getMainLooper())

    // ---- Setting ----

    /** On by default: a TV or monitor takes ARMFlash as soon as it is connected. */
    fun enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        library?.get()?.let { refresh(it) }
    }

    // ---- What is on the TV in this process ----

    /** The activity on the TV that the remote screen passes input to. */
    @Volatile var target: WeakReference<Activity>? = null
        private set
    @Volatile var targetResumed = false
        private set

    /** The remote screen of this process, while it is up. */
    @Volatile var remote: WeakReference<Activity>? = null

    fun displayId(a: Activity): Int =
        runCatching { a.window?.decorView?.display?.displayId }.getOrNull() ?: Display.DEFAULT_DISPLAY

    fun onTv(a: Activity) = displayId(a) != Display.DEFAULT_DISPLAY

    fun liveTarget(): Activity? = target?.get()?.takeIf { !it.isFinishing && !it.isDestroyed && onTv(it) }

    // ---- The library (main process) ----

    private var library: WeakReference<Activity>? = null
    private var replaced: WeakReference<Activity>? = null
    private var moveAsked = 0L
    private var wasOnTv = false

    /** A library window TV mode closed because another took its place: it must not stop the music. */
    fun isReplaced(a: Activity) = replaced?.get() === a

    /** Re-check after a display came, went or changed, or the library came back from a game. */
    fun refresh(a: Activity, inGame: Boolean = false) {
        library = WeakReference(a)
        handler.post { apply(a, inGame) }
    }

    /** The library's own display listener: TVs plugged in and out while it is open. */
    fun watch(a: Activity, inGame: () -> Boolean): DisplayManager.DisplayListener {
        val dm = a.getSystemService(DisplayManager::class.java)
        val l = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = refresh(a, inGame())
            override fun onDisplayRemoved(id: Int) = refresh(a, inGame())
            override fun onDisplayChanged(id: Int) = refresh(a, inGame())
        }
        dm?.registerDisplayListener(l, handler)
        return l
    }

    fun unwatch(a: Activity, l: DisplayManager.DisplayListener) {
        runCatching { a.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(l) }
    }

    // Which window is resumed, not just whether one is: the window a move replaced pauses after
    // the new one has resumed, and must not mark the new one paused.
    private var resumedNow: WeakReference<Activity>? = null

    fun libraryResumed(a: Activity) {
        resumedNow = WeakReference(a)
        if (target?.get() === a) targetResumed = true
    }

    fun libraryPaused(a: Activity) {
        if (resumedNow?.get() === a) resumedNow = null
        if (target?.get() === a) targetResumed = false
    }

    private fun apply(a: Activity, inGame: Boolean) {
        if (a.isFinishing || a.isDestroyed || isReplaced(a)) return
        val on = enabled(a)
        val onTv = onTv(a)
        val tv = if (on) tvDisplay(a) else null
        // Turned off while on the TV: back to the handheld the way it came. Never mid-game.
        if (!on && onTv) {
            if (!inGame) moveTo(a, Display.DEFAULT_DISPLAY)
            return
        }
        if (tv != null && !onTv) {
            if (!inGame) moveTo(a, tv.displayId)
            return
        }
        if (onTv && tv != null) {
            wasOnTv = true
            target = WeakReference(a)
            targetResumed = resumedNow?.get() === a
            bestTvMode(a, tv)
            showRemote(a, TvRemoteActivity::class.java)
            return
        }
        // On the handheld (the TV was unplugged, or Android turned it off).
        if (wasOnTv) {
            wasOnTv = false
            // Android turns the TV off by itself at critical heat (ExternalDisplayPolicy): say so,
            // so a TV picture that stopped isn't a mystery.
            if (hot(a)) android.widget.Toast.makeText(a, "Android turned the TV off because the device is too hot. Play goes on here.", android.widget.Toast.LENGTH_LONG).show()
        }
        remote?.get()?.let { runCatching { it.finish() } }
    }

    /** Opens the library anew on [displayId] and closes this one. False only when that failed. */
    private fun moveTo(a: Activity, displayId: Int): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - moveAsked < 5_000) return true
        moveAsked = now
        replaced = WeakReference(a)
        return runCatching {
            val intent = Intent(a, a.javaClass)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                .putExtra(EXTRA_TV_MOVE, true)
            a.startActivity(intent, android.app.ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle())
            a.finishAndRemoveTask()
            Log.i(TAG, "TV mode: moving ARMFlash to display $displayId")
        }.onFailure { e ->
            Log.w(TAG, "TV mode: could not move ARMFlash: ${e.message}")
            replaced = null
        }.isSuccess
    }

    /** "Play on this screen" on the handheld: TV mode off, and the library comes back now. */
    fun playOnHandheld(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, false).apply()
        val a = library?.get() ?: return
        handler.post { if (onTv(a)) moveTo(a, Display.DEFAULT_DISPLAY) else apply(a, false) }
    }

    // ---- Games (:game process) ----

    /** A game screen came up: on the TV, the handheld becomes its remote. */
    fun gameResumed(a: Activity) {
        resumedNow = WeakReference(a)
        // On the first resume the window is not on a display yet: look once it is.
        a.window.decorView.post {
            if (resumedNow?.get() !== a || a.isFinishing || a.isDestroyed || !onTv(a)) return@post
            target = WeakReference(a)
            targetResumed = true
            tvDisplay(a)?.let { bestTvMode(a, it) }
            showRemote(a, GameTvRemoteActivity::class.java)
        }
    }

    fun gamePaused(a: Activity) {
        if (resumedNow?.get() === a) resumedNow = null
        if (target?.get() === a) targetResumed = false
    }

    fun gameDestroyed(a: Activity) {
        if (target?.get() !== a) return
        target = null
        targetResumed = false
        remote?.get()?.let { runCatching { it.finish() } }
    }

    // ---- Shared ----

    private var remoteAsked = 0L

    private fun showRemote(a: Activity, cls: Class<out Activity>) {
        remote?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { return }
        val now = android.os.SystemClock.uptimeMillis()
        if (now - remoteAsked < 3_000) return
        remoteAsked = now
        runCatching {
            val intent = Intent(a, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            a.startActivity(intent, android.app.ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle())
        }.onFailure { e -> Log.w(TAG, "TV mode: no remote screen on the handheld: ${e.message}") }
    }

    /** The TV's best 1080p mode, highest refresh first (a TV that starts in 4K often only does 30 Hz there). */
    private fun bestTvMode(a: Activity, tv: Display) {
        runCatching {
            val best = tv.supportedModes
                .filter { it.physicalHeight == 1080 || it.physicalWidth == 1080 }
                .maxByOrNull { it.refreshRate } ?: return
            val lp = a.window.attributes
            if (lp.preferredDisplayModeId != best.modeId) {
                lp.preferredDisplayModeId = best.modeId
                a.window.attributes = lp
            }
        }
    }

    fun tvRefreshRate(ctx: Context): Float = tvDisplay(ctx)?.refreshRate ?: 60f

    fun tvDisplay(ctx: Context): Display? {
        val dm = ctx.getSystemService(DisplayManager::class.java) ?: return null
        val all = runCatching { dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION) }.getOrNull() ?: return null
        val tv = all.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.state != Display.STATE_OFF && isRealScreen(it) }
        val seen = all.joinToString { "${it.displayId} ${it.name} type ${typeOf(it)} flags ${it.flags}" }
        if (seen != lastSeen) {
            lastSeen = seen
            Log.i(TAG, "TV mode: presentation displays [$seen], TV ${tv?.displayId ?: "none"}")
        }
        return tv
    }

    private var lastSeen = ""

    // Display.getType(), hidden: 2 = a TV or monitor on a cable, 3 = a Wi-Fi display.
    private fun typeOf(d: Display): Int =
        runCatching { Display::class.java.getMethod("getType").invoke(d) as Int }.getOrDefault(-1)

    /**
     * A TV or monitor someone can see: one on a cable, or a Wi-Fi display. A virtual display
     * (screen recording, a floating window, the developer option that simulates a second display)
     * is a presentation display too, and moving there would hide ARMFlash (ARMSX3 #409).
     */
    private fun isRealScreen(d: Display): Boolean {
        if (d.flags and Display.FLAG_PRIVATE != 0) return false
        return when (typeOf(d)) {
            2, 3 -> true
            -1 -> android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S && d.deviceProductInfo != null
            else -> false
        }
    }

    private fun hot(ctx: Context): Boolean =
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q && runCatching {
            ctx.getSystemService(android.os.PowerManager::class.java).currentThermalStatus >=
                android.os.PowerManager.THERMAL_STATUS_CRITICAL
        }.getOrDefault(false)

    /**
     * The newest dialog or popup window on [displayId] (one above [base], the activity's own): the
     * remote screen sends keys there, as a dialog on the TV gets none by itself. Read from the
     * window list Android keeps per process; empty if this Android hides it.
     */
    fun topWindowOn(displayId: Int, base: View?): View? = runCatching {
        val wmg = Class.forName("android.view.WindowManagerGlobal")
        val inst = wmg.getMethod("getInstance").invoke(null)
        val f = wmg.getDeclaredField("mViews").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val views = (f.get(inst) as? List<View>)?.toList() ?: return@runCatching null
        views.asReversed().firstOrNull { v ->
            v !== base && v.isAttachedToWindow && v.isShown && v.display?.displayId == displayId &&
                (v.layoutParams as? WindowManager.LayoutParams)?.type != WindowManager.LayoutParams.TYPE_BASE_APPLICATION
        }
    }.getOrNull()
}
