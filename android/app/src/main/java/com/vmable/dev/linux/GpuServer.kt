package com.vmable.dev.linux

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * The way to a GPU that Ubuntu's Mesa has no driver for (Mali). Ubuntu's programs draw with Mesa's Zink, which turns OpenGL
 * into Vulkan; Mesa's Venus sends that through a socket to this server, which hands it to Android's own driver.
 *
 * Two programs of virglrenderer: one listens and passes on, the other draws, with a thread for each program in Ubuntu.
 */
class GpuServer(private val linux: LinuxSession) {
    private var process: Process? = null

    fun start() {
        val socket = File(linux.root, "run/vmable/gpu").apply { parentFile!!.mkdirs(); delete() }
        if (!Chip.isMali()) return
        val libs = linux.context.applicationInfo.nativeLibraryDir
        process = ProcessBuilder("$libs/libvirgl_test_server.so", "--venus", "--no-virgl", "--multi-clients", "--no-fork", "--socket-path", socket.path)
            .redirectErrorStream(true).redirectOutput(File(linux.context.cacheDir, "gpu-server.log"))
            .apply {
                environment()["RENDER_SERVER_EXEC_PATH"] = "$libs/libvirgl_render_server.so"
                environment()["VKR_BUSY_FILE"] = busyFile(linux.context).apply { writeBytes(ByteArray(16)) }.path
            }.start()
        for (i in 1..100) { if (socket.exists()) return; Thread.sleep(20) }
        Log.w(TAG, "the GPU server made no socket")
    }

    fun stop() {
        process?.let { it.destroy(); if (!it.waitFor(1, TimeUnit.SECONDS)) it.destroyForcibly() }
        process = null
        File(linux.root, "run/vmable/gpu").delete()
    }

    companion object {
        private const val TAG = "VMableLinux"
        private fun busyFile(context: Context) = File(context.cacheDir, "gpu-busy")

        /** ns the GPU has worked for Ubuntu so far (vkr_queue.c counts them). */
        fun busy(context: Context): Long {
            val b = ByteBuffer.wrap(busyFile(context).readBytes()).order(ByteOrder.nativeOrder())
            val total = b.getLong(0)
            val since = b.getLong(8)
            return if (since > 0) total + maxOf(0, System.nanoTime() - since) else total
        }
    }
}
