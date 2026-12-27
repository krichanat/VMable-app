package com.vmable.dev.engine

import android.content.Context
import java.io.File

/**
 * VMable guest tools for Linux guests: the clipboard extension for GNOME Shell + install.sh,
 * copied from assets/guest/linux into <vm>/tools before each start. QEMU shows that folder to the
 * guest as a small read-only USB drive labelled VMABLETOOLS; the user runs `sh install.sh` once.
 * (Windows gets its tools through Easy Install instead, see [EasyInstallWriter].)
 */
object GuestTools {
    const val LABEL = "VMABLETOOLS"

    fun dir(repo: VmRepository, vm: VmConfig) = File(repo.vmDir(vm.id), "tools")

    /** True when this VM should get the tools drive. */
    fun wanted(vm: VmConfig) = vm.osFamily == OsFamily.LINUX && vm.hw.clipboardSync

    fun prepare(context: Context, repo: VmRepository, vm: VmConfig) {
        val dst = dir(repo, vm)
        if (!wanted(vm)) {
            dst.deleteRecursively()
            return
        }
        dst.deleteRecursively()
        copy(context, "guest/linux", dst)
        File(dst, "README.txt").writeText(
            "VMable guest tools\r\n\r\n" +
                "Shares the clipboard between this VM and the VMable app (GNOME desktop).\r\n" +
                "Open a terminal here and run:  sh install.sh\r\n" +
                "then log out and back in.\r\n\r\n" +
                "แชร์คลิปบอร์ดระหว่าง VM กับแอป VMable (เดสก์ท็อป GNOME)\r\n" +
                "เปิด Terminal ในไดรฟ์นี้แล้วพิมพ์:  sh install.sh\r\n" +
                "จากนั้นออกจากระบบแล้วเข้าใหม่\r\n",
        )
    }

    private fun copy(context: Context, path: String, dst: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            dst.parentFile?.mkdirs()
            context.assets.open(path).use { i -> dst.outputStream().use { i.copyTo(it) } }
            return
        }
        dst.mkdirs()
        for (c in children) copy(context, "$path/$c", File(dst, c))
    }
}
