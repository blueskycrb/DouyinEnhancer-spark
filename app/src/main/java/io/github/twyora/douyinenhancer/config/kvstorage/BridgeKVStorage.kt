package io.github.twyora.douyinenhancer.config.kvstorage

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import io.github.twyora.douyinenhancer.bridge.ConfigBridgeProvider
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * 通过 ConfigBridgeProvider 把配置存进模块 App 的可写 SharedPreferences。
 * 同进程 contentResolver.call 直接命中 provider，跨进程走 Binder；两进程看到同一份数据。
 *
 * 宿主进程冷启动时模块 App 可能已被系统回收，provider 第一次调用会失败。
 * 这里对读结果做内存快照缓存，并在 HookEntry 启动阶段通过 prewarm 唤醒模块 App 重试，
 * 避免一次失败就把所有开关读成默认 false 导致 hook 全部跳过（表现为偶发不生效）。
 */
class BridgeKVStorage(
    override val name: String,
    private val context: Context,
) : IKVStorage {
    private val keyFlows = mutableMapOf<String, MutableStateFlow<Any?>>()

    internal fun refreshFromProvider(): Boolean {
        val remote = fetchFromProvider() ?: return false
        snapshotCache[name] = remote
        return true
    }

    private fun fetchFromProvider(): Map<String, Any>? {
        val bytes = try {
            val result = context.contentResolver.call(
                ConfigBridgeProvider.URI,
                ConfigBridgeProvider.METHOD_GET,
                name,
                null,
            ) ?: return null
            if (!result.getBoolean(ConfigBridgeProvider.KEY_OK, false)) return null
            result.getByteArray(ConfigBridgeProvider.KEY_DATA) ?: ByteArray(0)
        } catch (t: Throwable) {
            Log.w(TAG, "read failed for $name: ${t.message}")
            return null
        }
        return try {
            if (bytes.isEmpty()) emptyMap() else bytes.decodeAsKVMap()
        } catch (t: Throwable) {
            Log.w(TAG, "decode failed for $name: ${t.message}")
            emptyMap()
        }
    }

    private fun loadAll(): Map<String, Any> {
        val remote = fetchFromProvider()
        if (remote != null) {
            snapshotCache[name] = remote
            return remote
        }
        val cached = snapshotCache[name]
        if (cached != null) {
            Log.w(TAG, "provider unavailable for $name, use cached snapshot (${cached.size} keys)")
            return cached
        }
        Log.w(TAG, "provider unavailable for $name and no cached snapshot")
        return emptyMap()
    }

    private fun saveAll(map: Map<String, Any>): Boolean {
        val bytes = buildMap {
            map.forEach { (k, v) -> put(k, v) }
        }.let { KVStorageProto.KvMap.newBuilder().apply {
            it.forEach { (key, value) -> putEntries(key, value.toKvEntry()) }
        }.build().toByteArray() }
        var lastError: Throwable? = null
        for (attempt in 0 until SAVE_ATTEMPTS) {
            val ok = try {
                val result = context.contentResolver.call(
                    ConfigBridgeProvider.URI,
                    ConfigBridgeProvider.METHOD_PUT,
                    name,
                    Bundle().apply { putByteArray(ConfigBridgeProvider.KEY_DATA, bytes) },
                )
                result?.getBoolean(ConfigBridgeProvider.KEY_OK, false) == true
            } catch (t: Throwable) {
                lastError = t
                false
            }
            if (ok) {
                snapshotCache[name] = map
                return true
            }
            if (attempt + 1 < SAVE_ATTEMPTS) {
                wakeModuleApp(context.applicationContext ?: context)
                try {
                    Thread.sleep(SAVE_RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        Log.w(TAG, "save failed for $name: ${lastError?.message}")
        return false
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> get(key: String, defValue: T): T = (loadAll()[key] as? T) ?: defValue

    override fun getAll(): Map<String, Any> = loadAll()

    override fun <T : Any> put(key: String, value: T) {
        val map = loadAll().toMutableMap()
        map[key] = value
        if (saveAll(map)) {
            flowFor(key).tryEmit(value)
        }
    }

    override fun putAll(values: Map<String, Any>) {
        val map = loadAll().toMutableMap()
        map.putAll(values)
        if (saveAll(map)) {
            values.forEach { (k, v) -> flowFor(k).tryEmit(v) }
        }
    }

    override fun clear() {
        val ok = try {
            val result = context.contentResolver.call(
                ConfigBridgeProvider.URI,
                ConfigBridgeProvider.METHOD_CLEAR,
                name,
                null,
            )
            result?.getBoolean(ConfigBridgeProvider.KEY_OK, false) == true
        } catch (t: Throwable) {
            Log.w(TAG, "clear failed for $name: ${t.message}")
            false
        }
        if (ok) {
            snapshotCache[name] = emptyMap()
            keyFlows.values.forEach { it.tryEmit(null) }
        }
    }

    private fun flowFor(key: String) = keyFlows.getOrPut(key) { MutableStateFlow(null) }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> observe(key: String, defValue: T): Flow<T> = flow {
        emit(get(key, defValue))
        emitAll(flowFor(key).drop(1).map { (it as? T) ?: defValue })
    }

    override fun close() {
        keyFlows.clear()
    }

    companion object : IKVStorage.IKVFactory {
        private const val TAG = "DyEnhConfigBridge"
        private const val MODULE_PACKAGE = "io.github.twyora.douyinenhancer"
        private const val WAKE_ACTION = "io.github.twyora.douyinenhancer.spark.WAKE"
        private const val PREWARM_ATTEMPTS = 15
        private const val PREWARM_INTERVAL_MS = 200L
        private const val SAVE_ATTEMPTS = 3
        private const val SAVE_RETRY_DELAY_MS = 200L

        private val snapshotCache = ConcurrentHashMap<String, Map<String, Any>>()

        @Volatile
        private var prewarmed = false

        private fun wakeModuleApp(context: Context) {
            try {
                val intent = Intent(WAKE_ACTION).setPackage(MODULE_PACKAGE)
                intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                context.sendBroadcast(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "wake module app failed: ${t.message}")
            }
        }

        fun prewarm(context: Context, names: Collection<String>): Boolean {
            if (prewarmed) return true
            if (names.isEmpty()) return true
            val app = context.applicationContext ?: context
            fun refreshAll(): Boolean {
                var allOk = true
                for (name in names) {
                    val ok = try {
                        BridgeKVStorage(name, app).refreshFromProvider()
                    } catch (t: Throwable) {
                        Log.w(TAG, "refresh failed for $name: ${t.message}")
                        false
                    }
                    if (!ok) allOk = false
                }
                return allOk
            }
            if (refreshAll()) {
                prewarmed = true
                Log.i(TAG, "config bridge ready on first attempt")
                return true
            }
            for (attempt in 1..PREWARM_ATTEMPTS) {
                wakeModuleApp(app)
                try {
                    Thread.sleep(PREWARM_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                if (refreshAll()) {
                    prewarmed = true
                    Log.i(TAG, "config bridge ready after $attempt wake attempts")
                    return true
                }
            }
            Log.w(TAG, "config bridge unavailable after $PREWARM_ATTEMPTS attempts")
            return false
        }

        override fun open(context: Context, name: String): IKVStorage = BridgeKVStorage(name, context.applicationContext)
        override fun open(path: String, name: String): IKVStorage = throw IllegalStateException(
            "BridgeKVStorage requires a Context to access the config provider"
        )
    }
}

private fun Any.toKvEntry(): KVStorageProto.KvValue {
    val builder = KVStorageProto.KvValue.newBuilder()
    when (this) {
        is Int -> builder.intV = this
        is Long -> builder.longV = this
        is Boolean -> builder.boolV = this
        is Float -> builder.floatV = this
        is Double -> builder.doubleV = this
        is String -> builder.stringV = this
        is Set<*> -> {
            val setBuilder = KVStorageProto.StringSet.newBuilder()
            this.forEach { setBuilder.addItems(it.toString()) }
            builder.setV = setBuilder.build()
        }
        else -> throw IllegalArgumentException("unsupported type: ${this::class.qualifiedName}")
    }
    return builder.build()
}
