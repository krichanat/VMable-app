package com.vmable.dev.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ShareTest {
    @Test fun `a name from another app stays in the folder`() {
        assertEquals("evil.png", ShareActivity.safeName("../../.config/evil.png"))
        assertEquals("bashrc", ShareActivity.safeName(".bashrc"))
        assertEquals("a_b.txt", ShareActivity.safeName("a\nb.txt"))
        for (n in listOf(null, "", "..", "/", " . ")) assertEquals("file", ShareActivity.safeName(n))
    }

    @Test fun `a long Thai name fits and keeps its ending`() {
        val n = ShareActivity.safeName("รูป".repeat(100) + ".jpeg")
        assertTrue(n.endsWith(".jpeg") && n.toByteArray().size <= 200)
        assertTrue(ShareActivity.safeName("👋".repeat(100)).let { it.toByteArray().size <= 200 && !it.last().isHighSurrogate() })
    }

    @Test fun `no file is written over`() {
        val d = Files.createTempDirectory("share").toFile()
        assertEquals("a.tar", ShareActivity.free(d, "a.tar").name)
        File(d, "a.tar").createNewFile(); File(d, "b").createNewFile()
        assertEquals("a (1).tar", ShareActivity.free(d, "a.tar").name)
        assertEquals("b (1)", ShareActivity.free(d, "b").name)
        d.deleteRecursively()
    }

    @Test fun `the folder for downloads is the one Ubuntu has`() {
        val root = Files.createTempDirectory("share").toFile()
        val f = File(root, "home/ubuntu/.config/user-dirs.dirs").apply { parentFile!!.mkdirs() }
        assertEquals("home/ubuntu/Downloads", ShareActivity.downloads(root))
        f.writeText("# x\nXDG_DOWNLOAD_DIR=\"\$HOME/ดาวน์โหลด\"\n"); assertEquals("home/ubuntu/ดาวน์โหลด", ShareActivity.downloads(root))
        for (bad in listOf("\$HOME/", "\$HOME/../../etc", "/etc")) { f.writeText("XDG_DOWNLOAD_DIR=\"$bad\"\n"); assertEquals("home/ubuntu/Downloads", ShareActivity.downloads(root)) }
        root.deleteRecursively()
    }

    @Test fun `only a whole address is a link`() {
        assertTrue(ShareActivity.isLink("https://example.org/a?b=c#d"))
        for (t in listOf("see https://example.org", "ftp://example.org", "https://", "intent://x#Intent;end", "https://a b")) assertFalse(t, ShareActivity.isLink(t))
    }
}
