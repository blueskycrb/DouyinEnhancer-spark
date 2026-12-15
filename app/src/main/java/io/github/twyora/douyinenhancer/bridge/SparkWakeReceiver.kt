package io.github.twyora.douyinenhancer.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 空广播接收器：仅用于把模块 App 进程拉起，好让 SparkBridgeProvider 可用。 */
class SparkWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) = Unit
}
