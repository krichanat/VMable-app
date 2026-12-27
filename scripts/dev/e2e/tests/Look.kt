package com.vmable.dev

import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.vmable.dev.engine.*
import com.vmable.dev.linux.Apps
import androidx.compose.ui.test.performScrollTo
import com.vmable.dev.linux.Disks
import com.vmable.dev.linux.Languages
import com.vmable.dev.linux.LinuxSession
import com.vmable.dev.linux.FocusPoint
import com.vmable.dev.linux.PicturePlace
import com.vmable.dev.linux.PictureShape
import androidx.compose.ui.geometry.Rect
import com.vmable.dev.linux.Looks
import com.vmable.dev.linux.UbuntuSetup
import com.vmable.dev.linux.UbuntuSetup.Step
import com.vmable.dev.ui.LogActivity
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@OptIn(ExperimentalRoborazziApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class Look(name: String, qualifiers: String) : Shots(name, qualifiers) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun all() = listOf(
            arrayOf("pad-en", "en-rUS-w1143dp-h807dp-land-notnight-hdpi"),
            arrayOf("pad-th", "th-rTH-w1143dp-h807dp-land-night-hdpi"),
            arrayOf("phone-th", "th-rTH-w412dp-h915dp-port-notnight-hdpi"),
        )
    }
    @Test fun setUp() {
        ActivityScenario.launch(MainActivity::class.java)
        settle(); shot("home"); tap(R.string.hero_install); shot("dialog")
        down("Trayscale", 1); shot("dialog-apps"); down("Trayscale", 4); shot("dialog-end")
        tap(app.getString(R.string.cancel))
        for (s in listOf(UbuntuSetup.State(Step.DOWNLOAD, 0.4f, "1.8 / 4.6 GB · 31 MB/s"), UbuntuSetup.State(Step.PAUSED, 0.4f, "1.8 / 4.6 GB"), UbuntuSetup.State(Step.VERIFY),
            UbuntuSetup.State(Step.UNPACK, 0.7f), UbuntuSetup.State(Step.CHECK),
            UbuntuSetup.State(Step.FAILED, detail = "vmable-setup: cp: setting attributes for '/var/lib/dbus/machine-id': Permission denied", log = true))) { setup(s); shot(s.step.name.lowercase()) }
        setup(null)
    }

    @Test fun there() {
        File(app.filesDir, "u/.vmable").mkdirs()
        app.getSharedPreferences("ubuntu", 0).edit().putInt("packages", 1516).putInt("changed", 0).apply()
        kotlinx.coroutines.runBlocking { app.repo.load() }
        ActivityScenario.launch(MainActivity::class.java)
        settle(); shot("home-ubuntu")
        org.robolectric.shadows.ShadowEnvironment.addExternalDir("storage")        // the page asks whether it may use all files
        flow<List<Disks.Made>>(app.ubuntu.disks, "_all").value = listOf(Disks.Made("0a", "Work", 64_000_000_000), Disks.Made("0b", "รูปถ่าย", 16_000_000_000))
        flow<Map<String, Long>>(app.ubuntu.disks, "_used").value = mapOf("0a" to 21_300_000_000, "0b" to 0L)
        val all = flow<Map<Apps.App, Apps.State>>(app.apps, "_all"); val working = flow<Boolean>(app.apps, "_working")
        all.value = Apps.App.entries.associateWith { Apps.State.Absent } + mapOf(Apps.App.STORE to Apps.State.Here, Apps.App.CHROME to Apps.State.Busy(0.3f), Apps.App.WPS to Apps.State.Waiting,
            Apps.App.TRAYSCALE to Apps.State.Failed("Could not resolve host: dl.flathub.org"), Apps.App.CODE to Apps.State.Here)
        working.value = true
        settle(); tap(R.string.apps_title); shot("apps"); rule.onAllNodes(hasScrollToNodeAction())[0].also { rule.mainClock.autoAdvance = true }.performScrollToNode(hasText("adb")); rule.mainClock.autoAdvance = false; shot("apps-end")
        tap(R.string.storage); shot("storage")
    }

    @Test fun customize() {
        File(app.filesDir, "u/.vmable").mkdirs()
        kotlinx.coroutines.runBlocking { app.repo.load() }
        ActivityScenario.launch(MainActivity::class.java)
        settle()
        if (!there(app.getString(R.string.customize))) down("Ubuntu", 1)
        tap(R.string.customize)
        fun looks(vararg l: Pair<Looks.Look, Looks.Doing>) {
            flow<Looks.State>(app.looks, "_state").value = Looks.State(true,
                mapOf(Looks.Look.BIBATA_ICE to "v2.0.7", Looks.Look.MACOS to "v2.0.1", Looks.Look.COLLOID to "2026-02-01", Looks.Look.DASH_TO_DOCK to "111", Looks.Look.WOBBLY to "33", Looks.Look.BURN_MY_WINDOWS to "49"),
                mapOf(Looks.Kind.POINTER to "bibata-ice"), setOf(Looks.Look.DASH_TO_DOCK, Looks.Look.BURN_MY_WINDOWS), setOf(Looks.Look.BURN_MY_WINDOWS), mapOf(*l))
        }
        looks(Looks.Look.BIBATA_CLASSIC to Looks.Doing.Busy(0.4f), Looks.Look.BIBATA_AMBER to Looks.Doing.Waiting, Looks.Look.WHITESUR_POINTER to Looks.Doing.Failed("Could not resolve host: github.com")); shot("customize-pointers")
        tap(R.string.look_icons); looks(Looks.Look.PAPIRUS to Looks.Doing.Busy(null)); shot("customize-icons")
        tap(R.string.look_extensions); looks(); shot("customize-extensions")
    }

    @Test fun language() {
        File(app.filesDir, "u/.vmable").mkdirs()
        kotlinx.coroutines.runBlocking { app.repo.load() }
        ActivityScenario.launch(MainActivity::class.java)
        settle(); shot("language-home")
        tap(R.string.language)
        val state = flow<Languages.State>(app.languages, "_state")
        state.value = Languages.State(setOf("en_US", "en_GB", "ja_JP"), used = "en_US"); shot("language")
        state.value = state.value.copy(wanted = "th_TH", doing = Languages.Doing.Busy(0.4f)); shot("language-busy")
        state.value = state.value.copy(doing = Languages.Doing.Failed("Could not resolve host: ports.ubuntu.com")); shot("language-failed")
        app.controller.update { it.copy(vmId = "ubuntu", phase = VmPhase.RUNNING) }
        state.value = Languages.State(setOf("en_US", "th_TH"), chosen = "th_TH", used = "en_US"); shot("language-restart")
    }

    @Test fun cards() {
        File(app.filesDir, "u/.vmable").mkdirs()
        kotlinx.coroutines.runBlocking { app.repo.load() }
        ActivityScenario.launch(MainActivity::class.java)
        settle(); tap(R.string.apps_title)
        val all = flow<Map<Apps.App, Apps.State>>(app.apps, "_all"); val working = flow<Boolean>(app.apps, "_working")
        working.value = true
        all.value = mapOf(Apps.App.CHROME to Apps.State.Busy(0.7f), Apps.App.WPS to Apps.State.Waiting); shot("apps-installing")
        working.value = false
        all.value = mapOf(Apps.App.WPS to Apps.State.Waiting, Apps.App.OBS to Apps.State.Waiting); shot("apps-paused")
        all.value = mapOf(Apps.App.TRAYSCALE to Apps.State.Failed("Could not resolve host: dl.flathub.org")); shot("apps-failed")
    }

    @Test fun desktop() {
        File(app.filesDir, "u/.vmable").mkdirs()
        kotlinx.coroutines.runBlocking { app.repo.load() }
        app.controller.update { it.copy(vmId = "ubuntu", phase = VmPhase.STARTING) }
        var router: com.vmable.dev.input.InputRouter? = null
        ActivityScenario.launch(com.vmable.dev.ui.display.VmDisplayActivity::class.java).onActivity { a ->
            router = a.javaClass.getDeclaredField("router").apply { isAccessible = true }.get(a) as com.vmable.dev.input.InputRouter
        }
        shot("desktop-starting")
        app.controller.update { it.copy(phase = VmPhase.RUNNING, bridgeConnected = true, guestWidth = 3000, guestHeight = 2120) }; shot("desktop")
        rule.onNodeWithContentDescription(app.getString(R.string.display_controls)).performClick(); shot("desktop-toolbar")
        val keys = hasContentDescription(app.getString(R.string.display_keys))
        fun on() = rule.onAllNodes(keys).fetchSemanticsNodes().joinToString { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ToggleableState).toString() }
        println("$name keys: " + on())
        rule.onAllNodes(keys)[0].performClick(); println("$name after: " + on()); repeat(3) { settle(); println("$name after: " + on()) }
        if (on() == "Off") { rule.onAllNodes(keys)[0].performTouchInput { down(center); advanceEventTime(60); up() }; settle(); println("$name after a second tap: " + on()) }
        shot("desktop-keys")
        // every key is either in the group or in its menu, and a tap in the menu closes it
        val more = hasContentDescription("More options") or hasContentDescription("ตัวเลือกเพิ่มเติม")
        fun seen(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().withIndex().filter { it.value.layoutInfo.isPlaced && it.value.boundsInRoot.width > 20f }
        println("$name more: " + rule.onAllNodes(more).fetchSemanticsNodes().map { "${it.layoutInfo.isPlaced} ${it.boundsInRoot} ${it.boundsInWindow}" })
        rule.onAllNodes(more)[seen(more).minBy { it.value.boundsInWindow.top }.index].performClick()
        val steps = StringBuilder()
        fun open() = seen(hasText("F12")).isNotEmpty()
        for (i in 1..4) { steps.append(if (open()) "open " else "shut "); settle(300) }
        if (!open()) { rule.onAllNodes(more)[seen(more).minBy { it.value.boundsInWindow.top }.index].performClick(); steps.append("| again: "); for (i in 1..4) { steps.append(if (open()) "open " else "shut "); settle(300) } }
        println("$name steps: $steps"); shot("desktop-keys-menu")
        val all = listOf("Esc", "Tab", "Super", "Alt+Tab", "Super+D", "Super+Space", "Ctrl+Alt+Del") + (1..12).map { "F$it" }
        println("$name missing: " + all.filter { seen(hasText(it)).isEmpty() } + ", twice: " + all.filter { seen(hasText(it)).size > 1 })
        seen(hasText("F12")).firstOrNull()?.let { rule.onAllNodesWithText("F12")[it.index].performClick(); settle(); settle(); println("$name menu closed: " + seen(hasText("F12")).isEmpty()) }
        shot("desktop-keys-after")
        rule.onAllNodes(hasContentDescription(app.getString(R.string.display_hide)))[0].performClick(); shot("desktop-hidden")
        router!!.setFocus(com.vmable.dev.input.InputFocus.WINDOWS); settle(12000)
        router!!.setFocus(com.vmable.dev.input.InputFocus.MOUSE_CAPTURE); shot("desktop-captured")
        router!!.setFocus(com.vmable.dev.input.InputFocus.WINDOWS); settle(12000)
        flowOf(router!!, "_taken").tryEmit(Unit); shot("desktop-fingers")
    }

    /** The cast button: only where Android has a page for it, to which it leads; another icon and name with a second screen. */
    @Test fun cast() {
        kotlinx.coroutines.runBlocking { app.repo.load() }
        app.controller.update { it.copy(vmId = "ubuntu", phase = VmPhase.RUNNING, bridgeConnected = true, guestWidth = 3000, guestHeight = 2120) }
        val page = android.content.Intent(android.provider.Settings.ACTION_CAST_SETTINGS)
        fun there(text: Int) = rule.onAllNodes(hasContentDescription(app.getString(text)) or hasText(app.getString(text)))
        fun toolbar() { rule.onNodeWithContentDescription(app.getString(R.string.display_controls)).performClick(); settle() }
        fun menu() = rule.onAllNodes(hasContentDescription("More options") or hasContentDescription("ตัวเลือกเพิ่มเติม")).let { m ->
            m.fetchSemanticsNodes().indexOfFirst { it.layoutInfo.isPlaced && it.boundsInRoot.width > 20f }.takeIf { it >= 0 }?.let { m[it].performClick(); settle() } }
        ActivityScenario.launch(com.vmable.dev.ui.display.VmDisplayActivity::class.java).use { settle(); toolbar(); menu(); println("$name without a page: ${there(R.string.display_cast).fetchSemanticsNodes().size} buttons") }
        Shadows.shadowOf(app.packageManager).apply {
            val c = android.content.ComponentName("com.android.settings", "com.android.settings.Cast")
            addActivityIfNotPresent(c); addIntentFilterForActivity(c, android.content.IntentFilter(page.action).apply { addCategory(android.content.Intent.CATEGORY_DEFAULT) })
        }
        lateinit var router: com.vmable.dev.input.InputRouter
        ActivityScenario.launch(com.vmable.dev.ui.display.VmDisplayActivity::class.java).onActivity { a ->
            router = a.javaClass.getDeclaredField("router").apply { isAccessible = true }.get(a) as com.vmable.dev.input.InputRouter
        }
        settle(); toolbar(); shot("cast")
        router.twoScreens = true; settle(); menu(); shot("cast-on"); println("$name connected: ${there(R.string.display_cast_on).fetchSemanticsNodes().size}")
        router.twoScreens = false; settle()
        val buttons = there(R.string.display_cast); val seen = buttons.fetchSemanticsNodes().indexOfFirst { it.layoutInfo.isPlaced && it.boundsInRoot.width > 20f }
        buttons[seen].performClick(); settle()
        println("$name leads to: ${Shadows.shadowOf(app).nextStartedActivity?.action}")
        Assert.assertTrue("the toolbar closes", rule.onAllNodesWithContentDescription(app.getString(R.string.display_exit)).fetchSemanticsNodes().isEmpty())
    }

    /** The zoom on the Camera's picture: at the left of a tablet, below on a phone, in a small window too. Sliding turns the ring. */
    @Test fun camera() {
        File(app.filesDir, "u/.vmable").mkdirs()
        kotlinx.coroutines.runBlocking { app.repo.load() }
        val session = LinuxSession(app) {}
        LinuxSession.current.value = session
        app.controller.update { it.copy(vmId = "ubuntu", phase = VmPhase.RUNNING, bridgeConnected = true, guestWidth = 3000, guestHeight = 2120) }
        val cameras = session.cameras
        flow<List<PictureShape>>(cameras, "_shapes").value = PictureShape.entries; flow<PictureShape>(cameras, "_shape").value = PictureShape.CLASSIC
        flow<Float>(cameras, "_tele").value = 3.5f; flow<ClosedFloatingPointRange<Float>?>(cameras, "_range").value = 0.6f..120f
        val phone = name.startsWith("phone")
        cameras.picture.value = if (phone) PicturePlace(Rect(0f, 0.03f, 1f, 1f), 1f, 0.9f, 0.8f) else PicturePlace(Rect(0f, 0.04f, 1f, 1f), 0.92f, 1f, 0.93f)
        app.resources.displayMetrics.let { NativeBridge.content = intArrayOf(0, 0, it.widthPixels, it.heightPixels) + IntArray(12) }
        ActivityScenario.launch(com.vmable.dev.ui.display.VmDisplayActivity::class.java); shot("camera")
        fun stop(of: String) = rule.onAllNodes(hasContentDescription(app.getString(R.string.camera_zoom, of)))
        stop("2")[0].performClick(); settle(); shot("camera-2x"); println("$name after 2: ${cameras.ratio.value}")
        stop("2")[0].performTouchInput { down(center); repeat(12) { moveBy(if (phone) androidx.compose.ui.geometry.Offset(-14f, 0f) else androidx.compose.ui.geometry.Offset(0f, -14f)); advanceEventTime(16) } }
        rule.mainClock.advanceTimeBy(600); captureNow("camera-ring"); println("$name after sliding to more: ${cameras.ratio.value}")
        flow<Float>(cameras, "_ratio").value = 25f; rule.mainClock.advanceTimeBy(200); captureNow("camera-ring-far")
        rule.onRoot().performTouchInput { up() }; settle(3000)
        cameras.javaClass.getDeclaredField("stopsPerStep").apply { isAccessible = true }.setFloat(cameras, 1 / 6f)
        flow<IntRange>(cameras, "_lights").value = -24..24; flow<Int>(cameras, "_light").value = -8
        for ((x, n) in listOf(0.5f to 1, 0.95f to 2)) {        // the slider is at the ring's right, and at its left where there is no room
            flow<FocusPoint?>(cameras, "_point").value = FocusPoint(x, 0.4f, if (n == 1) FocusPoint.Now.LOOKS else FocusPoint.Now.SHARP, n, locked = n == 2)
            rule.mainClock.advanceTimeBy(800); captureNow("camera-focus$n")
        }
        flow<FocusPoint?>(cameras, "_point").value = null
        if (!phone) { cameras.picture.value = PicturePlace(Rect(0.3f, 0.3f, 0.6f, 0.62f), 0.6f, 0.55f, 0.5f); shot("camera-small") }
        LinuxSession.current.value = null
    }

    @Suppress("UNCHECKED_CAST") private fun flowOf(o: Any, field: String) = o.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(o) as kotlinx.coroutines.flow.MutableSharedFlow<Unit>

    @Test fun log() {
        flow<StopReport?>(app.reports, "_last").value = StopReport("Ubuntu 26.10", Why.LOW_MEMORY, "", listOf(StopReport.Part(null, "Ubuntu 26.10 stopped at 2026-12-24 22:52\nOPPO OPD2402, Android 17"),
            StopReport.Part("shell.log", (1..40).joinToString("\n") { "GNOME Shell-Message: 22:52:$it: a line of the log that is rather long, to see how it is broken at the end of the page" })))
        ActivityScenario.launch(LogActivity::class.java); shot("log")
    }
}
