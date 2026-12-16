package io.github.twyora.douyinenhancer.config.kvstorage

import android.content.Context
import android.os.Bundle
import io.github.twyora.douyinenhancer.bridge.ConfigBridgeProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * 通过 ConfigBridgeProvider 把配置存进模块 App 的可写 SharedPreferences。
 * 同进程 contentResolver.call 直接命中 provider，跨进程走 Binder；两进程看到同一份数据。
 */
class BridgeKVStorage(
    override val name: String,
    private val context: Context,
) : IKVStorage {
    private val keyFlows = mutableMapOf<String, MutableStateFlow<Any?>>()

    private fun loadAll(): Map<String, Any> {
        val result = context.contentResolver
            .call(ConfigBridgeProvider.URI, ConfigBridgeProvider.METHOD_GET, name, null)
        val bytes = result?.getByteArray(ConfigBridgeProvider.KEY_DATA)
        if (bytes == null || bytes.isEmpty()) return emptyMap()
        return runCatching { bytes.decodeAsKVMap() }.getOrElse { emptyMap() }
    }

    private fun saveAll(map: Map<String, Any>) {
        val bytes = buildMap {
            map.forEach { (k, v) -> put(k, v) }
        }.let { KVStorageProto.KvMap.newBuilder().apply {
            it.forEach { (key, value) -> putEntries(key, value.toKvEntry()) }
        }.build().toByteArray() }
        context.contentResolver.call(
            ConfigBridgeProvider.URI,
            ConfigBridgeProvider.METHOD_PUT,
            name,
            Bundle().apply { putByteArray(ConfigBridgeProvider.KEY_DATA, bytes) },
        )
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> get(key: String, defValue: T): T = (loadAll()[key] as? T) ?: defValue

    override fun getAll(): Map<String, Any> = loadAll()

    override fun <T : Any> put(key: String, value: T) {
        val map = loadAll().toMutableMap()
        map[key] = value
        saveAll(map)
        flowFor(key).tryEmit(value)
    }

    override fun putAll(values: Map<String, Any>) {
        val map = loadAll().toMutableMap()
        map.putAll(values)
        saveAll(map)
        values.forEach { (k, v) -> flowFor(k).tryEmit(v) }
    }

    override fun clear() {
        context.contentResolver.call(ConfigBridgeProvider.URI, ConfigBridgeProvider.METHOD_CLEAR, name, null)
        keyFlows.values.forEach { it.tryEmit(null) }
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
