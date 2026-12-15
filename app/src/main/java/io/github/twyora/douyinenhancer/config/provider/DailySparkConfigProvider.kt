package io.github.twyora.douyinenhancer.config.provider

import io.github.twyora.douyinenhancer.config.kvstorage.IKVStorage

class DailySparkConfigProvider(kvConfig: IKVStorage) : AbsConfigProvider(kvConfig) {
    val enabled = configItem(KEY_ENABLED, false)
    val message = configItem(KEY_MESSAGE, DEFAULT_MESSAGE)
    val selectedIds = configItem(KEY_SELECTED_IDS, emptySet<String>())
    val lastSentDay = configItem(KEY_LAST_SENT_DAY, "")
    val sentIds = configItem(KEY_SENT_IDS, emptySet<String>())
    val contacts = configItem(KEY_CONTACTS, "")
    val contactsAt = configItem(KEY_CONTACTS_AT, 0L)

    companion object {
        const val KEY_ENABLED = "daily_spark_enabled"
        const val KEY_MESSAGE = "daily_spark_message"
        const val KEY_SELECTED_IDS = "daily_spark_selected_ids"
        const val KEY_LAST_SENT_DAY = "daily_spark_last_sent_day"
        const val KEY_SENT_IDS = "daily_spark_sent_ids"
        const val KEY_CONTACTS = "daily_spark_contacts"
        const val KEY_CONTACTS_AT = "daily_spark_contacts_at"
        const val DEFAULT_MESSAGE = "续火花～"
    }
}
