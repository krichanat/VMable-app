package com.vmable.dev.linux

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest

class SquashFsTest {
    private fun SquashFs.contents(e: SquashFs.Entry) = ByteArrayOutputStream().also { o -> Reader().copy(e) { b, at, n -> o.write(b, at, n) } }.toByteArray()

    /** sample.bin: 1000 other bytes, then an image made with mksquashfs -comp xz -always-use-fragments. */
    @Test fun readsEveryKindOfEntry() {
        val f = File.createTempFile("sample", null).apply { deleteOnExit(); writeBytes(SquashFsTest::class.java.getResourceAsStream("/sample.bin")!!.readBytes()) }
        RandomAccessFile(f, "r").use { file ->
            val fs = SquashFs(file.channel, 1000)
            val all = fs.walk().associateBy { it.path }
            assertEquals("hello\n", String(fs.contents(all.getValue("small.txt"))))
            assertEquals(0L, all.getValue("empty").size)
            assertEquals("0123456789abcdef".repeat(1024 * 20) + "tail of big", String(fs.contents(all.getValue("a/b/big"))))
            assertArrayEquals(ByteArray(300000) + "after the hole".toByteArray(), fs.contents(all.getValue("a/hole")))
            assertEquals(all.getValue("small.txt").inode, all.getValue("a/same").inode)
            assertEquals("../small.txt", all.getValue("a/link").target)
            assertEquals("/usr/bin/x", all.getValue("abs").target)
            assertEquals(0b111_101_101, all.getValue("a/noise").mode)
            assertEquals(SquashFs.Type.REMOVED, all.getValue("a/gone").type)
            for (i in 0 until 300) assertEquals("file $i\n", String(fs.contents(all.getValue("a/b/f%03d".format(i)))))
            assertEquals(setOf("small.txt", "empty", "abs"), fs.walk { it == "a" }.map { it.path }.toSet())
        }
    }

    /** Against Ubuntu's own layer and what unsquashfs made of it (-Dupper: a layer whose changes to leave out):
     *  ./gradlew testDebugUnitTest -Dlayer=... -Dtree=... -Dupper=... */
    @Test fun matchesUnsquashfs() {
        val layer = System.getProperty("layer").orEmpty(); val tree = System.getProperty("tree").orEmpty()
        assumeTrue(layer.isNotEmpty() && tree.isNotEmpty())
        RandomAccessFile(layer, "r").use { file ->
            val fs = SquashFs(file.channel, 0)
            val t0 = System.nanoTime()
            val all = fs.walk()
            val t1 = System.nanoTime()
            var files = 0; var bytes = 0L; var links = 0; var absent = 0
            val wrong = java.util.Collections.synchronizedList(ArrayList<String>())
            val changed = System.getProperty("upper")?.let { u -> RandomAccessFile(u, "r").use { SquashFs(it.channel, 0).walk().filter { e -> e.type != SquashFs.Type.DIRECTORY }.map { e -> e.path }.toSet() } }.orEmpty()
            val here = all.filter { it.path !in changed }.filter { Files.exists(File(tree, it.path).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS).also { y -> if (!y) absent++ } }
            for (e in here) if (e.type == SquashFs.Type.LINK) { links++; if (Files.readSymbolicLink(File(tree, e.path).toPath()).toString() != e.target) wrong += e.path }
            val plain = here.filter { it.type == SquashFs.Type.FILE && File(tree, it.path).canRead() }.sortedBy { it.fragment }
            files = plain.size; bytes = plain.sumOf { it.size }
            plain.chunked(500).parallelStream().forEach { part ->
                val r = fs.Reader()
                for (e in part) {
                    val md = MessageDigest.getInstance("MD5"); r.copy(e) { b, at, n -> md.update(b, at, n) }
                    val want = MessageDigest.getInstance("MD5").digest(File(tree, e.path).readBytes())
                    if (!md.digest().contentEquals(want)) wrong += e.path
                }
            }
            println("walk ${(t1 - t0) / 1000000} ms, ${all.size} entries, $absent not in the tree; $files files ${bytes / 1000000} MB, $links links in ${(System.nanoTime() - t1) / 1000000} ms; wrong: ${wrong.size} ${wrong.take(5)}")
            assertEquals(emptyList<String>(), wrong)
        }
    }
}
