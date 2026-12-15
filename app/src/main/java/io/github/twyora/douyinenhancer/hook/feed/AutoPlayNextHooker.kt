package io.github.twyora.douyinenhancer.hook.feed

import android.view.MotionEvent
import android.view.View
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
 * 在其上派发一次「从下往上」的滑动手势，等价于用户手动上滑切到下一个视频。
 * 手势方案与抖音内部使用的容器实现无关，跨版本稳定。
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
            if (verbose) YLog.debug("$TAG: playback completed, swipe to next")

            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { swipeToNext(panel) }
                    .onFailure { YLog.error("$TAG: swipe to next failed", it) }
            }, SCROLL_DELAY_MS)

            result
        }.apply {
            onCallbackFailure { _, throwable ->
                YLog.error("$TAG: failed to detect playback completion", throwable)
            }
        }
    }

    private fun swipeToNext(panel: Any) {
        val root = findRootView(panel)
        if (root == null) {
            YLog.warn("$TAG: root view not found from panel")
            return
        }

        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) {
            YLog.warn("$TAG: root size invalid (${w}x${h})")
            return
        }

        val x = (w * 0.5f)
        val startY = (h * 0.78f)
        val endY = (h * 0.22f)
        val downTime = android.os.SystemClock.uptimeMillis()

        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, startY, 0)
        root.dispatchTouchEvent(down)

        val steps = 8
        for (i in 1..steps) {
            val t = downTime + (i * 12L)
            val y = startY + (endY - startY) * (i.toFloat() / steps)
            val move = MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, x, y, 0)
            root.dispatchTouchEvent(move)
            move.recycle()
        }
        down.recycle()

        val upTime = downTime + (steps * 12L) + 16L
        val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, endY, 0)
        root.dispatchTouchEvent(up)
        up.recycle()

        if (verbose) YLog.debug("$TAG: swiped up ${startY.toInt()}->${endY.toInt()} on ${root.javaClass.simpleName} (${w}x${h})")
    }

    private fun findRootView(panel: Any): View? {
        val seen = IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Any>()
        queue.add(panel)
        var visited = 0
        while (visited < MAX_VISITED && !queue.isEmpty()) {
            val obj = queue.removeFirst()
            if (seen.put(obj, true) != null) continue
            visited++
            if (obj is View) {
                return runCatching { obj.rootView as? View }.getOrNull() ?: obj
            }
            for (field in allFields(obj.javaClass)) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                if (shouldSkip(value) || value === obj) continue
                queue.addLast(value)
            }
            if (obj is Collection<*>) {
                for (element in obj) if (element != null && !shouldSkip(element)) queue.addLast(element)
            }
        }
        return null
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
}
