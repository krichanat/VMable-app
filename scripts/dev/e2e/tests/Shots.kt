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
import com.vmable.dev.linux.UbuntuSetup
import com.vmable.dev.linux.UbuntuSetup.Step
import com.vmable.dev.ui.LogActivity
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.*
import org.robolectric.*

@OptIn(ExperimentalRoborazziApi::class)
abstract class Shots(protected val name: String, private val qualifiers: String) {
    @get:Rule val rule = createEmptyComposeRule()
    protected val app get() = ApplicationProvider.getApplicationContext<VmableApp>()
    private var n = 0

    @Suppress("UNCHECKED_CAST") protected fun <T> flow(o: Any, field: String) = o.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(o) as MutableStateFlow<T>
    protected fun settle(ms: Long = 1200) { Thread.sleep(150); repeat(4) { shadowOfMain(); rule.mainClock.advanceTimeBy(ms / 4) } }
    private fun shadowOfMain() = Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    protected fun shot(what: String) { settle(); captureNow(what) }
    protected fun captureNow(what: String) { captureScreenRoboImage(File(System.getProperty("e2e.out"), "$name-%02d-$what.png".format(++n)).path); println("$name: $what") }
    protected fun setup(s: UbuntuSetup.State?) { flow<Boolean>(app.ubuntu, "wanted").value = s != null; flow<UbuntuSetup.State?>(app.ubuntu, "own").value = s }
    /** Swipes up what [text] is in, [times] times. */
    protected fun down(text: String, times: Int) = repeat(times) { rule.onAllNodes(hasScrollAction() and hasAnyDescendant(hasText(text)))[0].performTouchInput { swipeUp(durationMillis = 300) }; settle() }
    protected fun tap(text: String) { rule.onAllNodes(hasText(text) or hasContentDescription(text))[0].performClick(); settle() }
    protected fun tap(id: Int) = tap(app.getString(id))
    protected fun there(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** The app's own work ends with it. What went on would find no Android any more, and that would count against the next test. */
    @After fun after() { app.controller.scope.cancel(); shadowOfMain(); runBlocking { withTimeoutOrNull(500) { app.controller.scope.coroutineContext.job.join() } } }

    @Before fun before() { RuntimeEnvironment.setQualifiers(qualifiers); rule.mainClock.autoAdvance = false; app.applicationInfo.nativeLibraryDir = "/data/app/com.vmable.dev/lib/arm64" }
}

