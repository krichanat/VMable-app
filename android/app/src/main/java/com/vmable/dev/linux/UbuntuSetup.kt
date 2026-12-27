package com.vmable.dev.linux

import android.content.Context
import android.system.Os
import android.system.OsConstants.O_CLOEXEC
import android.system.OsConstants.O_CREAT
import android.system.OsConstants.O_EXCL
import android.system.OsConstants.O_WRONLY
import android.text.format.Formatter
import android.util.Log
import androidx.annotation.StringRes
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.engine.GuestArch
import com.vmable.dev.engine.IsoDownloadService
import com.vmable.dev.engine.IsoItem
import com.vmable.dev.engine.IsoRelease
import com.vmable.dev.engine.IsoState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * "Ubuntu 26.10 (Experimental)": downloads the official desktop image, takes the system out of it and puts VMable's own files
 * (assets/native/parts.tar) beside it. No file of an Ubuntu package is changed; dpkg checks that as the last step.
 */
class UbuntuSetup(private val app: VmableApp) {
    enum class Step { DOWNLOAD, PAUSED, VERIFY, UNPACK, CHECK, FAILED }
    /** [log]: the log page has more to say about a failure than [detail]. */
    data class State(val step: Step, val progress: Float? = null, val detail: String = "", val log: Boolean = false)

    /** What the user can do something about: a sentence for the card, and no log. */
    private inner class Told(@StringRes text: Int, vararg args: Any) : IOException(app.getString(text, *args))
    /** A script of ours in Ubuntu ended with an error. The message is its last word, [said] everything. */
    private class Refused(val said: List<String>) : IOException(said.lastOrNull { it.isNotBlank() && !it.startsWith("@") } ?: "no answer")

    private val prefs = app.getSharedPreferences("ubuntu", Context.MODE_PRIVATE)
    private val wanted = MutableStateFlow(prefs.getBoolean("wanted", false))
    private val own = MutableStateFlow<State?>(null)        // what goes on after the download
    private val root = LinuxSession.root(app)
    private val fresh = File(root.parentFile, "u.new")

    /** What to show; null: nothing is being set up. Survives the end of the app: a download then waits as paused. */
    val state: StateFlow<State?> = combine(wanted, own, app.isos.items) { wanted, own, isos ->
        if (!wanted) null else own ?: download(isos.firstOrNull { it.fileName == IMAGE.fileName })
    }.stateIn(app.controller.scope, SharingStarted.Eagerly, null)

    private fun download(i: IsoItem?): State {
        val part = i?.takeIf { it.totalBytes > 0 }?.let { it.doneBytes.toFloat() / it.totalBytes }
        val size = i?.takeIf { it.totalBytes > 0 }?.let { "%.1f / %.1f GB".format(it.doneBytes / 1e9, it.totalBytes / 1e9) }.orEmpty()
        return when (i?.state) {
            IsoState.QUEUED, IsoState.DOWNLOADING -> State(Step.DOWNLOAD, part, size + if (i.speedBps > 0) " · %.0f MB/s".format(i.speedBps / 1e6) else "")
            IsoState.VERIFYING -> State(Step.VERIFY)
            IsoState.READY -> if (app.isos.worker?.isActive == true) State(Step.UNPACK, 0f) else State(Step.PAUSED, 1f)
            IsoState.FAILED -> State(Step.FAILED, part, i.error.orEmpty())
            IsoState.PAUSED, null -> State(Step.PAUSED, part, size)
        }
    }

    /** The size of its disk. */
    val disks = Disks(app)
    val disk = Disk(app, disks)

    /** Free space it takes: all of it while the image is still there, or later with the [apps]. */
    fun space(apps: Set<Apps.App>): Long = maxOf(SPACE_DURING - (image()?.doneBytes ?: 0), SPACE_AFTER + apps.sumOf { it.size } + SPACE_SPARE)

    /** Begins, or goes on after a pause or an error. */
    fun start() {
        own.value = null
        // An image that was in the library before stays there; one that comes for this goes again at the end.
        val mine = prefs.getBoolean("mine", false) || app.isos.items.value.none { it.fileName == IMAGE.fileName }
        prefs.edit().putBoolean("wanted", true).putBoolean("mine", mine).apply()
        wanted.value = true
        // Known before gigabytes are downloaded for nothing.
        if (!Chip.canDraw()) return run { own.value = State(Step.FAILED, detail = app.getString(R.string.ubuntu_no_gpu)) }
        app.isos.enqueue(IMAGE, "Ubuntu Desktop")
        IsoDownloadService.start(app)
    }

    fun pause() { image()?.let { app.isos.pause(it.id) } }

    fun cancel() {
        done()
        app.controller.scope.launchIo { if (app.isos.worker?.isActive != true) removeTree(fresh) }        // or finish() does it
    }

    private fun image() = app.isos.items.value.firstOrNull { it.fileName == IMAGE.fileName }

    private fun done() {
        if (prefs.getBoolean("mine", false)) image()?.let { app.isos.delete(it.id) }
        prefs.edit().remove("wanted").remove("mine").apply()
        wanted.value = false
        own.value = null
    }

    /** The part after the download. Runs in the download service, which keeps the app going meanwhile. */
    suspend fun finish(note: (Float?) -> Unit) = withContext(Dispatchers.IO) {
        val iso = image()?.takeIf { it.state == IsoState.READY }
        if (!wanted.value || iso == null) return@withContext
        val begun = System.currentTimeMillis()
        fun show(s: State) { own.value = s; note(s.progress) }
        try {
            if (iso.sha256 != IMAGE.sha256) {               // a file the user brought: it must be the same image
                show(State(Step.VERIFY))
                if (sha256(app.isos.file(iso)) != IMAGE.sha256) throw Told(R.string.ubuntu_not_official, iso.fileName)
            }
            show(State(Step.UNPACK, 0f))
            removeTree(fresh)
            if (File(root, UNFINISHED).exists()) removeTree(root)       // from a set-up that did not get to its end
            if (root.exists()) throw Told(R.string.ubuntu_there)
            val t0 = System.nanoTime()
            unpack(app.isos.file(iso)) { show(State(Step.UNPACK, it)) }
            val t1 = System.nanoTime()
            addParts(fresh)
            Os.rename(fresh.path, root.path)
            show(State(Step.CHECK))
            configure()
            prefs.edit().putLong("parts", version).apply()
            File(root, UNFINISHED).delete()
            Log.i(TAG, "Ubuntu is set up: unpacked in ${(t1 - t0) / 1000000} ms, the rest in ${(System.nanoTime() - t1) / 1000000} ms")
            done()
            app.repo.load()
        } catch (e: Throwable) {
            Log.w(TAG, "set-up", e)
            removeTree(fresh)
            if (!wanted.value) return@withContext                   // cancelled
            if (e !is Told) app.reports.notSetUp(NAME, begun, e, (e as? Refused)?.said.orEmpty())
            own.value = State(Step.FAILED, detail = e.message ?: e.toString(), log = e !is Told)
        }
    }

    private fun sha256(f: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(4 shl 20); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------------- Ubuntu out of its installer

    private class Item(val layer: SquashFs, val e: SquashFs.Entry)

    private fun unpack(iso: File, progress: (Float) -> Unit) = RandomAccessFile(iso, "r").use { f ->
        val disc = IsoImage(f.channel)
        fun layer(name: String) = disc.find("casper/minimal$name.squashfs")?.let { SquashFs(f.channel, it.start) }
        // What Ubuntu's own installer copies: the system, and on top of it the choice of one language.
        val layers = listOf(layer(""), layer("." + Locale.getDefault().language) ?: layer(".en")).map { it ?: throw IOException("Not the image of Ubuntu Desktop") }

        val all = LinkedHashMap<String, Item>()
        for (layer in layers) for (e in layer.walk { it in LEFT_OUT }) {
            if (e.type != SquashFs.Type.DIRECTORY && all[e.path]?.e?.type == SquashFs.Type.DIRECTORY) all.keys.removeAll { it.startsWith(e.path + "/") }
            when (e.type) {
                SquashFs.Type.REMOVED -> all.remove(e.path)
                SquashFs.Type.OTHER -> Unit
                else -> all[e.path] = Item(layer, e)
            }
        }

        // Directories and links first. An app cannot make hard links: the other names of a file become links to
        // its first one, and vmrun knows them by the "/./".
        make("", 0x1ed)
        make(".vmable", 0x1ed)
        File(fresh, UNFINISHED).writeText("")
        val first = HashMap<Pair<SquashFs, Int>, String>()
        val files = ArrayList<Item>()
        for (i in all.values) when (i.e.type) {
            SquashFs.Type.DIRECTORY -> make(i.e.path, i.e.mode and 0x3ff or 0x1c0)
            SquashFs.Type.LINK -> Os.symlink(target(i.e.path, i.e.target), "$fresh/${i.e.path}")
            else -> first.putIfAbsent(i.layer to i.e.inode, i.e.path)?.let { Os.symlink("$root/./$it", "$fresh/${i.e.path}") } ?: files.add(i)
        }

        val total = files.sumOf { it.e.size }
        val missing = total + files.size * 4096L - fresh.usableSpace
        if (missing > 0) throw Told(R.string.ubuntu_no_room, Formatter.formatShortFileSize(app, missing))

        // Large files one by one, small ones by the block they share, so that no block is unpacked twice.
        val (small, large) = files.partition { it.e.fragment >= 0 }
        val jobs = large.sortedByDescending { it.e.size }.map { listOf(it) } + small.groupBy { it.layer to it.e.fragment }.values
        val next = AtomicInteger()
        val written = AtomicLong()
        val problem = AtomicReference<Throwable?>()
        List(Runtime.getRuntime().availableProcessors()) {
            thread(name = "unpack-$it") {
                try {
                    val readers = layers.associateWith { l -> l.Reader() }
                    while (problem.get() == null) {
                        for (i in jobs.getOrNull(next.getAndIncrement()) ?: break) {
                            if (!wanted.value) throw IOException("Cancelled")
                            write(readers.getValue(i.layer), i.e)
                            val before = written.getAndAdd(i.e.size)
                            if (before * 100 / total != (before + i.e.size) * 100 / total) progress((before + i.e.size).toFloat() / total)
                        }
                    }
                } catch (e: Throwable) { problem.compareAndSet(null, e) }
            }
        }.forEach { it.join() }
        problem.get()?.let { throw it }
        for (i in all.values) if (i.e.type == SquashFs.Type.DIRECTORY) File(fresh, i.e.path).setLastModified(i.e.mtime * 1000)
    }

    private fun make(path: String, mode: Int) = File(fresh, path).path.let { Os.mkdir(it, 0x1c0); Os.chmod(it, mode) }       // chmod: free of the umask

    private fun write(r: SquashFs.Reader, e: SquashFs.Entry) {
        val path = "$fresh/${e.path}"
        val fd = Os.open(path, O_WRONLY or O_CREAT or O_EXCL or O_CLOEXEC, 0x180)
        try {
            r.copy(e) { b, at, n -> var o = 0; while (o < n) o += Os.write(fd, b, at + o, n - o) }
            Os.fchmod(fd, e.mode and 0x1ff or 0x180)
        } finally { Os.close(fd) }
        File(path).setLastModified(e.mtime * 1000)
    }

    /** Where a link must lead on Android for vmrun: absolute ones, and those that climb over "/", start at our root. */
    private fun target(link: String, to: String): String {
        if (to.startsWith("/")) return if (to == "/dev/null" || to.startsWith("/proc/")) to else "$root$to"
        val depth = link.count { it == '/' }
        if (to.split('/').count { it == ".." } <= depth) return to
        val at = ArrayList(link.split('/').dropLast(1))
        for (p in to.split('/')) when (p) { "", "." -> Unit; ".." -> at.removeLastOrNull(); else -> at.add(p) }
        return "$root/${at.joinToString("/")}"
    }

    // ---------------------------------------------------------------- our own part

    private val version get() = app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime

    /** Gives an Ubuntu that is here already the files of a newer app. The user's settings and Ubuntu's own files stay as they are.
     *  Before the first thing that a newer app asks of its scripts there, be it to start the desktop or a page of the app: until then
     *  they are the old ones. Nothing in Ubuntu runs at that time, as Android ends all of it when it installs the app. */
    @Synchronized fun refresh() {
        if (prefs.getLong("parts", 0) == version) return
        addParts(root)
        run("/usr/local/bin/vmable-setup", "update")
        prefs.edit().putLong("parts", version).apply()
        Log.i(TAG, "Ubuntu has this app's files now")
    }

    private fun addParts(to: File) {
        val p = ProcessBuilder("/system/bin/sh", "-c", "umask 022; exec tar -xf - -C \"$1\"", "sh", to.path).redirectErrorStream(true).start()
        runCatching { app.assets.open("native/parts.tar").use { i -> p.outputStream.use { i.copyTo(it, 1 shl 20) } } }
        val said = p.inputStream.bufferedReader().readText()
        if (p.waitFor() != 0) throw Refused(said.lines())
        for (l in ANDROIDS) runCatching { Os.symlink("/$l", "$to/$l") }         // they may be there already
    }

    /** Starts a command in Ubuntu, as root as far as Ubuntu can tell. */
    fun start(vararg command: String): Process =
        ProcessBuilder(listOf("${app.applicationInfo.nativeLibraryDir}/libvmrun.so", "--root", root.path, "--cwd", "/", "/usr/bin/env", "-i", "VMABLE_ROOT=1",
            "HOME=/root", "LANG=C.UTF-8", "PATH=/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin") + command)
            .directory(root).redirectErrorStream(true).start()

    /** Runs a command like that, and gives what it says. */
    fun run(vararg command: String): List<String> {
        val p = start(*command)
        val said = p.inputStream.bufferedReader().readLines()
        if (p.waitFor() != 0) throw Refused(said)
        return said
    }

    /** Runs vmable-setup inside Ubuntu: the user, the library cache, and dpkg's check of every file. */
    private fun configure() {
        val said = run("/usr/local/bin/vmable-setup", "${android.os.Process.myUid()}")
        val checked = said.firstOrNull { it.startsWith("@checked ") }?.split(' ') ?: throw Refused(said)
        prefs.edit().putInt("packages", checked[1].toInt()).putInt("changed", checked[2].toInt()).apply()
    }

    /** What dpkg said at the end: how many packages it compared, and how many files were not as Ubuntu made them. */
    val checked: Pair<Int, Int>? get() = prefs.getInt("packages", 0).takeIf { it > 0 }?.let { it to prefs.getInt("changed", 0) }

    /** The user deletes Ubuntu: out of sight at once, off the disk in the background. */
    fun remove() {
        val old = File(root.parentFile, "u.old")
        prefs.edit().remove("packages").remove("changed").apply()
        app.controller.scope.launchIo { disks.removeAll(); removeTree(old); if (root.renameTo(old)) removeTree(old) }
    }

    /** After an end in the middle of a deletion. */
    fun tidy() = removeTree(File(root.parentFile, "u.old"))

    companion object {
        private const val TAG = "VMableLinux"
        const val NAME = "Ubuntu 26.10"
        /** The release as Canonical published it. The checksum is part of the app: no other file can take its place. */
        val IMAGE = IsoRelease("ubuntu-desktop", GuestArch.AARCH64, "26.10", "ubuntu-26.10-desktop-arm64.iso",
            "https://cdimage.ubuntu.com/ubuntu/releases/26.10/release/ubuntu-26.10-desktop-arm64.iso",
            "9242a38c47eb53a5beb153c249d4843e4366f8955e9b972663e4ab7989311e9f")
        const val IMAGE_SIZE = 4_601_491_456L
        const val SPACE_AFTER = 4_000_000_000L
        /** For what is downloaded and deleted again. */
        private const val SPACE_SPARE = 1_000_000_000L
        private const val SPACE_DURING = IMAGE_SIZE + SPACE_AFTER + 500_000_000L

        /** In the tree until everything is done. */
        const val UNFINISHED = ".vmable/unfinished"

        /** Android's own, for all to see in Ubuntu's directory; vmrun has the same list (binds). */
        private val ANDROIDS = listOf("null", "zero", "full", "random", "urandom", "tty", "ptmx", "pts", "fd", "stdin", "stdout", "stderr",
            "kgsl-3d0", "mali0", "dma_heap", "ion" /* before Linux 5.6 */).map { "dev/$it" } + listOf("proc", "sys/devices/system/cpu")

        /** What needs a kernel of Ubuntu's own (snaps do, too), and what Android or parts.tar has instead. */
        private val LEFT_OUT = setOf("boot", "cdrom", "dev", "proc", "sys", "run", "tmp", "snap", "usr/src", "usr/lib/modules", "usr/lib/firmware",
            "usr/lib/snapd", "var/lib/snapd", "etc/apt/sources.list.d/cdrom.sources")

        /** Deletes a directory. Never follows the links in it: some lead to Android's /proc and /dev. */
        fun removeTree(dir: File) {
            if (!Files.isDirectory(dir.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(f: Path, a: BasicFileAttributes): FileVisitResult { Files.delete(f); return FileVisitResult.CONTINUE }
                override fun postVisitDirectory(d: Path, e: IOException?): FileVisitResult { Files.delete(d); return FileVisitResult.CONTINUE }
            })
        }

        /** Space a directory takes, links not followed. */
        fun sizeOf(dir: File): Long {
            var sum = 0L
            Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(f: Path, a: BasicFileAttributes): FileVisitResult { if (a.isRegularFile) sum += (a.size() + 4095) / 4096 * 4096; return FileVisitResult.CONTINUE }
                override fun visitFileFailed(f: Path, e: IOException) = FileVisitResult.CONTINUE
            })
            return sum
        }
    }
}

private fun kotlinx.coroutines.CoroutineScope.launchIo(block: () -> Unit) { launch(Dispatchers.IO) { runCatching(block).onFailure { Log.w("VMableLinux", "tidying up", it) } } }
