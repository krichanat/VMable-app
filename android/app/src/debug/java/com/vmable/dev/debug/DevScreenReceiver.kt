package com.vmable.dev.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File

/**
 * Debug builds only: a monitor that is not there, to test ui/display/SecondScreen.kt without a cable. It belongs to the app, so
 * nothing in the tablet's settings changes.
 *   am broadcast -n com.vmable.dev/.debug.DevScreenReceiver --ei width 1920 --ei height 1080     (width 0: pull it out)
 *   ... --ez on false     Ubuntu thinks that the tablet's screen went off (linux/Rest.kt)
 *   ... --ei turnW 2120 --ei turnH 3000 --ei dpi 303     as if the tablet's own screen had this shape now
 *   ... --es shot NAME      what it shows, as files/NAME.png
 */
class DevScreenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, i: Intent) {
        if (i.hasExtra("on")) return run { com.vmable.dev.linux.Rest.pretend(i.getBooleanExtra("on", true)) }
        if (i.hasExtra("turnW")) return com.vmable.dev.linux.PanelMode.of(i.getIntExtra("turnW", 0), i.getIntExtra("turnH", 0), 120f,
            i.getIntExtra("dpi", 300).toFloat(), i.getIntExtra("turnH", 0) > i.getIntExtra("turnW", 0))
            .let { com.vmable.dev.engine.NativeBridge.turnScreen(it.width, it.height, it.widthMm, it.heightMm) }
        i.getStringExtra("shot")?.let { return shot(File(context.filesDir, "$it.png")) }
        display?.release(); reader?.close(); last?.close()
        display = null; reader = null; last = null
        val w = i.getIntExtra("width", 0); val h = i.getIntExtra("height", 0)
        if (w <= 0 || h <= 0) return
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).also { reader = it }
        r.setOnImageAvailableListener({ it.acquireLatestImage()?.let { new -> last?.close(); last = new; pictures++ } }, Handler(Looper.getMainLooper()))
        display = context.applicationContext.getSystemService(DisplayManager::class.java)
            .createVirtualDisplay("Test monitor", w, h, 96, r.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
    }

    private fun shot(to: File) {
        val image = last ?: return
        val p = image.planes[0]
        val b = Bitmap.createBitmap(p.rowStride / p.pixelStride, image.height, Bitmap.Config.ARGB_8888)
        b.copyPixelsFromBuffer(p.buffer.rewind())
        to.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Log.i("vmable-dev", "$pictures pictures so far")
    }

    private companion object {
        var display: VirtualDisplay? = null
        var reader: ImageReader? = null
        var last: Image? = null
        var pictures = 0
    }
}
