package com.supernova.launcher

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.supernova.launcher.data.LauncherItem
import com.supernova.launcher.data.LauncherModel
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.data.Pref
import com.supernova.launcher.data.StackOptions
import com.supernova.launcher.data.StackedWidget
import com.supernova.launcher.data.WidgetStacks
import com.supernova.launcher.data.WorkspaceGeometry
import com.supernova.launcher.data.supernovaStore
import com.supernova.launcher.fixture.ConfigurableWidget
import com.supernova.launcher.ui.WidgetStackReturn
import com.supernova.launcher.widget.SupernovaWidgetHost
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeNotNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// A widget stack made of two real widgets (the test APK's fixture widget,
// bound twice), on a real home screen: a screen reader steps through it,
// the widget in view is saved and comes back after the launcher is made
// again, the start-up sweep of unused widget ids leaves both widgets bound,
// and "Return stacks to the first widget" brings it back when the screen
// turns off.
//
// Like LayoutEditTest these change the layout and the settings, and put
// both back key for key afterwards, along with the automatic backups
// folder; the two widget ids they bind are freed again. Run them the way
// SmokeTest's header says, never with Gradle's connected tests.
@RunWith(AndroidJUnit4::class)
class WidgetStackTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context = instrumentation.targetContext
    private val appId = context.packageName
    private val graph = context.appGraph
    private val manager = AppWidgetManager.getInstance(context)
    private val host = SupernovaWidgetHost(context.applicationContext, SupernovaWidgetHost.HOST_ID)
    private val provider = ComponentName(instrumentation.context.packageName, ConfigurableWidget::class.java.name)

    private lateinit var storeBefore: Preferences
    private lateinit var modelBefore: LauncherModel
    private lateinit var prefsBefore: LauncherPrefs
    private lateinit var idsBefore: Set<Int>
    private var seen: String? = null
    private val autoBackups = File(context.filesDir, "auto_backups")
    private val autoBackupsKept = File(context.cacheDir, "widget-stack-test-auto-backups")

    @Before
    fun rememberTheLayout() {
        runBlocking {
            storeBefore = context.supernovaStore.data.first()
            prefsBefore = graph.preferences.snapshot()
            modelBefore = graph.repository.modelFlow.first()
        }
        idsBefore = host.appWidgetIds.toSet()
        autoBackupsKept.deleteRecursively()
        if (autoBackups.exists()) autoBackups.copyRecursively(autoBackupsKept, overwrite = true)
        shell("appwidget grantbind --package $appId --user 0")
        showHome()
    }

    @After
    fun putTheLayoutBack() {
        runBlocking {
            context.supernovaStore.edit { store ->
                store.clear()
                store += storeBefore
            }
            assertEquals("the layout wasn't restored", modelBefore, graph.repository.modelFlow.first())
            assertEquals("the settings weren't restored", prefsBefore, graph.preferences.snapshot())
        }
        host.appWidgetIds.filterNot(idsBefore::contains).forEach(host::deleteAppWidgetId)
        shell("appwidget revokebind --package $appId --user 0")
        autoBackups.deleteRecursively()
        if (autoBackupsKept.exists()) autoBackupsKept.copyRecursively(autoBackups, overwrite = true)
        autoBackupsKept.deleteRecursively()
    }

    @Test
    fun aScreenReaderStepsThroughAStackThatKeepsItsPlaceAndItsWidgets() {
        val (stack, ids) = makeStack()

        // The widget just added is the one in view; Previous widget goes
        // back to the first and Next widget on to the second, each saved.
        assertTrue(step(awaitStackNode(2), R.string.widget_stack_previous))
        assertNotNull("the first widget wasn't saved as the one in view", awaitShown(stack.id, 0))
        assertTrue(step(awaitStackNode(1), R.string.widget_stack_next))
        assertNotNull("the second widget wasn't saved as the one in view", awaitShown(stack.id, 1))

        // Made again, the launcher shows the second widget, and its start-up
        // sweep of host ids nothing points at keeps both of the stack's.
        resumedLauncher().let { instrumentation.runOnMainSync { it.recreate() } }
        assertTrue("the home screen didn't come back", shows("workspacePager"))
        resumedLauncher().let { instrumentation.runOnMainSync { it.widgets.adoptRestoredIdsAndSweep() } }
        device.waitForIdle()
        assertNotNull("the stack didn't come back on its second widget", awaitStackNode(2))
        SystemClock.sleep(SWEEP_MS)
        ids.forEach { id ->
            assertTrue("widget $id was swept", id in host.appWidgetIds)
            assertEquals(provider, manager.getAppWidgetInfo(id)?.provider)
        }
    }

    @Test
    fun aStackReturnsToItsFirstWidgetWhenTheScreenTurnsOff() {
        runBlocking { graph.preferences.set(Pref.widgetStackReturn, WidgetStackReturn.SCREEN_OFF) }
        val (stack, _) = makeStack()
        assertNotNull("the stack doesn't show its second widget: $seen", awaitStackNode(2))

        resumedLauncher().let { instrumentation.runOnMainSync { it.widgets.onScreenOff() } }

        assertNotNull("the stack didn't return to its first widget", awaitShown(stack.id, 0))
        assertNotNull("the stack doesn't show its first widget", awaitStackNode(1))
    }

    // Two fixture widgets bound, the first placed on the main page and the
    // second stacked on it, which comes into view, and the stack named so
    // it can be found: the stack and both ids.
    private fun makeStack(): Pair<LauncherItem, List<Int>> {
        assumeFalse("the desktop is locked", prefsBefore.desktopLocked)
        val cols = prefsBefore.gridCols
        val rows = prefsBefore.gridRows
        val page = modelBefore.defaultPage
        val free = WorkspaceGeometry.findFreeCell(modelBefore, page, 2, 2, cols, rows)
        assumeNotNull("no free 2x2 spot on the main page", free)
        val ids = List(2) { host.allocateAppWidgetId() }
        ids.forEach { assumeTrue("binding isn't allowed", manager.bindAppWidgetIdIfAllowed(it, provider)) }
        val flat = provider.flattenToString()
        val stack = runBlocking {
            val repository = graph.repository
            repository.addWidget(page, free!!.first, free.second, cols, rows, ids[0], flat, "Stack test 1", 2, 2)
            val placed = repository.modelFlow.first().items.single { it.appWidgetId == ids[0] }
            val second = StackedWidget(
                id = "stack-test-2", appWidgetId = ids[1], widgetProvider = flat, label = "Stack test 2"
            )
            assertTrue("the second widget didn't stack", repository.addToWidgetStack(placed.id, second))
            val both = repository.modelFlow.first().items.single { it.id == placed.id }
            repository.editStack(placed.id, WidgetStacks.members(both).map { it.id }, StackOptions(name = NAME))
            repository.modelFlow.first().items.single { it.id == placed.id }
        }
        assertEquals(2, WidgetStacks.size(stack))
        assertEquals(1, stack.stackShown)
        return stack to ids
    }

    // The stack's node once it says it shows widget `shown` (from 1) of 2.
    private fun awaitStackNode(shown: Int): AccessibilityNodeInfo? {
        val state = context.getString(R.string.widget_stack_state, shown, 2, "")
        val deadline = SystemClock.uptimeMillis() + WAIT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val n = findNode(instrumentation.uiAutomation.rootInActiveWindow) { it.contentDescription == NAME }
            seen = n?.let { "state ${it.stateDescription}, actions ${it.actionList.mapNotNull { a -> a.label }}" }
            if (n?.stateDescription?.startsWith(state) == true) return n
            SystemClock.sleep(POLL_MS)
        }
        return null
    }

    // The stack's action called `label` taken, on the node found.
    private fun step(node: AccessibilityNodeInfo?, label: Int): Boolean {
        assertNotNull("the stack $NAME isn't on the widget expected: $seen", node)
        val name = context.getString(label)
        val action = node!!.actionList.firstOrNull { it.label == name }
        assertNotNull("the stack doesn't offer \"$name\": $seen", action)
        return node.performAction(action!!.id)
    }

    private fun awaitShown(id: String, index: Int): LauncherItem? = runBlocking {
        repeat(POLLS) {
            val item = graph.repository.modelFlow.first().items.firstOrNull { it.id == id }
            if (item != null && item.stackShown == index) return@runBlocking item
            delay(POLL_MS)
        }
        null
    }

    private fun showHome() {
        // By class: this build needn't be the default home app.
        context.startActivity(
            Intent(context, LauncherActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        assertTrue("the home screen didn't draw", shows("workspacePager"))
        device.waitForIdle()
        // Started while already in front, the launcher takes this as the
        // home button pressed again, which may be set to open the drawer.
        if (device.hasObject(By.res(appId, "drawerSheet"))) {
            device.pressBack()
            device.wait(Until.gone(By.res(appId, "drawerSheet")), WAIT_MS)
        }
    }

    private fun resumedLauncher(): LauncherActivity {
        var activity: LauncherActivity? = null
        instrumentation.runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<LauncherActivity>().singleOrNull()
        }
        return checkNotNull(activity) { "Launcher is not resumed" }
    }

    private fun findNode(
        root: AccessibilityNodeInfo?,
        matches: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        root ?: return null
        if (matches(root)) return root
        for (i in 0 until root.childCount) {
            findNode(root.getChild(i), matches)?.let { return it }
        }
        return null
    }

    private fun shows(viewId: String): Boolean =
        device.wait(Until.hasObject(By.res(appId, viewId)), WAIT_MS)

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private companion object {
        const val NAME = "Stack test"
        const val WAIT_MS = 10_000L
        const val POLL_MS = 100L
        const val POLLS = 50

        // The sweep runs on the launcher's scope; this is ample for it.
        const val SWEEP_MS = 1_000L
    }
}
