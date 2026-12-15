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

private const val SCROLL_DELAY_MS = 150L
private const val MAX_VISITED = 8000

/**
 * 当推荐流里的视频播放到结尾时，自动滑动到下一个视频，避免原地循环播放。
 *
 * 触发点复用 BaseListFragmentPanel.onVideoPlayerEvent 的 EVENT_PLAY_COMPLETED
 * （该事件已被 FeedReplayHooker 验证可靠）。播放完成后从 panel 里找到界面根 View，
 * 在其 View 树里定位 RecyclerView，然后 smoothScrollBy 一屏高度翻到下一项。
 * 不依赖 LayoutManager / position，跨版本更稳定。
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
        val root = findRootView(panel)
        if (root == null) {
            YLog.warn("$TAG: root view not found from panel")
            return
        }

        val recyclerView = findRecyclerView(root)
        if (recyclerView == null) {
            if (verbose) YLog.debug("$TAG: RecyclerView not found under root ${root.javaClass.simpleName}")
            return
        }

        val height = recyclerView.height.takeIf { it > 0 } ?: root.height
        if (height <= 0) {
            YLog.warn("$TAG: RecyclerView height is 0, skip")
            return
        }

        val before = recyclerView.scrollY
        val invoked = invoke(recyclerView, "smoothScrollBy", 0, height)
        if (verbose) YLog.debug("$TAG: smoothScrollBy(0,$height) on ${recyclerView.javaClass.name} (scrollY $before -> ${recyclerView.scrollY}, ret=$invoked)")
    }

    private fun findRootView(panel: Any): View? {
        val seen = IdentityHashMap<Any, Boolean>()
        val otherQueue = ArrayDeque<Any>()
        otherQueue.add(panel)
        var visited = 0
        while (visited < MAX_VISITED && !otherQueue.isEmpty()) {
            val obj = otherQueue.removeFirst()
            if (seen.put(obj, true) != null) continue
            visited++
            if (obj is View) {
                return runCatching { obj.rootView as? View }.getOrNull() ?: obj
            }
            for (field in allFields(obj.javaClass)) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                if (shouldSkip(value) || value === obj) continue
                otherQueue.addLast(value)
            }
            if (obj is Collection<*>) {
                for (element in obj) if (element != null && !shouldSkip(element)) otherQueue.addLast(element)
            }
        }
        return null
    }

    private fun findRecyclerView(root: View): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        while (visited < MAX_VISITED && !queue.isEmpty()) {
            val view = queue.removeFirst()
            visited++
            if (isRecyclerView(view)) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    val child = view.getChildAt(i) ?: continue
                    queue.addLast(child)
                }
            }
        }
        return null
    }

    private fun isRecyclerView(view: View): Boolean {
        var node: Class<*>? = view.javaClass
        while (node != null && node != Any::class.java) {
            if (node.name.contains("RecyclerView")) return true
            node = node.superclass
        }
        return false
    }

    private fun shouldSkip(value: Any): Boolean {
        if (value is Number || value is Boolean || value is Char || value is String || value is Enum<*>) return true
        val name = value.javaClass.name
        return name.startsWith("android.content.res.") ||
            name.contains("ClassLoader") ||
            name == "android.app.Application"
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
