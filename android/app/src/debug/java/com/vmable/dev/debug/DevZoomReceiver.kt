package com.vmable.dev.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Debug builds only: how smoothly the camera zooms, or what the NPU can do, in numbers. For scripts/dev/zoom-test.sh and npu-test.sh, which put the library there. */
class DevZoomReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, i: Intent) {
        val ways = i.getStringExtra("ways")?.split(',')?.map { it.toFloat() }?.toFloatArray() ?: return
        val dir = File(context.filesDir, "zoom-test")
        // Until this is finished Android does not count the app as one at rest, which it ends to have its memory. It may take a minute.
        val busy = AtomicReference(goAsync())
        fun end() { busy.getAndSet(null)?.finish() }
        Handler(Looper.getMainLooper()).postDelayed(::end, 55_000)
        thread(name = "zoom-test") {
            runCatching { System.load(File(dir, i.getStringExtra("lib")!!).path); run(ways, File(dir, "out").path) }.onFailure { Log.e("vmable-dev", "zoom-test", it) }
            end()
        }
    }

    private external fun run(ways: FloatArray, path: String)
}
