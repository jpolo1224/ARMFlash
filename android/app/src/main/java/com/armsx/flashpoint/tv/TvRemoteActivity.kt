package com.armsx.flashpoint.tv

import android.app.Activity
import android.graphics.Color
import android.graphics.Matrix
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The handheld's screen while ARMFlash runs on a TV (ARMSX3's TvRemoteActivity).
 *
 * Android sends controller input to the screen that was used last, and on the Odin the TV's window
 * never gets the input focus. So the handheld shows this, and every key and stick movement it gets
 * goes straight on to ARMFlash on the TV. This one is the library's (main process); a game has its
 * own in the game's process, [GameTvRemoteActivity], which also turns this screen into a touchpad
 * for the game: a touch here lands on the same spot of the TV picture.
 */
open class TvRemoteActivity : Activity() {
    /** A game's remote: touches go on to the game. */
    protected open val forGame = false

    private var listener: DisplayManager.DisplayListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TvMode.remote = java.lang.ref.WeakReference(this)
        // Focusable on purpose: an app with no focusable window makes Android wait on it for input
        // until it reports the app as not responding. The keys it gets go on to the TV.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The TV is drawn on the handheld panel's clock: the panel runs at the TV's rate while this
        // is up, as at 120 Hz against a 60 Hz TV the two drift apart and the TV judders.
        runCatching {
            val tvHz = TvMode.tvRefreshRate(this)
            val cur = display?.mode
            (display?.supportedModes ?: emptyArray())
                .filter { cur == null || (it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight) }
                .minByOrNull { kotlin.math.abs(it.refreshRate - tvHz) }
                ?.let { m -> window.attributes = window.attributes.also { it.preferredDisplayModeId = m.modeId } }
        }
        setContentView(remoteScreen(this, forGame))
        // Nothing left on the TV (unplugged, or the game ended): this screen goes.
        listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayRemoved(id: Int) = checkTarget()
            override fun onDisplayChanged(id: Int) = checkTarget()
        }.also { getSystemService(DisplayManager::class.java)?.registerDisplayListener(it, null) }
    }

    private fun checkTarget() {
        window.decorView.post { if (TvMode.liveTarget() == null && !isFinishing) finish() }
    }

    override fun onResume() {
        super.onResume()
        checkTarget()
    }

    override fun onDestroy() {
        listener?.let { runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it) } }
        if (TvMode.remote?.get() === this) TvMode.remote = null
        super.onDestroy()
    }

    /** The TV activity, only while it is the one showing there (not a library left behind a game). */
    private fun tv(): Activity? = TvMode.liveTarget()?.takeIf { TvMode.targetResumed }

    // Android only delivers keys to a focused view, and the TV window never has the window focus
    // (this one does), so the TV's content is focused by hand before a key goes on.
    // The view focused is the first one inside that takes focus itself (Compose's own view, a
    // WebView): making a container focusable instead would leave the keys stuck on the container.
    // Android keeps touch mode per screen and the TV gets no input of its own, so it stays in touch
    // mode, where the library's tiles take no focus and the D-pad moves nothing: the TV leaves it
    // as a screen does when a key is pressed on it (requestFocusFromTouch).
    private fun focusTv(root: View) {
        runCatching {
            val focused = root.findFocus()
            if (focused != null && !root.isInTouchMode) return
            val v = focused ?: TvMode.firstFocusable(root.findViewById<android.view.ViewGroup>(android.R.id.content) ?: root) ?: return
            if (focused == null) v.isFocusableInTouchMode = true
            v.requestFocusFromTouch()
        }
    }

    /** A dialog or popup showing on the TV, which gets the pads instead of the screen under it. */
    private fun tvWindow(a: Activity): View? =
        TvMode.topWindowOn(TvMode.displayId(a), a.window.decorView)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // The handheld's volume buttons stay the handheld's.
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> return super.dispatchKeyEvent(event)
        }
        val a = tv() ?: return true
        tvWindow(a)?.let { w ->
            focusTv(w)
            // A key sent by hand gets none of Android's fallbacks: A presses and B closes, as they
            // do in a dialog that has the focus.
            if (!w.dispatchKeyEvent(event)) fallback(event)?.let { w.dispatchKeyEvent(it) }
            return true
        }
        focusTv(a.window.decorView)
        if (!a.dispatchKeyEvent(event)) fallback(event)?.let { a.dispatchKeyEvent(it) }
        // Every key is the TV's: B or Back here must never close this screen.
        return true
    }

    /** Android's own fallback for a pad key nothing took: A selects, B goes back. */
    private fun fallback(e: KeyEvent): KeyEvent? {
        val code = when (e.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_DPAD_CENTER
            KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BACK
            else -> return null
        }
        return KeyEvent(e.downTime, e.eventTime, e.action, code, e.repeatCount, e.metaState, e.deviceId, 0, e.flags, e.source)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val a = tv() ?: return true
        val took = tvWindow(a)?.dispatchGenericMotionEvent(event) ?: a.dispatchGenericMotionEvent(event)
        // A game reads the sticks and the D-pad itself; the library doesn't. Android makes arrow keys
        // of them, but only of movement the window with the controller leaves unhandled, and that
        // is this one: what the TV doesn't take is left unhandled here, so Android's arrow keys come
        // in and go on to the TV like any key (a DualSense's D-pad is movement, not keys).
        return took || event.source and android.view.InputDevice.SOURCE_CLASS_JOYSTICK == 0
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!forGame) return super.dispatchTouchEvent(event)
        val a = tv() ?: return true
        val target = a.window.decorView
        val src = window.decorView
        if (src.width <= 0 || src.height <= 0 || target.width <= 0 || target.height <= 0) return true
        // The same spot of the picture: this screen scaled onto the TV window.
        val copy = MotionEvent.obtain(event)
        copy.transform(Matrix().apply { setScale(target.width / src.width.toFloat(), target.height / src.height.toFloat()) })
        a.dispatchTouchEvent(copy)
        copy.recycle()
        return true
    }
}

/**
 * What the handheld shows while ARMFlash is on the TV: the remote screens, and a game's own window
 * while what it shows is on the TV (TvMode.carry). A library's has a way back that needs no cable:
 * TV mode off, the library on this screen again. A game's has none: the whole screen is the game's
 * touchpad, and the library moves when the game ends.
 */
internal fun remoteScreen(a: Activity, forGame: Boolean): View {
    val root = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(Color.BLACK)
    }
    root.addView(TextView(a).apply {
        text = "ARMFlash is on your TV"
        setTextColor(Color.WHITE)
        textSize = 22f
        gravity = Gravity.CENTER
    })
    root.addView(TextView(a).apply {
        text = if (forGame) "Your controllers play there. Touch this screen to point and tap on the TV picture."
        else "Your controllers play there. Unplug the TV to bring ARMFlash back."
        setTextColor(Color.argb(170, 255, 255, 255))
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(48, 24, 48, 0)
    })
    if (!forGame) {
        root.addView(android.widget.Button(a).apply {
            text = "Play on this screen"
            setOnClickListener {
                TvMode.playOnHandheld(a)
                a.finish()
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 48 })
    }
    return root
}

/** The remote screen of a game on the TV, in the game's own process (see TvRemoteActivity). */
class GameTvRemoteActivity : TvRemoteActivity() {
    override val forGame = true
}
