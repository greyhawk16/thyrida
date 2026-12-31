package mailbox.app

import android.annotation.SuppressLint
import android.app.Instrumentation
import android.view.ViewGroup
import android.view.Window
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.descendants
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.delay

/** 앱과 같은 프로세스에서 화면을 누른다. 화면 읽기 기능을 쓰면 다른 프로세스에도 글이 남는다. */
internal class Fingers(private val instrumentation: Instrumentation) {
    /** 이 이름이나 글이 붙은 것이 화면에 나오면 누른다. */
    suspend fun press(label: String) {
        var action: (() -> Boolean)? = null
        until {
            instrumentation.runOnMainSync {
                action = nodes().firstOrNull { label in names(it) && SemanticsActions.OnClick in it.config }?.config[SemanticsActions.OnClick]?.action
            }
            action != null
        }
        instrumentation.runOnMainSync { action!!() }
        delay(60)
    }

    fun window(): Window = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).first().window

    /** 아래 셋은 화면 스레드에서 읽는다. */
    fun find(label: String): SemanticsNode? = nodes().firstOrNull { label in names(it) }

    /** 글을 넣는 칸에 든 글자의 수. 비밀번호 칸은 점만 내보내므로 수만 알 수 있다. */
    fun typed(): Int = nodes().sumOf { it.config.getOrNull(SemanticsProperties.EditableText)?.length ?: 0 }

    /** 화면에서의 가운데 자리. */
    fun middle(label: String): String? = box(label)?.split(",")?.map { it.toInt() }?.let { (l, t, r, b) -> "${(l + r) / 2},${(t + b) / 2}" }

    /** 화면에서의 왼쪽, 위, 오른쪽, 아래. */
    fun box(label: String): String? {
        var found: String? = null
        instrumentation.runOnMainSync {
            val at = IntArray(2).also { window().decorView.getLocationOnScreen(it) }
            found = find(label)?.boundsInWindow?.let { "${it.left.toInt() + at[0]},${it.top.toInt() + at[1]},${it.right.toInt() + at[0]},${it.bottom.toInt() + at[1]}" }
        }
        return found
    }

    private fun names(node: SemanticsNode) =
        node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() } + node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text }

    private fun nodes(): Sequence<SemanticsNode> {
        fun walk(node: SemanticsNode): Sequence<SemanticsNode> = sequenceOf(node) + node.children.asSequence().flatMap(::walk)
        val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()
        val views = (activity?.window?.decorView as? ViewGroup)?.descendants ?: emptySequence()
        return views.filterIsInstance<RootForTest>().flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
    }
}

internal suspend fun until(done: () -> Boolean) {
    while (!done()) delay(50)
}

/** 스크립트가 `setprop debug.mailbox.forensic`으로 보낸 값. 다른 길은 앱의 메모리나 다른 프로세스를 더 건드린다. */
@SuppressLint("PrivateApi")
internal fun signal(): String =
    Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "debug.mailbox.forensic") as String
