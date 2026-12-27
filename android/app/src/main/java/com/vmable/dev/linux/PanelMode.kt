package com.vmable.dev.linux

import android.util.DisplayMetrics
import android.view.Display
import kotlin.math.roundToInt

/** A panel as GNOME should see it: the way it is held, at its best refresh rate. */
class PanelMode(val width: Int, val height: Int, val refreshMhz: Int, val widthMm: Int, val heightMm: Int) {
    companion object {
        /** [upright]: taller than wide. */
        fun of(d: Display, upright: Boolean): PanelMode {
            val now = d.mode
            val best = d.supportedModes.filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }.maxOf { it.refreshRate }
            @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(d::getRealMetrics)
            return of(now.physicalWidth, now.physicalHeight, best, (metrics.xdpi + metrics.ydpi) / 2, upright)
        }

        fun of(a: Int, b: Int, hz: Float, dpi: Float, upright: Boolean): PanelMode {
            val (long, short) = divisible(maxOf(a, b), minOf(a, b))
            fun mm(pixels: Int) = (pixels / dpi * 25.4f).roundToInt()
            val w = if (upright) short else long
            val h = if (upright) long else short
            return PanelMode(w, h, (hz * 1000).roundToInt(), mm(w), mm(h))
        }

        /**
         * GNOME only offers scales, and vmable-kms.c only smaller resolutions, that leave whole numbers on both sides. A panel
         * of 720 x 1604 has next to none, 720 x 1600 has plenty. So leave out a few lines at the ends if that helps, which
         * are black then; the short side stays whole, and with it the picture sharp.
         */
        internal fun divisible(long: Int, short: Int): Pair<Int, Int> =
            if (gcd(long, short) >= 16) long to short
            else (long downTo long - LEFT_OUT).maxBy { gcd(it, short) } to short

        private const val LEFT_OUT = 16
        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}
