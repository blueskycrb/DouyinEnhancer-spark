package io.github.twyora.douyinenhancer.hook.spark

import android.content.Context
import android.os.Bundle
import com.highcapable.yukihookapi.hook.log.YLog
import io.github.twyora.douyinenhancer.bridge.SparkBridgeProvider

/** 抖音进程通过 ContentProvider 把续火花数据写进模块 App，绕过只读的 RemoteKVStorage。 */
internal object SparkBridgeClient {
    private const val TAG = "DailySpark"

    private fun wakeModuleApp(context: Context) {
        runCatching {
            val intent = android.content.Intent(WAKE_ACTION).setPackage(MODULE_PACKAGE)
            intent.addFlags(android.content.Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            context.sendBroadcast(intent)
            Thread.sleep(800)
        }.onFailure { YLog.warn("$TAG: wake module app failed: ${it.message}") }
    }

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

    fun getSent(context: Context): SentState = runCatching {
        wakeModuleApp(context)
        val result = context.contentResolver
            .call(SparkBridgeProvider.URI, SparkBridgeProvider.METHOD_GET_SENT, null, null)
        SentState(
            result?.getString(SparkBridgeProvider.KEY_DAY).orEmpty(),
            result?.getStringArrayList(SparkBridgeProvider.KEY_IDS)?.toSet().orEmpty(),
        )
    }.getOrElse {
        YLog.warn("$TAG: getSent failed: ${it.message}")
        SentState("", emptySet())
    }

    data class SparkConfig(val enabled: Boolean, val message: String, val selected: Set<String>)

    fun getConfig(context: Context): SparkConfig = runCatching {
        wakeModuleApp(context)
        val result = context.contentResolver
            .call(SparkBridgeProvider.URI, SparkBridgeProvider.METHOD_GET_CONFIG, null, null)
        SparkConfig(
            result?.getBoolean(SparkBridgeProvider.KEY_ENABLED) == true,
            result?.getString(SparkBridgeProvider.KEY_MESSAGE).orEmpty().ifBlank { "续火花～" },
            result?.getStringArrayList(SparkBridgeProvider.KEY_SELECTED)?.toSet().orEmpty(),
        )
    }.getOrElse {
        YLog.warn("$TAG: getConfig failed: ${it.message}")
        SparkConfig(false, "续火花～", emptySet())
    }

    fun putSent(context: Context, day: String, ids: Set<String>): Boolean = runCatching {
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
