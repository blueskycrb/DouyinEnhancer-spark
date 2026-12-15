package io.github.twyora.douyinenhancer.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/**
 * 跨进程桥：抖音进程里的 hook 通过 ContentProvider 把会话列表、发送记录写进模块 App 自己的存储。
 * YukiHook 的 RemoteKVStorage 在宿主进程只读，因此必须走这条路。
 */
class SparkBridgeProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return Bundle().apply { putBoolean(KEY_OK, false) }
        return when (method) {
            METHOD_PUT -> {
                val json = extras?.getString(KEY_JSON).orEmpty()
                val at = extras?.getLong(KEY_AT) ?: System.currentTimeMillis()
                prefs(ctx).edit()
                    .putString(KEY_CONTACTS, json)
                    .putLong(KEY_CONTACTS_AT, at)
                    .apply()
                Bundle().apply { putBoolean(KEY_OK, true) }
            }

            METHOD_GET -> Bundle().apply {
                putBoolean(KEY_OK, true)
                putString(KEY_JSON, prefs(ctx).getString(KEY_CONTACTS, "").orEmpty())
                putLong(KEY_AT, prefs(ctx).getLong(KEY_CONTACTS_AT, 0L))
            }

            METHOD_PUT_SENT -> {
                val day = extras?.getString(KEY_DAY).orEmpty()
                val ids = extras?.getStringArrayList(KEY_IDS).orEmpty()
                prefs(ctx).edit()
                    .putString(KEY_SENT_DAY, day)
                    .putStringSet(KEY_SENT_IDS, ids.toSet())
                    .apply()
                Bundle().apply { putBoolean(KEY_OK, true) }
            }

            METHOD_GET_SENT -> {
                val p = prefs(ctx)
                Bundle().apply {
                    putBoolean(KEY_OK, true)
                    putString(KEY_DAY, p.getString(KEY_SENT_DAY, "").orEmpty())
                    putStringArrayList(KEY_IDS, ArrayList(p.getStringSet(KEY_SENT_IDS, emptySet()).orEmpty()))
                }
            }

            METHOD_PUT_CONFIG -> {
                val p = prefs(ctx)
                p.edit()
                    .putBoolean(KEY_ENABLED, extras?.getBoolean(KEY_ENABLED) == true)
                    .putString(KEY_MESSAGE, extras?.getString(KEY_MESSAGE).orEmpty())
                    .putStringSet(KEY_SELECTED, extras?.getStringArrayList(KEY_SELECTED)?.toSet().orEmpty())
                    .apply()
                Bundle().apply { putBoolean(KEY_OK, true) }
            }

            METHOD_GET_CONFIG -> {
                val p = prefs(ctx)
                Bundle().apply {
                    putBoolean(KEY_OK, true)
                    putBoolean(KEY_ENABLED, p.getBoolean(KEY_ENABLED, false))
                    putString(KEY_MESSAGE, p.getString(KEY_MESSAGE, "续火花～").orEmpty())
                    putStringArrayList(KEY_SELECTED, ArrayList(p.getStringSet(KEY_SELECTED, emptySet()).orEmpty()))
                }
            }

            else -> Bundle().apply { putBoolean(KEY_OK, false) }
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "io.github.twyora.douyinenhancer.spark"
        val URI: Uri = Uri.parse("content://$AUTHORITY")
        const val PREFS_NAME = "daily_spark_bridge"

        const val METHOD_PUT = "putContacts"
        const val METHOD_GET = "getContacts"
        const val METHOD_PUT_SENT = "putSent"
        const val METHOD_GET_SENT = "getSent"
        const val METHOD_PUT_CONFIG = "putConfig"
        const val METHOD_GET_CONFIG = "getConfig"

        const val KEY_OK = "ok"
        const val KEY_JSON = "json"
        const val KEY_AT = "at"
        const val KEY_DAY = "day"
        const val KEY_IDS = "ids"
        const val KEY_ENABLED = "enabled"
        const val KEY_MESSAGE = "message"
        const val KEY_SELECTED = "selected"

        const val KEY_CONTACTS = "contacts"
        const val KEY_CONTACTS_AT = "contactsAt"
        const val KEY_SENT_DAY = "sentDay"
        const val KEY_SENT_IDS = "sentIds"
    }
}
