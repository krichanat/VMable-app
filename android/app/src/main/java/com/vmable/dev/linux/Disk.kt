package com.vmable.dev.linux

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Process
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants.S_ISDIR
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The size of Ubuntu's disk, which the user chooses. There is no disk: Ubuntu is a directory, and Android gives an app no partition.
 * vmrun tells Ubuntu's programs this size and what is left of it (native/vmrun/vmrun.c, disk_size), and they keep to it as they
 * would on a PC. What they do not use stays free for Android.
 */
class Disk(private val context: Context, private val more: Disks) {
    private val prefs = context.getSharedPreferences("ubuntu", Context.MODE_PRIVATE)
    private val root = LinuxSession.root(context)
    private val _gigabytes = MutableStateFlow(prefs.getInt("disk", ALL))

    /** 1 GB = 1000 MB, as Android and GNOME count; [ALL]: whatever Android has left. */
    val gigabytes: StateFlow<Int> = _gigabytes

    /** Takes effect at once, also in an Ubuntu that is running. */
    fun choose(gigabytes: Int) {
        prefs.edit().putInt("disk", gigabytes).apply()
        _gigabytes.value = gigabytes
    }

    val free: Long get() = root.parentFile!!.usableSpace

    /** What Ubuntu takes. Android counts per app, at no cost; the app's few other files are taken off that. */
    fun used(): Long {
        return (all() - more.taken() - others(context.dataDir) - context.getExternalFilesDirs(null).filterNotNull().sumOf { others(it) }).coerceAtLeast(0)
    }

    /** Everything of this app's, as Android counts it. */
    fun all(): Long = context.getSystemService(StorageStatsManager::class.java).queryStatsForUid(StorageManager.UUID_DEFAULT, Process.myUid()).dataBytes

    /** Without Ubuntu and copies of it (u.new, u.old), and the user's disks, which have hundreds of thousands of files. */
    private fun others(dir: File): Long = dir.listFiles().orEmpty().sumOf { f ->
        if (f.parentFile?.name == "files" && (f.name.substringBefore('.') == root.name || f.name == "disks")) return@sumOf 0L
        val st = runCatching { Os.lstat(f.path) }.getOrNull() ?: return@sumOf 0L
        st.st_blocks * 512 + if (S_ISDIR(st.st_mode)) others(f) else 0
    }

    /** Tells vmrun. It works out the changes since then from Android's free space, so now and then is enough. */
    fun tell() {
        val size = _gigabytes.value * GB / BLOCK * BLOCK
        val b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putLong(size).putLong(if (size == 0L) 0 else used()).putLong(free)
        RandomAccessFile(File(root, ".vmable/disk"), "rw").use { it.write(b.array()) }
    }

    companion object {
        const val ALL = 0
        const val GB = 1_000_000_000L
        private const val BLOCK = 4096
    }
}
