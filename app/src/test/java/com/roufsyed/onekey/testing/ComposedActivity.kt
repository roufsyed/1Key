package com.roufsyed.onekey.testing

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestDispatcher
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/**
 * Shows [content] in an activity under Robolectric, for the tests that run on the JVM: the Compose
 * test rule is only on the instrumented tests' classpath.
 *
 * Time stands still except in [pass], which runs what is due on [dispatcher] and draws the frames,
 * so a test decides how far an animation gets. When the constructor returns, the content is laid
 * out and a second has passed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposedActivity(private val dispatcher: TestDispatcher, content: @Composable () -> Unit) {

    private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val frameClock = BroadcastFrameClock()
    private val recomposer = Recomposer(dispatcher + frameClock)
    private var timeNanos = 0L

    init {
        CoroutineScope(dispatcher + frameClock).launch { recomposer.runRecomposeAndApplyChanges() }
        val view = ComposeView(controller.get())
        view.setParentCompositionContext(recomposer)
        view.setContent { MaterialTheme(content = content) }
        controller.get().setContentView(view)
        shadowOf(Looper.getMainLooper()).idle()
        pass(1_000)
    }

    /** Lets [millis] pass, with a frame at the end of every [FRAME_MILLIS]. */
    fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        Snapshot.sendApplyNotifications()
        dispatcher.scheduler.advanceTimeBy(FRAME_MILLIS)
        dispatcher.scheduler.runCurrent()
        timeNanos += FRAME_MILLIS * 1_000_000
        frameClock.sendFrame(timeNanos)
        dispatcher.scheduler.runCurrent()
    }

    /**
     * Sends the app to the background. Animations stand still there and everything else goes on,
     * as Compose has it for a real window (WindowRecomposer.android.kt).
     */
    fun leave() {
        controller.pause().stop()
        recomposer.pauseCompositionFrameClock()
    }

    fun comeBack() {
        recomposer.resumeCompositionFrameClock()
        controller.restart().start().resume()
    }

    fun close() {
        controller.pause().stop().destroy()
        recomposer.cancel()
        dispatcher.scheduler.runCurrent()
    }

    /** Presses Back. False when nothing in the app handles it, so that the system would leave the app. */
    fun pressBack(): Boolean {
        val dispatcher = controller.get().onBackPressedDispatcher
        if (!dispatcher.hasEnabledCallbacks()) return false
        dispatcher.onBackPressed()
        return true
    }

    /** Where the element with this content description is drawn, with all that moves, scales or turns it. */
    fun boundsOf(contentDescription: String): Rect = semantics()
        .single { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(contentDescription) }
        .boundsInRoot

    /** Every element on screen, as TalkBack sees them. */
    fun semantics(): List<SemanticsNode> {
        val view = controller.get().findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        return (view.getChildAt(0) as ViewRootForTest).semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
    }

    companion object {
        const val FRAME_MILLIS = 16L
    }
}
