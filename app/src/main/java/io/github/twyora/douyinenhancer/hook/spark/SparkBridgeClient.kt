package io.github.twyora.douyinenhancer.hook.spark

import android.content.Context
import android.os.Bundle
import com.highcapable.yukihookapi.hook.log.YLog
import io.github.twyora.douyinenhancer.bridge.SparkBridgeProvider

/** 抖音进程通过 ContentProvider 把续火花数据写进模块 App，绕过只读的 RemoteKVStorage。 */
internal object SparkBridgeClient {
    private const val TAG = "DailySpark"

    fun putContacts(context: Context, json: String): Boolean = runCatching {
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

    fun getSent(context: Context): SentState = runCatching {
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

    fun putSent(context: Context, day: String, ids: Set<String>): Boolean = runCatching {
        val bundle = Bundle().apply {
            putString(SparkBridgeProvider.KEY_DAY, day)
            putStringArrayList(SparkBridgeProvider.KEY_IDS, ArrayList(ids))
        }
        context.contentResolver
            .call(SparkBridgeProvider.URI, SparkBridgeProvider.METHOD_PUT_SENT, null, bundle)
            ?.getBoolean(SparkBridgeProvider.KEY_OK) == true
    }.getOrElse { false }
}
