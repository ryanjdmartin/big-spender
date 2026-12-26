package com.publabs.bigspender.testutil

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.BigSpenderApp
import com.publabs.bigspender.MainActivity
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowChoreographer

/**
 * Opens the real app and uses it the way a person does: taps what carries a text and waits for what
 * should show. Screens, transitions and effects run on the main thread with frames that come as
 * time passes, as on a phone, so this is for what no view model test sees: which screen follows
 * and what it says.
 *
 * The test needs `@Config(application = BigSpenderApp::class)`, with a window tall enough for what it
 * taps (lists only hold the rows in view), and must [close] the app: an activity left open answers
 * the navigation requests meant for the next test's.
 */
class AppDriver {
    private val looper = shadowOf(Looper.getMainLooper())
    private val activity: ActivityController<MainActivity>
    val container: AppContainer = ApplicationProvider.getApplicationContext<BigSpenderApp>().container

    init {
        // Left alone, Robolectric moves the clock itself for every frame, and a progress bar, which
        // always wants one more, would keep the app from ever coming to rest.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(FRAME)
        activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        until("the categories and accounts of a first run") {
            runBlocking { container.accounts.getAll().isNotEmpty() && container.categories.getTree().isNotEmpty() }
        }
    }

    /** What the top bar says, which names the screen. */
    val title: String?
        get() = nodes().filter { it.texts.isNotEmpty() && !it.boundsInWindow.isEmpty }.minByOrNull { it.boundsInWindow.top }?.texts?.first()

    /** Whether something on screen says [text], or starts with it. */
    fun shows(text: String): Boolean = nodes().any { node -> node.texts.any { it.startsWith(text) } }

    /** Taps the button, card or row that carries [text]. */
    fun tap(text: String) = tap("\"$text\"", isTab = false) { text in it.texts }

    /** Taps a tab of the bottom bar. */
    fun tab(label: String) = tap("the $label tab", isTab = true) { label in it.texts }

    /** Taps an icon, by (the start of) its description. */
    fun icon(description: String) = tap("the $description icon", isTab = false) { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(description) }
    }

    /** The phone's own back button or gesture. */
    fun back() {
        activity.get().onBackPressedDispatcher.onBackPressed()
        settle()
    }

    /** Lets time pass until [condition] holds. */
    fun until(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + PATIENCE.toNanos()
        while (!condition()) {
            if (System.nanoTime() > end) throw AssertionError("Never came: $what. On screen: ${nodes().flatMap { it.texts }}")
            step()
        }
    }

    fun close() {
        activity.pause().stop().destroy()
        looper.idle()
    }

    private fun tap(what: String, isTab: Boolean, match: (SemanticsNode) -> Boolean) {
        fun target() = nodes().filter(match).mapNotNull { it.clickable() }.lastOrNull { (it.config.getOrNull(SemanticsProperties.Role) == Role.Tab) == isTab }
        until("$what, to tap") { target() != null }
        check(target()!!.config[SemanticsActions.OnClick].action!!()) { "$what took no tap" }
        settle()
    }

    /** Longer than the change from one screen to the next takes, so that only the new one is left. */
    private fun settle() = repeat(60) { step() }

    /** One frame, and a moment of real time for the database and other work off the main thread. */
    private fun step() {
        looper.idleFor(FRAME)
        Thread.sleep(2)
    }

    /** Everything on screen, in menus and dialogs too, each of which is a window of its own. */
    private fun nodes(): List<SemanticsNode> =
        WindowInspector.getGlobalWindowViews().mapNotNull(::composeRoot).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }

    private fun composeRoot(view: View): RootForTest? = when (view) {
        is RootForTest -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }

    private val SemanticsNode.texts: List<String> get() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    /** What a tap on this lands on: itself or the nearest thing around it that can be tapped now. */
    private fun SemanticsNode.clickable(): SemanticsNode? =
        generateSequence(this) { it.parent }.firstOrNull { SemanticsActions.OnClick in it.config }?.takeIf { SemanticsProperties.Disabled !in it.config }

    private companion object {
        val FRAME: Duration = Duration.ofMillis(16)
        val PATIENCE: Duration = Duration.ofSeconds(30)
    }
}
