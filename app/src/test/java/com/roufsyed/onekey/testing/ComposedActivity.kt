package com.roufsyed.onekey.testing

import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.view.View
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
import androidx.core.view.children
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestDispatcher
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

/**
 * Shows [content] in an activity under Robolectric, for the tests that run on the JVM: the Compose
 * test rule is only on the instrumented tests' classpath.
 *
 * Time stands still except in [pass], which runs what is due on [dispatcher] and draws the frames,
 * so a test decides how far an animation gets. When the constructor returns, the content is laid
 * out and a second has passed.
 *
 * @param saved what [saveAndClose] kept of an earlier activity, for the one that Android makes of it.
 * @param beforeContent runs on the activity before the content is there. The result of another
 *   activity arrives that early in an activity that Android brings back.
 * @param onFrame runs after every frame, also after those that the constructor and [rotate] draw
 *   before they return.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposedActivity(
    private val dispatcher: TestDispatcher,
    saved: Bundle? = null,
    beforeContent: (ComponentActivity) -> Unit = {},
    private val onFrame: (ComposedActivity) -> Unit = {},
    private val content: @Composable () -> Unit,
) {

    private val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        .let { if (saved == null) it.setup() else it.setup(saved) }
    private val frameClock = BroadcastFrameClock()
    private var crash: Throwable? = null
    private val context = dispatcher + frameClock + CoroutineExceptionHandler { _, e -> crash = e }
    private val recomposer = Recomposer(context)
    private var timeNanos = 0L

    init {
        CoroutineScope(context).launch { recomposer.runRecomposeAndApplyChanges() }
        beforeContent(activity)
        showContent()
    }

    val activity: ComponentActivity get() = controller.get()

    private fun showContent() {
        val view = ComposeView(activity)
        view.setParentCompositionContext(recomposer)
        view.setContent { MaterialTheme(content = content) }
        activity.setContentView(view)
        shadowOf(Looper.getMainLooper()).idle()
        pass(1_000)
    }

    /** Lets [millis] pass, with a frame at the end of every [FRAME_MILLIS]. Fails if the content has crashed. */
    fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        Snapshot.sendApplyNotifications()
        dispatcher.scheduler.advanceTimeBy(FRAME_MILLIS)
        dispatcher.scheduler.runCurrent()
        timeNanos += FRAME_MILLIS * 1_000_000
        frameClock.sendFrame(timeNanos)
        dispatcher.scheduler.runCurrent()
        crash?.let { throw AssertionError("The content crashed", it) }
        onFrame(this)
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

    /**
     * Gives the window focus, as Android does once the activity is on screen and nothing covers
     * it. Robolectric's setup() leaves the window without focus, so the content never has it
     * otherwise.
     */
    fun focus() {
        controller.windowFocusChanged(true)
    }

    /** Turns the phone: Android makes a new activity, which takes over the view models. */
    fun rotate() {
        controller.recreate()
        showContent()
    }

    fun close() {
        controller.pause().stop()
        destroy()
    }

    /**
     * Android closes the activity after [leave], and keeps what this returns. As on the way to the
     * system, it is copied through a [Parcel] first: the end of the activity empties the original.
     */
    fun saveAndClose(): Bundle {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(Bundle().also { controller.saveInstanceState(it) })
            destroy()
            parcel.setDataPosition(0)
            return checkNotNull(parcel.readBundle(javaClass.classLoader))
        } finally {
            parcel.recycle()
        }
    }

    private fun destroy() {
        controller.destroy()
        recomposer.cancel()
        dispatcher.scheduler.runCurrent()
    }

    /** Presses Back. False when nothing in the app handles it, so that the system would leave the app. */
    fun pressBack(): Boolean {
        val dispatcher = activity.onBackPressedDispatcher
        if (!dispatcher.hasEnabledCallbacks()) return false
        dispatcher.onBackPressed()
        return true
    }

    /** Where the element with this content description is drawn, with all that moves, scales or turns it. */
    fun boundsOf(contentDescription: String): Rect = semantics()
        .single { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(contentDescription) }
        .boundsInRoot

    /** Every element on screen, those in open dialogs last, as TalkBack sees them. */
    fun semantics(): List<SemanticsNode> {
        val dialogs = ShadowDialog.getShownDialogs().filter { it.isShowing }.map { it.window!!.decorView }
        return (listOf(activity.window.decorView) + dialogs).flatMap { compositionsIn(it) }
            .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
    }

    private fun compositionsIn(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> view.children.toList().flatMap { compositionsIn(it) }
        else -> emptyList()
    }

    companion object {
        const val FRAME_MILLIS = 16L
    }
}
