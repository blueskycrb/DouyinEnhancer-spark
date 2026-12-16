package io.github.twyora.douyinenhancer.config.kvstorage

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import io.github.twyora.douyinenhancer.bridge.ConfigBridgeProvider
import java.io.File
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
 * 宿主进程冷启动时模块 App 可能已被系统回收 / 被 MIUI 禁止自启动唤醒，provider 调用会失败。
 * 这里做三层兜底：内存快照缓存 -> 宿主应用私有目录磁盘快照 -> 默认值。
 * 磁盘快照会在每次成功读到 provider 时刷新，所以配置改完后只要成功进过一次抖音，
 * 之后模块 App 被系统杀掉也不影响冷启动读取，不会再把开关误读成默认 false 跳过全部 hook。
 */
class BridgeKVStorage(
    override val name: String,
    private val context: Context,
) : IKVStorage {
    private val keyFlows = mutableMapOf<String, MutableStateFlow<Any?>>()

    internal fun refreshFromProvider(): Boolean {
        val remote = fetchFromProvider(force = true) ?: return false
        snapshotCache[name] = remote
        return true
    }

    internal fun seedFromDiskCache(): Boolean {
        val disk = readDiskCache() ?: return false
        snapshotCache[name] = disk
        return true
    }

    private fun cacheFile(): File {
        val app = context.applicationContext ?: context
        return File(File(app.noBackupFilesDir, CACHE_DIR_NAME), "$name.bin")
    }

    private fun writeDiskCache(bytes: ByteArray) {
        try {
            val file = cacheFile()
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "write disk cache failed for $name: ${t.message}")
        }
    }

    private fun readDiskCache(): Map<String, Any>? {
        return try {
            val file = cacheFile()
            if (!file.isFile) return null
            val bytes = file.readBytes()
            if (bytes.isEmpty()) emptyMap() else bytes.decodeAsKVMap()
        } catch (t: Throwable) {
            Log.w(TAG, "read disk cache failed for $name: ${t.message}")
            null
        }
    }

    private fun fetchFromProvider(force: Boolean): Map<String, Any>? {
        val now = System.currentTimeMillis()
        if (!force && now < providerRetryAfterMs) return null
        val bytes = try {
            val result = context.contentResolver.call(
                ConfigBridgeProvider.URI,
                ConfigBridgeProvider.METHOD_GET,
                name,
                null,
            ) ?: run {
                providerRetryAfterMs = now + PROVIDER_RETRY_COOLDOWN_MS
                return null
            }
            if (!result.getBoolean(ConfigBridgeProvider.KEY_OK, false)) {
                providerRetryAfterMs = now + PROVIDER_RETRY_COOLDOWN_MS
                return null
            }
            result.getByteArray(ConfigBridgeProvider.KEY_DATA) ?: ByteArray(0)
        } catch (t: Throwable) {
            providerRetryAfterMs = now + PROVIDER_RETRY_COOLDOWN_MS
            return null
        }
        val map = try {
            if (bytes.isEmpty()) emptyMap() else bytes.decodeAsKVMap()
        } catch (t: Throwable) {
            Log.w(TAG, "decode failed for $name: ${t.message}")
            return null
        }
        providerRetryAfterMs = 0L
        writeDiskCache(bytes)
        return map
    }

    private fun loadAll(): Map<String, Any> {
        val remote = fetchFromProvider(force = false)
        if (remote != null) {
            snapshotCache[name] = remote
            return remote
        }
        val cached = snapshotCache[name]
        if (cached != null) {
            logFallback("provider unavailable for $name, use memory snapshot (${cached.size} keys)")
            return cached
        }
        val disk = readDiskCache()
        if (disk != null) {
            snapshotCache[name] = disk
            logFallback("provider unavailable for $name, use disk snapshot (${disk.size} keys)")
            return disk
        }
        logFallback("provider unavailable for $name and no snapshot")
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
                writeDiskCache(bytes)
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
            runCatching { cacheFile().delete() }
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
        private const val CACHE_DIR_NAME = ".dyenhancer_bridge_cache"
        private const val PREWARM_ATTEMPTS = 6
        private const val PREWARM_INTERVAL_MS = 150L
        private const val PROVIDER_RETRY_COOLDOWN_MS = 10_000L
        private const val FALLBACK_LOG_INTERVAL_MS = 5_000L
        private const val SAVE_ATTEMPTS = 3
        private const val SAVE_RETRY_DELAY_MS = 200L

        private val snapshotCache = ConcurrentHashMap<String, Map<String, Any>>()

        @Volatile
        private var prewarmed = false

        @Volatile
        private var providerRetryAfterMs = 0L

        @Volatile
        private var lastFallbackLogAt = 0L

        private fun logFallback(message: String) {
            val now = System.currentTimeMillis()
            if (now - lastFallbackLogAt >= FALLBACK_LOG_INTERVAL_MS) {
                lastFallbackLogAt = now
                Log.w(TAG, message)
            }
        }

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
            var seeded = 0
            for (name in names) {
                if (BridgeKVStorage(name, app).seedFromDiskCache()) seeded++
            }
            prewarmed = true
            Log.w(TAG, "config bridge unavailable, loaded $seeded/${names.size} storage(s) from disk snapshot")
            return seeded > 0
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
