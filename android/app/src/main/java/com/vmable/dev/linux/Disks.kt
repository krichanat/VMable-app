package com.vmable.dev.linux

import android.content.Context
import android.os.SystemClock
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants.S_ISDIR
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Disks that the user makes for Ubuntu beside its own. Such a disk is a directory, files/disks/ID, since Android lets no app mount
 * anything. Its space is taken from Android the moment it is made: files/disks/ID.space is as long as the disk is large, and takes up
 * what is still free on it. As the disk fills, that file gives way ([settle]). So Android counts the whole disk as used from the
 * beginning, nobody else can take the space, and the file says how much is left: vmrun reads it there (drive_size, disk_full).
 */
class Disks(private val context: Context) {
    @Serializable
    data class Made(val id: String, val name: String, val bytes: Long)

    private val dir = File(LinuxSession.root(context).parentFile, "disks")
    private val list = File(dir, "list.json")
    private val storage = context.getSystemService(StorageManager::class.java)
    private val _all = MutableStateFlow(runCatching { Json.decodeFromString<List<Made>>(list.readText()) }.getOrDefault(emptyList()))
    val all: StateFlow<List<Made>> = _all

    /** Bytes in use on each, as [settle] found them. */
    private val _used = MutableStateFlow(emptyMap<String, Long>())
    val used: StateFlow<Map<String, Long>> = _used

    fun directory(d: Made) = File(dir, d.id)
    private fun space(d: Made) = File(dir, "${d.id}.space")

    /** What a new disk can have at most. Android and the programs that run keep a little. */
    fun most(): Long = (storage.getAllocatableBytes(StorageManager.UUID_DEFAULT) - SPARE).coerceAtLeast(0)

    /** Everything that the disks take from Android. */
    fun taken(): Long = _all.value.sumOf { d -> (_used.value[d.id] ?: blocks(directory(d))) + size(space(d)) }

    /** May take seconds. Throws if there is no room. */
    @Synchronized fun make(name: String, bytes: Long): Made {
        if (bytes > most()) throw IOException("not enough space")
        val d = Made("%08x".format(java.security.SecureRandom().nextInt()), name, bytes / BLOCK * BLOCK)
        try {
            Os.mkdir(directory(d).apply { parentFile!!.mkdirs() }.path, 0x1ed)
            RandomAccessFile(space(d), "rw").use { it.setLength(d.bytes); storage.allocateBytes(it.fd, d.bytes) }
            save(_all.value + d)
        } catch (e: Throwable) { space(d).delete(); directory(d).delete(); throw e }
        _used.value += d.id to 0L
        return d
    }

    @Synchronized fun remove(d: Made) {
        save(_all.value - d)            // gone for Ubuntu (Drives); its files then follow
        space(d).delete()
        UbuntuSetup.removeTree(directory(d))
    }

    /** With Ubuntu itself. */
    fun removeAll() { for (d in _all.value) remove(d) }

    private fun save(new: List<Made>) {
        val fresh = File("$list.new")
        fresh.writeText(Json.encodeToString(new))
        Os.rename(fresh.path, list.path)
        _all.value = new
    }

    private val reserved = HashMap<String, Long>()
    private val grown = HashMap<String, Long>()

    /** Lets each disk's reserve be what is free on it. True if one had changed. */
    @Synchronized fun settle(): Boolean {
        var changed = false
        var full = false
        for (d in _all.value) {
            val used = blocks(directory(d))
            val free = (d.bytes - used).coerceAtLeast(0) / BLOCK * BLOCK
            val have = reserved.getOrPut(d.id) { size(space(d)).coerceAtMost(d.bytes) }
            if (free < FULL) full = true
            if (_used.value[d.id] != used) { _used.value += d.id to used; changed = true }
            // More is asked for once a minute at most, as Android's documentation wants it.
            val more = free > have && SystemClock.elapsedRealtime() - (grown[d.id] ?: -MINUTE) >= MINUTE
            if (kotlin.math.abs(free - have) < NEAR && (free == 0L) == (have == 0L) || free > have && !more) continue
            runCatching {
                RandomAccessFile(space(d), "rw").use {
                    if (free < have) { it.setLength(free); it.setLength(d.bytes) }
                    else { grown[d.id] = SystemClock.elapsedRealtime(); if (it.length() != d.bytes) it.setLength(d.bytes); storage.allocateBytes(it.fd, free) }
                }
                reserved[d.id] = free
                changed = true
            }.onFailure { Log.w("VMableLinux", "the space of a disk", it); reserved.remove(d.id) }
        }
        // For vmrun: no new files on a disk that is full. A program that asks how much is free knows anyway, but not all do.
        val note = File(LinuxSession.root(context), ".vmable/full")
        if (full != note.exists()) runCatching { if (full) note.createNewFile() else note.delete() }
        return changed
    }

    companion object {
        const val SPARE = 2 * Disk.GB
        private const val BLOCK = 4096L
        private const val NEAR = 64 * 1024L
        private const val FULL = 128 * 1024L        // vmrun has the same (disk_full)
        private const val MINUTE = 60_000L

        private fun size(f: File) = runCatching { Os.lstat(f.path).st_blocks * 512 }.getOrDefault(0)

        /** Space that is taken by what is in a directory, links not followed. */
        internal fun blocks(dir: File): Long = dir.listFiles().orEmpty().sumOf { f ->
            val st = runCatching { Os.lstat(f.path) }.getOrNull() ?: return@sumOf 0L
            st.st_blocks * 512 + if (S_ISDIR(st.st_mode)) blocks(f) else 0
        }
    }
}
