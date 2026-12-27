package com.vmable.dev.engine

import androidx.annotation.StringRes
import com.vmable.dev.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL

/** A concrete installer image on an official server. */
data class IsoRelease(
    val osId: String,
    val arch: GuestArch,
    val version: String,
    val fileName: String,
    val url: String,
    val sha256: String? = null,
)

/** VM defaults the wizard proposes for an OS (VMware picks these from the guest OS type). */
data class OsDefaults(
    val cores: Int = 4,
    val memoryGb: Int = 4,
    val diskGb: Int = 32,
    val firmware: FirmwareType = FirmwareType.UEFI,
    val secureBoot: Boolean = false,
    val tpm: Boolean = false,
    val nicArm: NicModel = NicModel.VIRTIO,
    val nicX86: NicModel = NicModel.E1000E,
)

data class OsEntry(
    val id: String,
    val name: String,
    val family: OsFamily,
    @param:StringRes val edition: Int,
    val arches: Set<GuestArch>,
    val homepage: String,
    val defaults: OsDefaults = OsDefaults(),
    /** Microsoft only offers time-limited links from its download page: open it in the in-app browser. */
    val downloadPage: Map<GuestArch, String> = emptyMap(),
    val resolve: (suspend (GuestArch) -> IsoRelease)? = null,
)

/**
 * Guest OS list for the New VM wizard. Every [OsEntry.resolve] asks the vendor's own server
 * which release is current, so the newest version is downloaded without app updates.
 */
object OsCatalog {
    private val json = Json { ignoreUnknownKeys = true }
    private val both = setOf(GuestArch.AARCH64, GuestArch.X86_64)
    private val x86Only = setOf(GuestArch.X86_64)

    private val windowsDefaults = OsDefaults(cores = 4, memoryGb = 4, diskGb = 64, secureBoot = true, tpm = true,
        nicArm = NicModel.USB_RNDIS, nicX86 = NicModel.E1000E)
    private val desktopLinux = OsDefaults(cores = 4, memoryGb = 4, diskGb = 32)
    private val serverLinux = OsDefaults(cores = 2, memoryGb = 2, diskGb = 20)

    val entries: List<OsEntry> = listOf(
        OsEntry("windows11", "Windows 11", OsFamily.WINDOWS, R.string.os_windows11, both,
            "https://www.microsoft.com/software-download/windows11", windowsDefaults,
            downloadPage = mapOf(
                GuestArch.AARCH64 to "https://www.microsoft.com/en-us/software-download/windows11arm64",
                GuestArch.X86_64 to "https://www.microsoft.com/en-us/software-download/windows11",
            )),
        OsEntry("windows10", "Windows 10", OsFamily.WINDOWS, R.string.os_windows10, x86Only,
            "https://www.microsoft.com/software-download/windows10", windowsDefaults.copy(secureBoot = false, tpm = false, diskGb = 48),
            downloadPage = mapOf(GuestArch.X86_64 to "https://www.microsoft.com/en-us/software-download/windows10ISO")),
        OsEntry("ubuntu-desktop", "Ubuntu Desktop", OsFamily.LINUX, R.string.os_newest_gpu, both, "https://ubuntu.com/download/desktop",
            desktopLinux, resolve = { ubuntuLatest(it, if (it == GuestArch.X86_64) "desktop-amd64" else "desktop-arm64") }),
        OsEntry("ubuntu-desktop-lts", "Ubuntu Desktop LTS", OsFamily.LINUX, R.string.os_lts, both, "https://ubuntu.com/download/desktop",
            desktopLinux, resolve = { ubuntu(it, if (it == GuestArch.X86_64) "desktop-amd64" else "desktop-arm64") }),
        OsEntry("ubuntu-server", "Ubuntu Server", OsFamily.LINUX, R.string.os_lts, both, "https://ubuntu.com/download/server",
            serverLinux, resolve = { ubuntu(it, if (it == GuestArch.X86_64) "live-server-amd64" else "live-server-arm64") }),
        OsEntry("fedora-workstation", "Fedora Workstation", OsFamily.LINUX, R.string.os_newest, both, "https://fedoraproject.org/workstation/",
            desktopLinux, resolve = { fedora(it, "Workstation") }),
        OsEntry("fedora-server", "Fedora Server", OsFamily.LINUX, R.string.os_newest, both, "https://fedoraproject.org/server/",
            serverLinux, resolve = { fedora(it, "Server") }),
        OsEntry("debian", "Debian", OsFamily.LINUX, R.string.os_network, both, "https://www.debian.org/distrib/",
            serverLinux.copy(memoryGb = 2, diskGb = 24), resolve = ::debian),
        OsEntry("kali", "Kali Linux", OsFamily.LINUX, R.string.new_installer, both, "https://www.kali.org/get-kali/",
            desktopLinux, resolve = ::kali),
        OsEntry("opensuse-tumbleweed", "openSUSE Tumbleweed", OsFamily.LINUX, R.string.os_rolling, both,
            "https://get.opensuse.org/tumbleweed/", desktopLinux, resolve = ::tumbleweed),
        OsEntry("rocky", "Rocky Linux", OsFamily.LINUX, R.string.os_minimal, both, "https://rockylinux.org/download",
            serverLinux, resolve = { rhelClone(it, "rocky") }),
        OsEntry("alma", "AlmaLinux", OsFamily.LINUX, R.string.os_minimal, both, "https://almalinux.org/get-almalinux/",
            serverLinux, resolve = { rhelClone(it, "alma") }),
        OsEntry("alpine", "Alpine Linux", OsFamily.LINUX, R.string.os_standard, both, "https://alpinelinux.org/downloads/",
            OsDefaults(cores = 2, memoryGb = 1, diskGb = 8), resolve = ::alpine),
        OsEntry("arch", "Arch Linux", OsFamily.LINUX, R.string.os_monthly, x86Only, "https://archlinux.org/download/",
            serverLinux, resolve = ::arch),
        OsEntry("mint", "Linux Mint", OsFamily.LINUX, R.string.os_cinnamon, x86Only, "https://linuxmint.com/download.php",
            desktopLinux, resolve = ::mint),
        OsEntry("freebsd", "FreeBSD", OsFamily.BSD, R.string.os_stable, both, "https://www.freebsd.org/where/",
            serverLinux, resolve = ::freebsd),
    )

    fun byId(id: String?) = entries.firstOrNull { it.id == id }

    // ---- HTTP helpers --------------------------------------------------------------------------
    private suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "VMable/1.0 (Android)")
        try {
            if (c.responseCode !in 200..299) error("HTTP ${c.responseCode} for $url")
            c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    private suspend fun exists(url: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "HEAD"; c.connectTimeout = 10_000; c.readTimeout = 10_000
            c.setRequestProperty("User-Agent", "VMable/1.0 (Android)")
            (c.responseCode in 200..399).also { c.disconnect() }
        }.getOrDefault(false)
    }

    /** name -> sha256 from SHA256SUMS / CHECKSUM / "SHA256 (name) = hash" files. */
    private fun checksums(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val bsd = Regex("""SHA256 \(([^)]+)\) = ([0-9a-fA-F]{64})""")
        val gnu = Regex("""^([0-9a-fA-F]{64})\s+\*?(\S+)$""")
        for (line in text.lineSequence().map { it.trim() }) {
            bsd.find(line)?.let { out[it.groupValues[1]] = it.groupValues[2].lowercase() }
                ?: gnu.find(line)?.let { out[it.groupValues[2]] = it.groupValues[1].lowercase() }
        }
        return out
    }

    private fun versionKey(s: String): List<Int> = Regex("""\d+""").findAll(s).map { it.value.toInt() }.toList()
    private val versionOrder = Comparator<String> { a, b ->
        val x = versionKey(a); val y = versionKey(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrElse(i) { -1 }).compareTo(y.getOrElse(i) { -1 })
            if (d != 0) return@Comparator d
        }
        0
    }

    private fun pick(sums: Map<String, String>, pattern: Regex): Pair<String, String> =
        sums.entries.filter { pattern.matches(it.key) }.maxWithOrNull { a, b -> versionOrder.compare(a.key, b.key) }
            ?.let { it.key to it.value } ?: error("No matching image on the server")

    private fun armOr(arch: GuestArch, arm: String, x86: String) = if (arch == GuestArch.X86_64) x86 else arm

    // ---- Resolvers -----------------------------------------------------------------------------
    private suspend fun ubuntu(arch: GuestArch, kind: String): IsoRelease {
        val meta = get("https://changelogs.ubuntu.com/meta-release-lts")
        val version = Regex("""Version: ([\d.]+) LTS""").findAll(meta).last().groupValues[1]
        val base = armOr(arch, "https://cdimage.ubuntu.com/releases/$version/release/", "https://releases.ubuntu.com/$version/")
        val (name, sha) = pick(checksums(get(base + "SHA256SUMS")), Regex("""ubuntu-[\d.]+-$kind\.iso"""))
        return IsoRelease("ubuntu", arch, Regex("""ubuntu-([\d.]+)-""").find(name)!!.groupValues[1], name, base + name, sha)
    }

    /** Newest Ubuntu release (interim or LTS) that has the wanted image, from the cdimage/releases listing. */
    private suspend fun ubuntuLatest(arch: GuestArch, kind: String): IsoRelease {
        val versions = Regex("""href="(\d{2}\.\d{2}(?:\.\d+)?)/"""").findAll(get("https://cdimage.ubuntu.com/ubuntu/releases/"))
            .map { it.groupValues[1] }.distinct().sortedWith(versionOrder).toList()
        for (v in versions.reversed().take(4)) {
            val base = armOr(arch, "https://cdimage.ubuntu.com/ubuntu/releases/$v/release/", "https://releases.ubuntu.com/$v/")
            val sums = runCatching { checksums(get(base + "SHA256SUMS")) }.getOrNull() ?: continue
            val hit = runCatching { pick(sums.filterKeys { "beta" !in it }, Regex("""ubuntu-[\d.]+-$kind\.iso""")) }.getOrNull() ?: continue
            return IsoRelease("ubuntu", arch, Regex("""ubuntu-([\d.]+)-""").find(hit.first)!!.groupValues[1], hit.first, base + hit.first, hit.second)
        }
        error("No Ubuntu release found")
    }

    private suspend fun fedora(arch: GuestArch, variant: String): IsoRelease {
        val a = armOr(arch, "aarch64", "x86_64")
        val all = json.parseToJsonElement(get("https://fedoraproject.org/releases.json")).jsonArray.map { it.jsonObject }
        val match = all.filter {
            it.s("variant") == variant && it.s("arch") == a && it.s("link").endsWith(".iso") && it.s("version").all(Char::isDigit) &&
                (variant != "Server" || "dvd" in it.s("link"))
        }
        val best = match.maxByOrNull { it.s("version").toInt() } ?: error("Fedora $variant not found")
        val link = best.s("link")
        return IsoRelease("fedora", arch, best.s("version"), link.substringAfterLast('/'), link, best["sha256"]?.jsonPrimitive?.content)
    }

    private suspend fun debian(arch: GuestArch): IsoRelease {
        val base = "https://cdimage.debian.org/debian-cd/current/${armOr(arch, "arm64", "amd64")}/iso-cd/"
        val (name, sha) = pick(checksums(get(base + "SHA256SUMS")), Regex("""debian-[\d.]+-\w+-netinst\.iso"""))
        return IsoRelease("debian", arch, Regex("""debian-([\d.]+)-""").find(name)!!.groupValues[1], name, base + name, sha)
    }

    private suspend fun kali(arch: GuestArch): IsoRelease {
        val base = "https://cdimage.kali.org/current/"
        val (name, sha) = pick(checksums(get(base + "SHA256SUMS")),
            Regex("""kali-linux-[\d.]+-installer-${armOr(arch, "arm64", "amd64")}\.iso"""))
        return IsoRelease("kali", arch, Regex("""kali-linux-([\d.]+)-""").find(name)!!.groupValues[1], name, base + name, sha)
    }

    private suspend fun tumbleweed(arch: GuestArch): IsoRelease {
        val base = "https://download.opensuse.org/tumbleweed/iso/"
        val line = get(base + "openSUSE-Tumbleweed-DVD-${armOr(arch, "aarch64", "x86_64")}-Current.iso.sha256").trim()
        val (sha, name) = line.split(Regex("""\s+"""), limit = 2)
        val snap = Regex("""Snapshot(\d+)""").find(name)?.groupValues?.get(1) ?: "Current"
        return IsoRelease("opensuse-tumbleweed", arch, snap, name.trim(), base + name.trim(), sha.lowercase())
    }

    private suspend fun rhelClone(arch: GuestArch, which: String): IsoRelease {
        val a = armOr(arch, "aarch64", "x86_64")
        for (major in listOf(11, 10, 9)) {
            val base = if (which == "rocky") "https://download.rockylinux.org/pub/rocky/$major/isos/$a/"
            else "https://repo.almalinux.org/almalinux/$major/isos/$a/"
            val text = runCatching { get(base + "CHECKSUM") }.getOrNull() ?: continue
            val sums = checksums(text).filterKeys { "latest" !in it }
            val (name, sha) = runCatching { pick(sums, Regex(""".*-minimal\.iso""")) }.getOrNull() ?: continue
            val ver = Regex("""-(\d+\.\d+)""").find(name)?.groupValues?.get(1) ?: "$major"
            return IsoRelease(which, arch, ver, name, base + name, sha)
        }
        error("No $which release found")
    }

    private suspend fun alpine(arch: GuestArch): IsoRelease {
        val a = armOr(arch, "aarch64", "x86_64")
        val base = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/$a/"
        val yaml = get(base + "latest-releases.yaml")
        val blocks = yaml.split(Regex("""\n-\s""")).map { it }
        fun field(b: String, k: String) = Regex("""(?m)^\s*$k:\s*(\S+)""").find(b)?.groupValues?.get(1)
        val block = listOf("alpine-standard", "alpine-virt").firstNotNullOfOrNull { f ->
            blocks.firstOrNull { field(it, "flavor") == f && field(it, "iso")?.endsWith(".iso") == true }
        } ?: error("Alpine ISO not found")
        val name = field(block, "iso")!!
        return IsoRelease("alpine", arch, field(block, "version") ?: "", name, base + name, field(block, "sha256"))
    }

    private suspend fun arch(arch: GuestArch): IsoRelease {
        val r = json.parseToJsonElement(get("https://archlinux.org/releng/releases/json/")).jsonObject["releases"]!!
            .jsonArray.first { (it.jsonObject["available"]?.jsonPrimitive?.content ?: "true") == "true" }.jsonObject
        val path = r.s("iso_url")
        return IsoRelease("arch", arch, r.s("version"), path.substringAfterLast('/'),
            "https://geo.mirror.pkgbuild.com$path", r["sha256_sum"]?.jsonPrimitive?.content)
    }

    private suspend fun mint(arch: GuestArch): IsoRelease {
        val root = "https://mirrors.kernel.org/linuxmint/stable/"
        val versions = Regex("""href="([\d.]+)/"""").findAll(get(root)).map { it.groupValues[1] }.sortedWith(versionOrder).toList()
        for (v in versions.reversed()) {
            val text = runCatching { get("$root$v/sha256sum.txt") }.getOrNull() ?: continue
            val (name, sha) = runCatching { pick(checksums(text), Regex("""linuxmint-[\d.]+-cinnamon-64bit\.iso""")) }.getOrNull() ?: continue
            return IsoRelease("mint", arch, v, name, "$root$v/$name", sha)
        }
        error("Linux Mint release not found")
    }

    private suspend fun freebsd(arch: GuestArch): IsoRelease {
        val root = "https://download.freebsd.org/releases/ISO-IMAGES/"
        val versions = Regex("""href="(\d+\.\d+)/"""").findAll(get(root)).map { it.groupValues[1] }.sortedWith(versionOrder).toList()
        val plat = armOr(arch, "arm64-aarch64", "amd64")
        for (v in versions.reversed()) {
            val sums = runCatching { checksums(get("$root$v/CHECKSUM.SHA256-FreeBSD-$v-RELEASE-$plat")) }.getOrNull() ?: continue
            val name = "FreeBSD-$v-RELEASE-$plat-disc1.iso"
            val sha = sums[name] ?: continue
            return IsoRelease("freebsd", arch, v, name, "$root$v/$name", sha)
        }
        error("FreeBSD release not found")
    }

    private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.content ?: ""
}
