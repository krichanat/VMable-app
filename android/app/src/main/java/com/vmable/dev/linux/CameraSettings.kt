package com.vmable.dev.linux

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.vmable.dev.engine.IsoDownloadService
import com.vmable.dev.engine.NativeBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/** How Ubuntu's Camera zooms, as the user wants it, and the network that makes its photos sharper: Real-ESRGAN x4plus (BSD-3-Clause). */
class CameraSettings(private val context: Context) {
    sealed interface Model {
        data object Absent : Model
        data object Here : Model
        data class Busy(val part: Float?) : Model
        data class Failed(val why: String) : Model
    }

    private val prefs = context.getSharedPreferences("camera", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "models")
    private val _sharp = MutableStateFlow(prefs.getBoolean("sharp", false))
    private val _far = MutableStateFlow(prefs.getBoolean("far", false))
    private val _farther = MutableStateFlow(prefs.getBoolean("farther", false))
    private val _farthest = MutableStateFlow(prefs.getBoolean("farthest", false))
    private val _smooth = MutableStateFlow(prefs.getBoolean("smooth", true))
    private val _model = MutableStateFlow(if (PARTS.all { it.isIn(dir) }) Model.Here else Model.Absent)

    private val npuDir = File(dir, "npu-2.53.0")
    private val npuParts = NPU[Build.SOC_MODEL].orEmpty()
    private val _onNpu = MutableStateFlow(npuParts.isNotEmpty() && prefs.getBoolean("npu", !_sharp.value))
    /** The device has an NPU that this has been tried on. */
    val hasNpu get() = npuParts.isNotEmpty()
    /** The NPU makes the photos sharper, and not the GPU. Who had the network before is not made to download more without being asked. */
    val onNpu: StateFlow<Boolean> = _onNpu
    private val parts get() = if (_onNpu.value) PARTS + npuParts else PARTS
    /** On the disk. The NPU's program, which is made there, is not counted. */
    val size get() = parts.sumOf { it.size }
    val download get() = parts.sumOf { it.packed }
    /** The first line: for which Android this was made, as another one may have another compiler for the NPU; the second: whether it works. */
    private val npuState = File(npuDir, "state")
    private fun npuWorks(): Boolean? = runCatching { npuState.readLines() }.getOrNull()?.takeIf { it.size == 2 && it[0] == Build.FINGERPRINT }?.let { it[1] == "yes" }

    /** The folder for the NPU, if it is to be used and is ready. */
    val npu: String? get() = npuDir.path.takeIf { _onNpu.value && npuWorks() == true }

    /** Photos are made sharper, so the camera may zoom further than 10 times. */
    val sharp: StateFlow<Boolean> = _sharp
    /** An experiment: 120 times on every device. */
    val far: StateFlow<Boolean> = _far
    /** A bolder one: 200 times with every camera, also the one at the front. */
    val farther: StateFlow<Boolean> = _farther
    /** And for fun: 500 times with all of them. */
    val farthest: StateFlow<Boolean> = _farthest
    val smooth: StateFlow<Boolean> = _smooth
    val model: StateFlow<Model> = _model

    /** One lens beside the next nearer to the main one: at which zoom it comes on, and how it is built in. */
    data class Askew(val at: Float, val degrees: Float, val shift: Float, val size: Float)
    private val _lenses = MutableStateFlow(prefs.getString("lenses", null).orEmpty())
    /** What calibrating has measured, as the native side writes it; empty: it has not been done. */
    val lenses: StateFlow<String> = _lenses
    /** Zooms through all lenses, as long as that takes. Null: that worked; or why not, see [NativeBridge.calibrateLenses]. */
    fun calibrate(): String? {
        val r = NativeBridge.calibrateLenses()
        val (said, from) = NativeBridge.calibratedTelephoto()
        if (from > 0) telephoto(said, from)     // worth knowing even if the lenses could not be compared
        if (r.startsWith("!")) return r.drop(1)
        lenses(r)
        return null
    }
    fun lenses(found: String) { prefs.edit().putString("lenses", found).apply(); _lenses.value = found }

    /** The network's files without their endings, if they are to be used and are there. */
    val network: String? get() = File(dir, NAME).path.takeIf { _sharp.value && _model.value == Model.Here }

    /** From where on Android takes the telephoto lens; [said]: what the lenses' data make of it. Null: not known yet. */
    fun telephoto(said: Float): Float? = prefs.getFloat("telephoto from %.2f".format(Locale.ROOT, said), 0f).takeIf { it > 0 }?.let(::asSold)
    fun telephoto(said: Float, found: Float) = prefs.edit().putFloat("telephoto from %.2f".format(Locale.ROOT, said), found).apply()

    fun sharp(on: Boolean) {
        prefs.edit().putBoolean("sharp", on).apply()
        _sharp.value = on
        if (on && _model.value != Model.Here) {
            if (_model.value !is Model.Busy) _model.value = Model.Busy(null)
            IsoDownloadService.start(context)
        }
    }
    fun onNpu(on: Boolean) {
        prefs.edit().putBoolean("npu", on).apply()
        _onNpu.value = on && hasNpu
        if (on && _sharp.value && npuParts.any { !it.isIn(dir) }) { _model.value = Model.Busy(null); IsoDownloadService.start(context) }
    }

    /** What takes long the first time, so that no photo has to wait for it: when all is downloaded, and in Ubuntu if Android is a new one. */
    @Synchronized fun prepareNpu() {
        if (!_onNpu.value || !_sharp.value || npuWorks() != null || npuParts.any { !it.isIn(dir) }) return
        val free = ActivityManager.MemoryInfo().also(context.getSystemService(ActivityManager::class.java)::getMemoryInfo)
        if (free.lowMemory || free.availMem - free.threshold < PREPARE_NEEDS) return Unit.also { Log.i(TAG, "little memory: the NPU is made ready another time") }
        npuDir.listFiles { f -> f.name.endsWith(".bin") }.orEmpty().forEach { it.delete() }      // another Android's
        val works = NativeBridge.prepareNpu(npuDir.path)
        npuState.writeText("${Build.FINGERPRINT}\n${if (works) "yes" else "no"}")
        Log.i(TAG, "the NPU ${if (works) "is ready" else "does not work: the GPU does it"}")
    }

    fun far(on: Boolean) { prefs.edit().putBoolean("far", on).apply(); _far.value = on }
    fun farther(on: Boolean) { prefs.edit().putBoolean("farther", on).apply(); _farther.value = on }
    fun farthest(on: Boolean) { prefs.edit().putBoolean("farthest", on).apply(); _farthest.value = on }
    fun smooth(on: Boolean) { prefs.edit().putBoolean("smooth", on).apply(); _smooth.value = on }

    /** Gives the space back. */
    fun remove() {
        sharp(false)
        dir.deleteRecursively()
        _model.value = Model.Absent
    }

    val waiting: Boolean get() = _sharp.value && _model.value is Model.Busy

    /** Downloads it if it is wanted. Runs in the download service. */
    suspend fun work(note: (Float?) -> Unit) = withContext(Dispatchers.IO) {
        if (!waiting) return@withContext
        try {
            dir.mkdirs()
            var before = 0L
            for (p in parts) {
                get(p) { done ->
                    coroutineContext.ensureActive()
                    if (!_sharp.value) throw CancellationException("not wanted any more")
                    ((before + done).toFloat() / parts.sumOf { it.packed }).let { _model.value = Model.Busy(it); note(it) }
                }
                before += p.packed
            }
            _model.value = Model.Busy(null)
            note(null)
            prepareNpu()
            _model.value = Model.Here
        } catch (e: CancellationException) {
            _model.value = Model.Absent
            coroutineContext.ensureActive()
        } catch (e: Exception) {
            Log.w(TAG, "the camera's network", e)
            _model.value = Model.Failed("${e.message}")
        }
    }

    /** One file out of a zip that its makers offer: only these bytes of it. It must be exactly the one that was tried. */
    private fun get(p: Part, progress: (Long) -> Unit) {
        val to = File(dir, p.name)
        if (p.isIn(dir)) return
        to.parentFile?.mkdirs()
        val part = File(dir, "${p.name}.part")
        val c = URL(p.source).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 20_000; c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", "VMable/1.0 (Android)")
            c.setRequestProperty("Accept-Encoding", "identity")
            c.setRequestProperty("Range", "bytes=${p.at}-${p.at + p.packed - 1}")
            if (c.responseCode != 206) throw IOException("HTTP ${c.responseCode}")
            val sum = MessageDigest.getInstance("SHA-256")
            val inflater = Inflater(true)
            try {
                InflaterInputStream(c.inputStream, inflater, 1 shl 16).use { from ->
                    part.outputStream().use { out ->
                        val buffer = ByteArray(1 shl 18)
                        var size = 0L
                        while (true) {
                            val n = from.read(buffer)
                            if (n < 0) break
                            size += n
                            if (size > p.size) throw IOException("too long")
                            sum.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                            progress(inflater.bytesRead)
                        }
                    }
                }
            } finally { inflater.end() }
            if (sum.digest().joinToString("") { "%02x".format(it) } != p.sha256) throw IOException("damaged")
            part.setReadOnly()       // Android only runs code from files that nobody can change
            if (!part.renameTo(to)) throw IOException("cannot rename")
        } finally {
            c.disconnect()
            part.delete()
        }
    }

    private class Part(val name: String, val at: Long, val packed: Long, val size: Long, val sha256: String, val source: String = SOURCE) {
        fun isIn(dir: File) = File(dir, name).length() == size
    }

    companion object {
        private const val TAG = "VMableCamera"
        private const val NAME = "realesrgan-x4plus"
        private const val SOURCE = "https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesrgan-ncnn-vulkan-20220424-ubuntu.zip"
        private val PARTS = listOf(
            Part("$NAME.bin", 11_821_827, 30_981_218, 33_424_520, "713ee713b0353afaa27976f0563a64a5043bd70b9bd8936c2e26e25ebcdbcddf"),
            Part("$NAME.param", 42_803_105, 14_080, 116_029, "35330ececcea33b6c397a72548e788d5d53becee4734c50b7fada36e89f10a86"),
        )
        private const val PREPARE_NEEDS = 900L shl 20

        // For the NPU: LiteRT (Google, Apache-2.0), and Qualcomm's delegate, runtime and network with numbers of 8 bits (Qualcomm AI
        // Hub Model License). They come from where their makers offer them, and only to who wants this. See scripts/fetch-npu.sh.
        private const val QNN = "https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-runtime/2.53.0/qnn-runtime-2.53.0.aar"
        private fun npu(name: String, at: Long, packed: Long, size: Long, sha256: String, source: String = QNN) = Part("npu-2.53.0/$name", at, packed, size, sha256, source)
        private val EVERY_NPU = listOf(
            npu("real_esrgan_x4plus.tflite", 703, 13_525_747, 17_549_184, "f04b9f01f5f51aa27f246430f0b790c991d6fd8c96934ea081b7a9bb3da83b02",
                "https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/real_esrgan_x4plus/releases/v0.70.0/real_esrgan_x4plus-tflite-w8a8.zip"),
            npu("libLiteRt.so", 26_238, 2_619_941, 6_181_944, "95c3d829dfa8ce0a64761f939129cbb348b5ec32e242c2f0eaaa4d432a96e2fa",
                "https://dl.google.com/dl/android/maven2/com/google/ai/edge/litert/litert/2.5.0/litert-2.5.0.aar"),
            npu("libQnnTFLiteDelegate.so", 25_268, 373_976, 1_036_696, "5f6a0b237f172d725e99714cae63da8df3defa15fcf0e637a2d7279c4193c214",
                "https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-litert-delegate/2.53.0/qnn-litert-delegate-2.53.0.aar"),
            npu("libQnnHtp.so", 7_151_637, 2_042_857, 5_124_472, "327c4d8d0fde344f179e01a45d5f1a87ceb8b2781dc832ee40a16b00ad6354a3"),
            npu("libQnnHtpPrepare.so", 9_194_557, 36_930_808, 91_626_448, "76c4c6aebd2a8b2d1b124c883204fec671eb3b8294a9efe95f47b60198a54757"),
            npu("libQnnSystem.so", 82_671_573, 1_568_465, 4_319_464, "edb7a38e50fb1351aa45a21150bf7b21f04ee9ff1276d4e420c23d5462141de3"),
        )
        /** What each chip's NPU needs besides. Only chips that this has been tried on; the names are Android's. */
        private val NPU = mapOf(
            "SM8650" to EVERY_NPU + listOf(
                npu("libQnnHtpV75Skel.so", 61_023_977, 4_875_862, 20_832_256, "5400214425fae9881fb1e482f9c237c2a354c228d72faf43331fd670b5decf6e"),
                npu("libQnnHtpV75Stub.so", 65_899_902, 298_857, 816_224, "843537f1c80c42beecc02df1102a80cd5e6be33cf72383d85035fd9127fbf771"),
            ),
            "SM7750" to EVERY_NPU + listOf(
                npu("libQnnHtpV73Skel.so", 55_862_457, 4_862_538, 20_852_764, "ca2a2b232060b49d521db80ec76ab32bb8e3485975ae4e1858f6fc4bc3985e9c"),
                npu("libQnnHtpV73Stub.so", 60_725_058, 298_856, 816_224, "7398b503abec7f3d8b835cdb06787c8e253b7e6527ed1926d7a5bcd969ac27cb"),
            ),
        )

        /** cpp/align.h writes: name, zoom, above, the turn as a complex number, the shift in parts of the width, and since version 9 how much it bends the picture. */
        fun askew(lenses: String): List<Askew> = lenses.lines().mapNotNull { line ->
            val v = line.split(' ').drop(1).mapNotNull(String::toFloatOrNull)
            if (v.size !in 6..7) null else Askew(v[0], Math.toDegrees(atan2(v[3], v[2]).toDouble()).toFloat(), hypot(v[4], v[5]) * 100, (hypot(v[2], v[3]) - 1) * 100)
        }

        /** Android changes to a lens a little before the zoom that its maker sells it as: at 3.4 to one of 3.5 times. Those are mostly halves. */
        fun asSold(from: Float): Float {
            val tenths = (from * 10).roundToInt()
            return (if (tenths % 5 == 4) tenths + 1 else tenths) / 10f
        }

        /**
         * How far a camera may zoom. [tele]: how much longer its telephoto lens is, 0 if it has none. The better the lens, the
         * more of the sensor's pixels are left for the network to work with.
         */
        fun farthest(tele: Float, sharp: Boolean, far: Boolean, farther: Boolean = false, farthest: Boolean = false): Float {
            val tenths = (tele * 10).roundToInt()
            return when {
                farthest -> 500f
                farther -> 200f
                far -> 120f
                !sharp -> 10f
                tenths >= 35 -> 120f
                tenths >= 30 -> 50f
                tenths >= 20 -> 30f
                else -> 10f
            }
        }
    }
}
