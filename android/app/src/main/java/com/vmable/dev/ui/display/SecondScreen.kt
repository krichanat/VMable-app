package com.vmable.dev.ui.display

import android.app.Activity
import android.app.Presentation
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.vmable.dev.engine.NativeBridge
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt

/**
 * A monitor or television on the tablet, by cable or wirelessly. Android shows a copy of the tablet there until an app draws on it
 * itself: that is what [Presentation] is for, and it needs no permission. GNOME gets it as a second screen of the graphics card
 * ("two" in cpp/screen.cpp), to arrange in its settings like on any computer.
 */
class SecondScreen(private val activity: Activity, private val changed: (Boolean) -> Unit) {
    private val displays = activity.getSystemService(DisplayManager::class.java)
    private var shown: Picture? = null

    private data class Found(val id: Int, val name: String, val width: Int, val height: Int, val refreshMhz: Int, val widthMm: Int, val heightMm: Int)

    suspend fun follow() = callbackFlow {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) { trySend(find()) }
            override fun onDisplayRemoved(id: Int) { trySend(find()) }
            override fun onDisplayChanged(id: Int) { if (id != Display.DEFAULT_DISPLAY) trySend(find()) }
        }
        displays.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        send(find())
        awaitClose { displays.unregisterDisplayListener(listener) }
    }.conflate().distinctUntilChanged().collect(::show)

    private fun find(): Found? {
        val d = displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull { it.isValid } ?: return null
        val m = d.mode
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(d::getRealMetrics)
        fun mm(pixels: Int, dpi: Float) = if (dpi > 20) (pixels / dpi * 25.4f).roundToInt() else 0
        return Found(d.displayId, d.name, metrics.widthPixels, metrics.heightPixels, (m.refreshRate * 1000).roundToInt(),
            mm(metrics.widthPixels, metrics.xdpi), mm(metrics.heightPixels, metrics.ydpi))
    }

    private fun show(f: Found?) {
        shown?.dismiss()
        shown = null
        val display = f?.let { displays.getDisplay(it.id) }
        // It may be gone again by now.
        shown = display?.let { d -> Picture(d).takeIf { runCatching { it.show() }.isSuccess } }
        if (f != null && shown != null) NativeBridge.secondScreen(f.name, f.width, f.height, f.refreshMhz, f.widthMm, f.heightMm)
        else NativeBridge.secondScreen("", 0, 0, 0, 0, 0)
        changed(shown != null)
    }

    /**
     * The desktop comes to the front. Android refuses a [Presentation] from an app that is not there, and says nothing when it is: at
     * onResume() it is often too early. So it is asked again, for as long as there is a monitor without our picture, at most 10 seconds.
     */
    suspend fun insist() = repeat(20) {
        delay(500)
        if (shown?.isShowing != true) find()?.let(::show)
    }

    fun end() = show(null)

    private inner class Picture(display: Display) : Presentation(activity, display), SurfaceHolder.Callback {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val w = window ?: return
            w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)    // keys stay with the desktop's activity
            WindowCompat.setDecorFitsSystemWindows(w, false)
            WindowInsetsControllerCompat(w, w.decorView).hide(WindowInsetsCompat.Type.systemBars())
            setContentView(SurfaceView(context).also { it.holder.addCallback(this) })
        }

        override fun surfaceCreated(h: SurfaceHolder) = Unit
        override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = NativeBridge.secondSurface(h.surface)
        override fun surfaceDestroyed(h: SurfaceHolder) = NativeBridge.secondSurface(null)
    }
}
