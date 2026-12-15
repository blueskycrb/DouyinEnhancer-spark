package io.github.twyora.douyinenhancer.hook.feed

import android.view.View
import android.view.ViewGroup
import com.highcapable.yukihookapi.extension.kavaref.intercept
import com.highcapable.yukihookapi.hook.core.YukiHookCreator
import com.highcapable.yukihookapi.hook.log.YLog
import io.github.twyora.douyinenhancer.config.ConfigManager
import io.github.twyora.douyinenhancer.hook.DouyinBaseHooker
import io.github.twyora.douyinenhancer.hook.DouyinPackage
import io.github.twyora.douyinenhancer.hook.HookOnMainProcess
import io.github.twyora.douyinenhancer.utils.Reflect.getField
import io.github.twyora.douyinenhancer.utils.Reflect.resolveMethod
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.IdentityHashMap

private const val SCROLL_DELAY_MS = 120L
private const val MAX_VISITED = 6000
private const val RECYCLER_VIEW_CLASS = "androidx.recyclerview.widget.RecyclerView"

/**
 * 当推荐流里的视频播放到结尾时，自动滑动到下一个视频，避免原地循环播放。
 *
 * 触发点复用 BaseListFragmentPanel.onVideoPlayerEvent 的 EVENT_PLAY_COMPLETED
 * （该事件已被 FeedReplayHooker 验证可靠）。播放完成后从 panel 实例里反射找到
 * 承载视频流的 RecyclerView，取当前可见位置并 smoothScrollToPosition(pos+1)。
 */
@HookOnMainProcess
object AutoPlayNextHooker : DouyinBaseHooker() {
    private val TAG = this::class.simpleName

    private val verbose
        get() = !ConfigManager.module.verboseDisabled.value

    override fun onHook() {
        if (!ConfigManager.feed.autoPlayNext.value) {
            YLog.info("$TAG: auto play next is disabled, skipping hook")
            return
        }

        installAutoPlayNextHook()
            .onSuccess { YLog.info("$TAG: installed auto play next hook") }
            .onFailure { throwable ->
                YLog.error("$TAG: failed to install auto play next hook", throwable)
            }
    }

    private fun installAutoPlayNextHook(): Result<YukiHookCreator.MemberHooker<*>.Handle> = runCatching {
        requireNotNull(
            douyin.baseListFragmentPanel.selfClass
        ) {
            "selfClass is null"
        }.resolveMethod(
            douyin.baseListFragmentPanel.onVideoPlayerEvent()
        ).intercept {
            val result = proceed()

            val status = args.firstOrNull {
                douyin.videoPlayerStatus.selfClass?.isInstance(it) == true
            }
            val code = status?.getField<Int>(douyin.videoPlayerStatus.code)
            if (code != DouyinPackage.VideoPlayerStatusModule.EVENT_PLAY_COMPLETED) {
                return@intercept result
            }

            val panel = instance
            if (verbose) YLog.debug("$TAG: playback completed, scroll to next")

            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { scrollToNext(panel) }
                    .onFailure { YLog.error("$TAG: scroll to next failed", it) }
            }, SCROLL_DELAY_MS)

            result
        }.apply {
            onCallbackFailure { _, throwable ->
                YLog.error("$TAG: failed to detect playback completion", throwable)
            }
        }
    }

    private fun scrollToNext(panel: Any) {
        val recyclerView = findRecyclerView(panel)
        if (recyclerView == null) {
            YLog.warn("$TAG: RecyclerView not found from panel")
            return
        }

        val layoutManager = invoke(recyclerView, "getLayoutManager")
        if (layoutManager == null) {
            YLog.warn("$TAG: LayoutManager not found from RecyclerView")
            return
        }

        var position = (invoke(layoutManager, "findFirstVisibleItemPosition") as? Int) ?: -1
        if (position < 0) {
            position = (invoke(layoutManager, "findFirstCompletelyVisibleItemPosition") as? Int) ?: -1
        }
        if (position < 0) {
            YLog.warn("$TAG: current position unknown")
            return
        }

        val next = position + 1
        val total = (invoke(layoutManager, "getItemCount") as? Int) ?: -1
        if (total in 1..next) {
            if (verbose) YLog.debug("$TAG: already at last item ($position/$total), stop")
            return
        }

        invoke(recyclerView, "smoothScrollToPosition", next)
        if (verbose) YLog.debug("$TAG: scrolled $position -> $next (total=$total)")
    }

    private fun findRecyclerView(root: Any): View? {
        val seen = IdentityHashMap<Any, Boolean>()
        val viewQueue = ArrayDeque<View>()
        val otherQueue = ArrayDeque<Any>()
        root.let { if (it is View) viewQueue.add(it) else otherQueue.add(it) }

        var visited = 0
        while (visited < MAX_VISITED && (!viewQueue.isEmpty() || !otherQueue.isEmpty())) {
            val obj: Any
            val isView: Boolean
            if (!viewQueue.isEmpty()) {
                obj = viewQueue.removeFirst()
                isView = true
            } else {
                obj = otherQueue.removeFirst()
                isView = false
            }
            if (seen.put(obj, true) != null) continue
            visited++

            if (isView && isRecyclerView(obj as View)) return obj as View
            if (obj is ViewGroup) {
                for (i in 0 until obj.childCount) {
                    val child = obj.getChildAt(i) ?: continue
                    viewQueue.addLast(child)
                }
            }

            for (field in allFields(obj.javaClass)) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                if (shouldSkip(value) || value === obj) continue
                if (value is View) viewQueue.addLast(value) else otherQueue.addLast(value)
            }
            if (obj is Collection<*>) {
                for (element in obj) {
                    if (element == null || shouldSkip(element)) continue
                    if (element is View) viewQueue.addLast(element) else otherQueue.addLast(element)
                }
            }
        }
        return null
    }

    private fun shouldSkip(value: Any): Boolean {
        if (value is Number || value is Boolean || value is Char || value is String || value is Enum<*>) return true
        val name = value.javaClass.name
        return name.startsWith("android.content.res.") ||
            name.contains("ClassLoader") ||
            name == "android.app.Application" ||
            name.startsWith("kotlin.") && !name.contains("Collection") && !name.contains("Array")
    }

    private fun isRecyclerView(view: View): Boolean {
        var node: Class<*>? = view.javaClass
        while (node != null && node != Any::class.java) {
            if (node.name == RECYCLER_VIEW_CLASS) return true
            node = node.superclass
        }
        return false
    }

    private fun allFields(type: Class<*>): List<Field> {
        val out = ArrayList<Field>()
        var node: Class<*>? = type
        while (node != null && node != Any::class.java) {
            for (field in node.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                field.isAccessible = true
                out.add(field)
            }
            node = node.superclass
        }
        return out
    }

    private fun invoke(target: Any, name: String, vararg args: Any?): Any? {
        val methods = allMethods(target.javaClass).filter { it.name == name }
        for (method in methods) {
            if (method.parameterTypes.size != args.size) continue
            runCatching { return method.invoke(target, *args) }
        }
        return null
    }

    private fun allMethods(type: Class<*>): List<Method> {
        val out = ArrayList<Method>()
        var node: Class<*>? = type
        while (node != null && node != Any::class.java) {
            for (method in node.declaredMethods) {
                method.isAccessible = true
                out.add(method)
            }
            node = node.superclass
        }
        return out
    }
}
