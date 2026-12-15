package io.github.twyora.douyinenhancer.ui.content.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.twyora.douyinenhancer.bridge.SparkBridgeProvider
import io.github.twyora.douyinenhancer.config.ConfigManager
import io.github.twyora.douyinenhancer.ui.components.PreferenceCategory
import io.github.twyora.douyinenhancer.ui.components.SwitchPreferenceItem
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 每日续火花设置：开关、固定文案、好友多选。
 * 好友列表由 hook 在打开抖音后写入 ConfigManager.dailySpark.contacts（跨进程）。
 * 这里在每次进入页面 / 页面 resume 时主动重读一次，避免跨进程写入不触发本进程 Flow。
 */
@Composable
fun DailySparkSection(modifier: Modifier = Modifier) {
    val cfg = ConfigManager.dailySpark
    val enabled by cfg.enabled.observe().collectAsStateWithLifecycle(initialValue = false)
    val message by cfg.message.observe().collectAsStateWithLifecycle(initialValue = cfg.message.value)
    val selectedIds by cfg.selectedIds.observe().collectAsStateWithLifecycle(initialValue = cfg.selectedIds.value)

    val appContext = LocalContext.current.applicationContext
    val bridgePrefs = remember {
        appContext.getSharedPreferences(SparkBridgeProvider.PREFS_NAME, android.content.Context.MODE_PRIVATE)
    }
    var contactsJson by remember { mutableStateOf(bridgePrefs.getString(SparkBridgeProvider.KEY_CONTACTS, "").orEmpty()) }
    var contactsAt by remember { mutableStateOf(bridgePrefs.getLong(SparkBridgeProvider.KEY_CONTACTS_AT, 0L)) }
    var sentDay by remember { mutableStateOf(bridgePrefs.getString(SparkBridgeProvider.KEY_SENT_DAY, "").orEmpty()) }
    var sentIds by remember { mutableStateOf(bridgePrefs.getStringSet(SparkBridgeProvider.KEY_SENT_IDS, emptySet()).orEmpty()) }
    var refreshTick by remember { mutableStateOf(0) }

    fun reloadContacts() {
        contactsJson = bridgePrefs.getString(SparkBridgeProvider.KEY_CONTACTS, "").orEmpty()
        contactsAt = bridgePrefs.getLong(SparkBridgeProvider.KEY_CONTACTS_AT, 0L)
        sentDay = bridgePrefs.getString(SparkBridgeProvider.KEY_SENT_DAY, "").orEmpty()
        sentIds = bridgePrefs.getStringSet(SparkBridgeProvider.KEY_SENT_IDS, emptySet()).orEmpty()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) reloadContacts()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val contacts = remember(contactsJson, refreshTick) {
        val rows = mutableListOf<Pair<String, String>>()
        runCatching {
            val arr = JSONArray(contactsJson)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("conversationId")
                if (id.isBlank()) continue
                val name = obj.optString("remarkName").ifBlank { obj.optString("name") }.ifBlank { id.takeLast(8) }
                rows += id to name
            }
        }
        rows.toList()
    }

    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        PreferenceCategory("每日续火花")

        SwitchPreferenceItem(
            title = "打开抖音时自动续火花",
            summary = "每次打开抖音给选中的好友各发一条，每个好友每天最多一次",
            checked = enabled
        ) {
            cfg.enabled.value = it
        }

        Text(
            text = "发送内容（所有选中好友同一句）：",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 12.dp)
        )
        var draftMessage by remember(message) { mutableStateOf(message) }
        OutlinedTextField(
            value = draftMessage,
            onValueChange = { draftMessage = it },
            singleLine = true,
            label = { Text("续火花文案") },
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
        )
        Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
            TextButton(onClick = {
                cfg.message.value = draftMessage.ifBlank { "续火花～" }
                reloadContacts()
            }) {
                Text("保存文案")
            }
            TextButton(onClick = {
                reloadContacts()
                refreshTick++
            }) {
                Text("刷新好友列表")
            }
        }

        val syncedAt = if (contactsAt > 0) {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(contactsAt))
        } else {
            "尚未同步"
        }
        Text(
            text = when {
                contacts.isEmpty() -> "还没有会话列表（$syncedAt）：先打开一次抖音，回来点「刷新好友列表」。"
                else -> "选择要每天发送的好友（已选 ${selectedIds.size} 人 · 同步于 $syncedAt）："
            },
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 12.dp)
        )

        if (contacts.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                contacts.forEach { (id, name) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                    ) {
                        Checkbox(
                            checked = id in selectedIds,
                            onCheckedChange = { checked ->
                                val next = if (checked) selectedIds + id else selectedIds - id
                                cfg.selectedIds.value = next
                            }
                        )
                        Text(
                            text = buildString {
                                append(name)
                                if (sentDay.isNotBlank() && id in sentIds) append("  · 今日已发")
                            },
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }
    }
}
