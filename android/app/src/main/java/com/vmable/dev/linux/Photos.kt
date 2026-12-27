package com.vmable.dev.linux

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.PointF
import android.media.ExifInterface
import android.media.FaceDetector
import android.os.FileObserver
import android.os.Process
import android.util.Log
import com.vmable.dev.engine.NativeBridge
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

/**
 * GNOME's Camera saves photos as they come from the sensor, so those of an upright phone lie on their side. This turns them, and
 * makes the photos better that Ubuntu's Camera takes while it is zoomed in (cpp/enhance.cpp). The Camera knows nothing of it: it
 * saves a picture of the video it gets, and as soon as the file is there, the pictures around that one are still in memory. The
 * better photo then takes the place of the first.
 */
class Photos(context: Context, private val home: File, private val settings: CameraSettings) {
    private val memory = context.getSystemService(ActivityManager::class.java)
    private val worker = Executors.newSingleThreadExecutor {
        // Somebody waits for it, so only a little behind the others; the threads that it starts are like it. With 9 it took five times as long.
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT + 2 * Process.THREAD_PRIORITY_LESS_FAVORABLE); it.run() }, "camera-photos")
    }
    private val watched = HashMap<File, FileObserver>()
    private var warm = false
    private val mine = HashMap<String, Long>()      // the files that this has written: when

    private val _busy = MutableStateFlow(0)
    /** Photos that are being made better. */
    val busy: StateFlow<Int> = _busy

    private val _better = MutableSharedFlow<File>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /**
     * Photos that have just become better. GNOME's Camera reads a photo only once, when it takes it, and goes on showing the first one
     * (gallery_picture.rs of gnome-snapshot): so the user is told, and can open the new one.
     */
    val better: SharedFlow<File> = _better

    /** The folder is named in the user's language, and is there only from the first photo on: so it is all folders in Pictures. */
    @Synchronized fun watch() {
        val pictures = runCatching { File(home, ".config/user-dirs.dirs").readLines() }.getOrDefault(emptyList())
            .firstOrNull { it.startsWith("XDG_PICTURES_DIR=\"\$HOME/") }?.substringAfter("\$HOME/")?.trimEnd('"') ?: "Pictures"
        val top = File(home, pictures)
        observe(top)
        top.listFiles { f -> f.isDirectory && !Files.isSymbolicLink(f.toPath()) }.orEmpty().forEach(::observe)
    }

    /** The camera is on. Where the GPU makes the photos better, it gets the network now: that takes seconds the first time. */
    @Synchronized fun warm() {
        val model = settings.network
        if (warm || model == null || settings.npu != null) return
        warm = true
        worker.execute { if (spare() > NEEDS) NativeBridge.warmEnhancer(model) }
    }

    /** Memory that can be taken before Android begins to end programs. */
    private fun spare(): Long = ActivityManager.MemoryInfo().also(memory::getMemoryInfo).let { if (it.lowMemory) 0 else it.availMem - it.threshold }

    @Synchronized fun rest() {
        warm = false
        watched.values.forEach { it.stopWatching() }
        watched.clear()
        worker.execute { NativeBridge.enhancerRests() }
    }

    fun end() { rest(); worker.shutdown() }

    private fun observe(dir: File) {
        if (dir in watched || !dir.isDirectory) return
        watched[dir] = object : FileObserver(dir, CLOSE_WRITE or MOVED_TO or CREATE) {
            override fun onEvent(event: Int, name: String?) {
                val file = File(dir, name ?: return)
                if (event and CREATE != 0) { if (file.isDirectory) watch() }
                else if (!name.startsWith('.') && (name.endsWith(".jpg", true) || name.endsWith(".jpeg", true))) taken(file)
            }
        }.also { it.startWatching() }
    }

    private fun taken(file: File) {
        synchronized(mine) { if (mine[file.path] == file.lastModified()) return }
        val model = settings.network
        val pictures = if (model != null) NativeBridge.recentPictures() else 0L        // now: they are soon forgotten
        val last = NativeBridge.lastPicture()
        val turn = lies(file, last)
        if (model == null || pictures == 0L) {
            if (turn != 0) worker.execute { runCatching { upright(file, turn) }.onFailure { Log.w(TAG, "a photo stays on its side", it) } }
            return
        }
        _busy.update { it + 1 }
        worker.execute {
            try { if (better(file, pictures, model, turn)) _better.tryEmit(file) else if (turn != 0) upright(file, turn) }
            catch (e: Exception) { Log.w(TAG, "a photo stays as it is", e) }
            finally { NativeBridge.forgetPictures(pictures); _busy.update { it - 1 } }
        }
    }

    /** The quarter turns that a photo needs: those of the picture it was made of, if it still has that one's shape and says nothing about it. */
    private fun lies(file: File, last: Long): Int {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(file.path, it) }
        if (size.outWidth != (last shr 16 and 0xffff).toInt() || size.outHeight != (last and 0xffff).toInt()) return 0
        val said = runCatching { ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) }.getOrDefault(0)
        return if (said > ExifInterface.ORIENTATION_NORMAL) 0 else (last shr 32).toInt()
    }

    /** Only says how it is to be turned: every pixel stays as it is. */
    private fun upright(file: File, turn: Int) = replace(file) { next ->
        file.copyTo(next, overwrite = true)
        ExifInterface(next.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "${listOf(ExifInterface.ORIENTATION_NORMAL, ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_ROTATE_270)[turn]}")
            saveAttributes()
        }
    }

    /** Puts what [write] makes in the place of [file], at once and with its date, unless that has changed meanwhile. */
    private fun replace(file: File, write: (File) -> Unit) {
        val time = file.lastModified()
        val size = file.length()
        val next = File(file.parentFile, ".${file.name}.vmable")
        try {
            write(next)
            if (file.lastModified() != time || file.length() != size) return        // deleted or edited meanwhile
            next.setLastModified(time + 1000)       // nearly the same date, but another one: or Files keeps its small picture of the first
            synchronized(mine) { mine[file.path] = next.lastModified() }
            Files.move(next.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally { next.delete() }
    }

    /** False: none of the pictures is this photo. */
    private fun better(file: File, pictures: Long, model: String, turn: Int): Boolean {
        var photo = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired = true
        }
        if (turn != 0) photo = Bitmap.createBitmap(photo, 0, 0, photo.width, photo.height, Matrix().apply { postRotate(90f * turn) }, false).let { if (it.isMutable) it else it.copy(Bitmap.Config.ARGB_8888, true) }
        // The network needs memory. Where there is little, Android would end Ubuntu's programs for it: then only the pictures are merged.
        val npu = settings.npu.orEmpty()
        val spare = spare()
        val room = spare > if (npu.isEmpty()) NEEDS else NPU_NEEDS
        Log.i(TAG, "a photo is made better: ${spare shr 20} MB to spare${if (room) "" else ", too little for the network"}")
        if (!room) NativeBridge.enhancerRests()
        val large = if (room && spare > LARGE_NEEDS) Bitmap.createBitmap(photo.width * 2, photo.height * 2, Bitmap.Config.ARGB_8888) else null
        val made = NativeBridge.enhancePhoto(pictures, photo, large, faces(photo), if (room) model else "", npu)
        if (made <= NativeBridge.ENHANCE_STRANGE) return false
        if (made == NativeBridge.ENHANCE_LARGE) photo = large!!
        replace(file) { next ->
            next.outputStream().use { check(photo.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            runCatching {
                val from = ExifInterface(file.path)
                val to = ExifInterface(next.path)
                for (tag in TAGS) from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
                // Written as "unknown" and 0 otherwise. The photo is upright now.
                to.setAttribute(ExifInterface.TAG_ORIENTATION, "${ExifInterface.ORIENTATION_NORMAL}")
                to.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, "${photo.width}")
                to.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, "${photo.height}")
                to.saveAttributes()
            }.onFailure { Log.w(TAG, "a photo's date", it) }
        }
        return true
    }

    /** Where faces are: left, top, right, bottom of each. Android's own detector, which needs nothing from the network. */
    private fun faces(photo: Bitmap): IntArray {
        val scale = minOf(1f, 640f / maxOf(photo.width, photo.height))
        val small = Bitmap.createScaledBitmap(photo, (photo.width * scale).toInt() / 2 * 2, (photo.height * scale).toInt(), true).copy(Bitmap.Config.RGB_565, false)
        val found = arrayOfNulls<FaceDetector.Face>(8)
        FaceDetector(small.width, small.height, found.size).findFaces(small, found)
        return found.filterNotNull().filter { it.confidence() > 0.4f }.flatMap {
            val eyes = it.eyesDistance()
            val between = PointF().also(it::getMidPoint)
            listOf(between.x - 1.1f * eyes, between.y - eyes, between.x + 1.1f * eyes, between.y + 1.7f * eyes).map { v -> (v / scale).toInt() }
        }.toIntArray()
    }

    private companion object {
        const val TAG = "VMableCamera"
        const val NEEDS = 900L shl 20
        const val NPU_NEEDS = 450L shl 20
        const val LARGE_NEEDS = 800L shl 20
        val TAGS = listOf(
            ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_SOFTWARE, ExifInterface.TAG_IMAGE_DESCRIPTION,
        )
    }
}
