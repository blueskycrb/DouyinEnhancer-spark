package io.github.twyora.douyinenhancer.hook.spark

import com.highcapable.yukihookapi.hook.log.YLog
import io.github.twyora.douyinenhancer.config.ConfigManager
import io.github.twyora.douyinenhancer.BuildConfig
import io.github.twyora.douyinenhancer.hook.DouyinBaseHooker
import io.github.twyora.douyinenhancer.hook.HookOnMainProcess
import io.github.twyora.douyinenhancer.hook.spark.SparkImBridge
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 打开抖音时给选中的好友各发一条续火花消息，每天每个好友最多一次。
 *
 * 触发时机：抖音主进程 Application 就绪后；IM 未就绪会轮询等待。
 * 去重：ConfigManager.dailySpark 里按「日期 + 当天已发 ID 集合」记录，跨天自动重置。
 */
@HookOnMainProcess
object DailySparkHooker : DouyinBaseHooker() {
    private const val TAG = "DailySpark"
    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)

    override fun onHook() = start()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        // 即使总开关关闭也要抓会话：模块 App 的好友选择页依赖这份列表。
        runAsync()
        runCatching { registerLifecycle() }
            .onFailure { YLog.error("$TAG: register lifecycle failed", it) }
    }

    private fun runAsync() {
        Thread({ runOnce(send = ConfigManager.dailySpark.enabled.value) }, "daily-spark")
            .apply { isDaemon = true }.start()
    }

    private fun registerLifecycle() {
        val app = SparkImBridge.hostContext().applicationContext as? android.app.Application ?: return
        app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            private var visible = 0
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) = Unit
            override fun onActivityStarted(a: android.app.Activity) {
                if (visible++ != 0) return
                runAsync()
            }
            override fun onActivityResumed(a: android.app.Activity) = Unit
            override fun onActivityPaused(a: android.app.Activity) = Unit
            override fun onActivityStopped(a: android.app.Activity) { if (visible > 0) visible-- }
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) = Unit
            override fun onActivityDestroyed(a: android.app.Activity) = Unit
        })
    }

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun dayNow(): String = dayFormat.format(Date())

    private fun runOnce(send: Boolean) {
        runCatching {
            Thread.sleep(START_DELAY_MS)

            var contacts = SparkImBridge.loadContacts()
            var attempt = 0
            while (contacts.isFailure && attempt < MAX_IM_ATTEMPTS) {
                attempt++
                Thread.sleep(IM_POLL_MS)
                contacts = SparkImBridge.loadContacts()
            }
            val rows = contacts.getOrElse {
                YLog.warn("$TAG: IM 未就绪，本轮跳过：${it.message}")
                return
            }
            if (rows.isEmpty()) {
                YLog.warn("$TAG: 会话列表为空，本轮跳过")
                return
            }

            val cfg = ConfigManager.dailySpark
            val today = dayNow()
            val appContext = SparkImBridge.hostContext()
            val contactsJson = org.json.JSONArray().apply { rows.forEach { put(it) } }.toString()
            SparkBridgeClient.putContacts(appContext, contactsJson)

            if (!send) {
                YLog.info("$TAG: 会话列表已同步 ${rows.size} 条；自动发送未开启，本轮不发")
                return
            }

            var sentState = SparkBridgeClient.getSent(appContext)
            if (sentState.day != today) {
                SparkBridgeClient.putSent(appContext, today, emptySet())
                sentState = SparkBridgeClient.SentState(today, emptySet())
            }
            val already = sentState.ids
            val selected = cfg.selectedIds.value
            val text = cfg.message.value.ifBlank { "续火花～" }
            if (selected.isEmpty()) {
                YLog.info("$TAG: 未选择好友，跳过")
                return
            }

            val idToRow = rows.associateBy { it.optString("conversationId") }
            val sent = mutableSetOf<String>()
            selected.forEach { id ->
                if (id in already) return@forEach
                if (!idToRow.containsKey(id)) {
                    YLog.warn("$TAG: 选中的会话不在列表中：$id")
                    return@forEach
                }
                SparkImBridge.sendText(id, text).onSuccess {
                    sent += id
                    YLog.info("$TAG: 已发送给 $id")
                }.onFailure {
                    YLog.warn("$TAG: 发送失败 $id: ${it.message}")
                }
            }
            if (sent.isNotEmpty()) {
                SparkBridgeClient.putSent(appContext, today, already + sent)
                YLog.info("$TAG: 本轮完成，已发 ${sent.size} 个")
            }
        }.onFailure { YLog.error("$TAG: runOnce 异常", it) }
    }
}

private const val START_DELAY_MS = 4_000L
private const val IM_POLL_MS = 2_500L
private const val MAX_IM_ATTEMPTS = 12
