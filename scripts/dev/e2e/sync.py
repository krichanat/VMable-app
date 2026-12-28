"""sync.py REPO COPY: the app's project for run.sh. Its sources as they are, with only what needs a real Android replaced."""
import os
import re
import shutil
import subprocess
import sys

R, C = sys.argv[1], sys.argv[2]
HERE = os.path.dirname(os.path.abspath(__file__))
SRC = f"{C}/app/src/main/java/com/vmable/dev"


def sync(a, b, *more):
    os.makedirs(b, exist_ok=True)
    subprocess.run(["rsync", "-a", "--delete", *more, a + "/", b + "/"], check=True)


def change(path, *pairs):
    """Each text must be there exactly once: when the app's source moves on, this says so instead of testing something else."""
    t = open(path).read()
    for old, new in pairs:
        if t.count(old) != 1:
            sys.exit(f"sync.py: {os.path.relpath(path, C)} has this {t.count(old)} times:\n{old}")
        t = t.replace(old, new)
    open(path, "w").write(t)


# ---------------------------------------------------------------- the project
sync(f"{R}/android", C, "--exclude=/app/src", "--exclude=build/", "--exclude=.gradle/", "--exclude=.kotlin/", "--exclude=.cxx/")
sync(f"{R}/android/app/src/main/java", f"{C}/app/src/main/java")
sync(f"{R}/android/app/src/main/res", f"{C}/app/src/main/res", "--exclude=resources.properties")
shutil.copy(f"{R}/android/app/src/main/AndroidManifest.xml", f"{C}/app/src/main/")
os.makedirs(f"{C}/app/src/main/assets/firmware", exist_ok=True)           # not the 100 MB of them: no test needs any, but the app copies this folder
open(f"{C}/app/src/main/assets/firmware/x", "w").close()
sync(f"{HERE}/tests", f"{C}/app/src/test/java/com/vmable/dev")

p = f"{C}/app/build.gradle.kts"
t = open(p).read()
for block in (r"    ndkVersion = .*\n", r"        ndk \{.*\}\n", r"        externalNativeBuild \{\n(?:            .*\n)+        \}\n", r"    externalNativeBuild \{\n(?:        .*\n)+    \}\n",
              r"    androidResources \{.*\n"):
    t, n = re.subn(block, "", t)
    assert n == 1, block
open(p, "w").write(t)
change(p, ("    testOptions.unitTests.all { test ->\n", """    testOptions.unitTests.isIncludeAndroidResources = true
    testOptions.unitTests.all { test ->
        test.maxHeapSize = "2g"
        test.maxParallelForks = 2
        test.outputs.upToDateWhen { false }
        test.systemProperty("roborazzi.test.record", "true")
        test.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
        for ((k, v) in mapOf("maven.repo.local" to "M2", "java.io.tmpdir" to "TMP", "e2e.out" to "OUT", "e2e.repo" to "REPO", "e2e.nests" to "NESTS")) test.systemProperty(k, System.getenv("E2E_$v"))
"""), ("    testImplementation(libs.junit)\n", """    testImplementation(libs.junit)
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.83.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.83.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
"""))

# ---------------------------------------------------------------- the native library: nothing in it, but one can listen
p = f"{SRC}/engine/NativeBridge.kt"
t = open(p).read()
t, n = re.subn(r'\n *init \{ System\.loadLibrary\("vmable"\) \}', "", t)
assert n == 1


def stub(m):
    head, kind = m[1].replace("external ", ""), m[2]
    if not kind:
        return head + " {}"
    value = {"Boolean": "true", "Int": "0", "IntArray": "IntArray(16)", "LongArray": "LongArray(64)", "Long": "0L", "Float": "0f", "FloatArray": "FloatArray(8)", "String": '""'}.get(kind, "null")
    return f"{head}: {kind} = {value}"


open(p, "w").write(re.sub(r"((?:private )?external fun \w+\([^)]*\))(?:: ([\w.?]+))?", stub, t))
change(p, ("private fun nSend(type: Int, a: Int, b: Int, c: Int, d: Int) {}",
           "var sent: ((Int, Int, Int, Int, Int) -> Unit)? = null\n    private fun nSend(type: Int, a: Int, b: Int, c: Int, d: Int) { sent?.invoke(type, a, b, c, d) }"),
       ("fun finger(slot: Int, type: Int, x: Float, y: Float, timeNs: Long) {}",
        "var fingers: ((Int, Int, Float, Float) -> Unit)? = null\n    fun finger(slot: Int, type: Int, x: Float, y: Float, timeNs: Long) { fingers?.invoke(slot, type, x, y) }"),
       ("private fun nContentRect(): IntArray = IntArray(16)", "var content = IntArray(16)\n    private fun nContentRect(): IntArray = content"))

# The panel's pace comes over an eventfd, which Java has not.
t = open(p).read()
t, n = re.subn(r"val calm: Flow<Boolean> = callbackFlow \{.*?\n    \}\.conflate\(\)\.distinctUntilChanged\(\)", "val calm: Flow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)", t, flags=re.S)
assert n == 1
open(p, "w").write(t)

# ---------------------------------------------------------------- Android's LocalSocket: Java's
change(f"{SRC}/linux/DBus.kt", ("import android.net.LocalSocket\n", ""), ("import android.net.LocalSocketAddress\n", ""), ("Process.myUid()", str(os.getuid())))
with open(f"{SRC}/linux/HostSocket.kt", "w") as f:
    f.write('''package com.vmable.dev.linux
import java.net.ProtocolFamily
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
class LocalSocketAddress(val path: String, n: Namespace) { enum class Namespace { FILESYSTEM } }
class LocalSocket {
    private val family = Class.forName("java.net.StandardProtocolFamily").getField("UNIX").get(null) as ProtocolFamily
    private val channel = SocketChannel::class.java.getMethod("open", ProtocolFamily::class.java).invoke(null, family) as SocketChannel
    fun connect(a: LocalSocketAddress) { channel.connect(Class.forName("java.net.UnixDomainSocketAddress").getMethod("of", String::class.java).invoke(null, a.path) as SocketAddress) }
    val inputStream = object : java.io.InputStream() {
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255 }
        override fun read(b: ByteArray, off: Int, len: Int) = channel.read(ByteBuffer.wrap(b, off, len))
    }
    val outputStream = object : java.io.OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) { val x = ByteBuffer.wrap(b, off, len); while (x.hasRemaining()) channel.write(x) }
    }
    fun setFileDescriptorsForSend(f: Array<java.io.FileDescriptor>?) {}
    val ancillaryFileDescriptors: Array<java.io.FileDescriptor>? = null
    fun shutdownInput() { channel.shutdownInput() }
    fun close() = channel.close()
}
''')

# ---------------------------------------------------------------- what Robolectric does not have
change(f"{SRC}/ui/display/VmDisplayActivity.kt", ("private fun askRefreshRate(want: Float) {", "private fun askRefreshRate(want: Float) { if (runCatching { display }.isFailure) return"))
change(f"{SRC}/linux/LinuxSession.kt", ('File("/data/data/${context.packageName}/files/u")', 'File(context.filesDir, "u")'))
# GNOME leaves out a launcher whose program is not there
change(f"{SRC}/linux/AndroidApps.kt", ("Exec=/usr/local/bin/vmable-android", f"Exec={R}/native/guest/usr/local/bin/vmable-android"))
change(f"{SRC}/host/HostMonitor.kt", ('''        context.getSystemService(PowerManager::class.java)
            .addThermalStatusListener(context.mainExecutor) { status -> governor.tick(lastHeadroom, status) }
''', "        runCatching { context.getSystemService(PowerManager::class.java).addThermalStatusListener(context.mainExecutor) { status -> governor.tick(lastHeadroom, status) } }\n"))
