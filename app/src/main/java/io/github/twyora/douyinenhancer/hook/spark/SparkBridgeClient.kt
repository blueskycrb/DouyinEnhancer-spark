package io.github.twyora.douyinenhancer.hook.spark

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import com.highcapable.yukihookapi.hook.log.YLog
import io.github.twyora.douyinenhancer.bridge.SparkBridgeProvider

/**
 * 抖音进程通过 ContentProvider 把续火花数据写进模块 App，绕过只读的 RemoteKVStorage。
 *
 * 模块 App 进程被系统回收后，部分 ROM（如 MIUI）会拦截从抖音进程拉起模块 App 的
 * provider/广播，导致读到默认值（enabled=false）。因此在宿主应用私有目录做一份
 * 配置 / 当天已发记录的本地缓存，provider 不可用时回退到本地缓存。
 */
internal object SparkBridgeClient {
    private const val TAG = "DailySpark"
    private const val HOST_CACHE_PREFS = "dyenhancer_spark_host_cache"
    private const val KEY_CACHE_ENABLED = "enabled"
    private const val KEY_CACHE_MESSAGE = "message"
    private const val KEY_CACHE_SELECTED = "selected"
    private const val KEY_CACHE_DAY = "sent_day"
    private const val KEY_CACHE_IDS = "sent_ids"

    private fun wakeModuleApp(context: Context) {
        runCatching {
            val intent = android.content.Intent(WAKE_ACTION).setPackage(MODULE_PACKAGE)
            intent.addFlags(android.content.Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            context.sendBroadcast(intent)
            Thread.sleep(800)
        }.onFailure { YLog.warn("$TAG: wake module app failed: ${it.message}") }
    }

    private fun cachePrefs(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(HOST_CACHE_PREFS, Context.MODE_PRIVATE)

    fun putContacts(context: Context, json: String): Boolean = runCatching {
        wakeModuleApp(context)
        val bundle = Bundle().apply {
            putString(SparkBridgeProvider.KEY_JSON, json)
            putLong(SparkBridgeProvider.KEY_AT, System.currentTimeMillis())
        }
        val ok = context.contentResolver
            .call(SparkBridgeProvider.URI, SparkBridgeProvider.METHOD_PUT, null, bundle)
            ?.getBoolean(SparkBridgeProvider.KEY_OK) == true
        YLog.info("$TAG: putContacts via provider = $ok (${json.length} chars)")
        ok
    }.getOrElse {
        YLog.warn("$TAG: putContacts failed: ${it.message}")
        false
    }

    data class SentState(val day: String, val ids: Set<String>)

    private const val MODULE_PACKAGE = "io.github.twyora.douyinenhancer"
    private const val WAKE_ACTION = "io.github.twyora.douyinenhancer.spark.WAKE"

    private fun readSentCache(context: Context): SentState = runCatching {
        val p = cachePrefs(context)
        SentState(
            p.getString(KEY_CACHE_DAY, "").orEmpty(),
            p.getStringSet(KEY_CACHE_IDS, emptySet())?.toSet().orEmpty(),
        )
    }.getOrElse { SentState("", emptySet()) }

    private fun writeSentCache(context: Context, state: SentState) {
        runCatching {
            cachePrefs(context).edit()
                .putString(KEY_CACHE_DAY, state.day)
                .putStringSet(KEY_CACHE_IDS, HashSet(state.ids))
                .apply()
        }.onFailure { YLog.warn("$TAG: write local sent cache failed: ${it.message}") }
    }

    fun getSent(context: Context): SentState {
        val remote = runCatching {
            wakeModuleApp(context)
            val result = context.contentResolver
                .call(SparkBridgeProvider.URI, SparkBridgeProvider.METHOD_GET_SENT, null, null)
                ?: return@runCatching null
            if (!result.getBoolean(SparkBridgeProvider.KEY_OK, false)) return@runCatching null
            SentState(
                result.getString(SparkBridgeProvider.KEY_DAY).orEmpty(),
                result.getStringArrayList(SparkBridgeProvider.KEY_IDS)?.toSet().orEmpty(),
            )
        }.getOrElse {
            YLog.warn("$TAG: getSent failed: ${it.message}")
            null
        }
        val local = readSentCache(context)
        if (remote == null) {
            YLog.warn("$TAG: getSent provider unavailable, use local cache (${local.ids.size} ids)")
            return local
        }
        val merged = when {
            local.day == remote.day -> SentState(remote.day, remote.ids + local.ids)
            local.day > remote.day -> local
            else -> remote
        }
        writeSentCache(context, merged)
        return merged
    }

    data class SparkConfig(val enabled: Boolean, val message: String, val selected: Set<String>)

    private fun readConfigCache(context: Context): SparkConfig = runCatching {
        val p = cachePrefs(context)
        SparkConfig(
            p.getBoolean(KEY_CACHE_ENABLED, false),
            p.getString(KEY_CACHE_MESSAGE, null).orEmpty().ifBlank { "续火花～" },
            p.getStringSet(KEY_CACHE_SELECTED, emptySet())?.toSet().orEmpty(),
        )
    }.getOrElse { SparkConfig(false, "续火花～", emptySet()) }

    private fun writeConfigCache(context: Context, config: SparkConfig) {
        runCatching {
            cachePrefs(context).edit()
                .putBoolean(KEY_CACHE_ENABLED, config.enabled)
                .putString(KEY_CACHE_MESSAGE, config.message)
                .putStringSet(KEY_CACHE_SELECTED, HashSet(config.selected))
                .apply()
        }.onFailure { YLog.warn("$TAG: write local config cache failed: ${it.message}") }
    }

    fun getConfig(context: Context): SparkConfig {
        val remote = runCatching {
            wakeModuleApp(context)
            val result = context.contentResolver
                .call(SparkBridgeProvider.URI, SparkBridgeProvider.METHOD_GET_CONFIG, null, null)
                ?: return@runCatching null
            if (!result.getBoolean(SparkBridgeProvider.KEY_OK, false)) return@runCatching null
            SparkConfig(
                result.getBoolean(SparkBridgeProvider.KEY_ENABLED, false),
                result.getString(SparkBridgeProvider.KEY_MESSAGE).orEmpty().ifBlank { "续火花～" },
                result.getStringArrayList(SparkBridgeProvider.KEY_SELECTED)?.toSet().orEmpty(),
            )
        }.getOrElse {
            YLog.warn("$TAG: getConfig failed: ${it.message}")
            null
        }
        if (remote != null) {
            writeConfigCache(context, remote)
            return remote
        }
        val cached = readConfigCache(context)
        YLog.warn("$TAG: getConfig provider unavailable, use local cache (enabled=${cached.enabled}, selected=${cached.selected.size})")
        return cached
    }

    fun putSent(context: Context, day: String, ids: Set<String>): Boolean {
        writeSentCache(context, SentState(day, ids))
        return runCatching {
            wakeModuleApp(context)
            val bundle = Bundle().apply {
                putString(SparkBridgeProvider.KEY_DAY, day)
                putStringArrayList(SparkBridgeProvider.KEY_IDS, ArrayList(ids))
            }
            context.contentResolver
                .call(SparkBridgeProvider.URI, SparkBridgeProvider.METHOD_PUT_SENT, null, bundle)
                ?.getBoolean(SparkBridgeProvider.KEY_OK) == true
        }.getOrElse { false }
    }
}
