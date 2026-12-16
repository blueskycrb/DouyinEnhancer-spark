package io.github.twyora.douyinenhancer.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.util.Base64

/**
 * 通用配置跨进程桥。
 *
 * YukiHookAPI 的 RemoteKVStorage(preferences) 在本环境里写入不落盘，
 * 导致模块所有配置重启即丢失。这里改成把每个 storage 的 KV 快照
 * (protobuf 字节) 存进模块自己的 SharedPreferences，两个进程都通过
 * 本 ContentProvider 读写，保证持久化与跨进程一致。
 */
class ConfigBridgeProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return Bundle().apply { putBoolean(KEY_OK, false) }
        val storage = arg ?: return Bundle().apply { putBoolean(KEY_OK, false) }
        return when (method) {
            METHOD_PUT -> {
                val data = extras?.getByteArray(KEY_DATA)
                if (data != null) {
                    prefs(ctx).edit().putString(keyOf(storage), Base64.encodeToString(data, Base64.NO_WRAP)).apply()
                }
                Bundle().apply { putBoolean(KEY_OK, data != null) }
            }

            METHOD_GET -> Bundle().apply {
                putBoolean(KEY_OK, true)
                val encoded = prefs(ctx).getString(keyOf(storage), null)
                putByteArray(
                    KEY_DATA,
                    if (encoded.isNullOrEmpty()) ByteArray(0) else Base64.decode(encoded, Base64.NO_WRAP),
                )
            }

            METHOD_CLEAR -> {
                prefs(ctx).edit().remove(keyOf(storage)).apply()
                Bundle().apply { putBoolean(KEY_OK, true) }
            }

            else -> Bundle().apply { putBoolean(KEY_OK, false) }
        }
    }

    private fun keyOf(storage: String) = "kv_$storage"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "io.github.twyora.douyinenhancer.config"
        val URI: Uri = Uri.parse("content://$AUTHORITY")
        const val PREFS_NAME = "config_bridge"

        const val METHOD_PUT = "putStorage"
        const val METHOD_GET = "getStorage"
        const val METHOD_CLEAR = "clearStorage"

        const val KEY_OK = "ok"
        const val KEY_DATA = "data"
    }
}
