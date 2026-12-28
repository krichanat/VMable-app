package com.vmable.dev.linux

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Pictures on the clipboard: a PNG, which every program of Ubuntu's can paste. */
internal object Pictures {
    const val MOST = 10 shl 20
    private const val MOST_READ = 60 shl 20
    private const val SIDE = 3000
    private val HEAD = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)

    fun isPng(b: ByteArray) = b.size > HEAD.size && HEAD.indices.all { b[it] == HEAD[it] }

    /** Null if it cannot be read as a picture, or is far too large. A photo is made smaller until it fits. */
    fun png(from: ContentResolver, uri: Uri): ByteArray? {
        val raw = from.openInputStream(uri)?.use { it.readNBytes(MOST_READ + 1) } ?: return null
        if (raw.size > MOST_READ) return null
        if (isPng(raw) && raw.size <= MOST) return raw
        var side = SIDE
        while (side >= 700) {
            val b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(raw))) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val scale = side.toFloat() / maxOf(info.size.width, info.size.height)
                if (scale < 1) d.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
            }
            val png = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            b.recycle()
            if (png.size <= MOST) return png
            side = side * 2 / 3
        }
        return null
    }
}
