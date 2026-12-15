package io.github.twyora.douyinenhancer.ui.content.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.twyora.douyinenhancer.config.ConfigManager
import io.github.twyora.douyinenhancer.ui.components.PreferenceCategory
import io.github.twyora.douyinenhancer.ui.components.SwitchPreferenceItem

@Composable
fun AutoPlayNextSection(modifier: Modifier = Modifier) {
    val cfg = ConfigManager.feed
    val enabled by cfg.autoPlayNext.observe().collectAsStateWithLifecycle(initialValue = cfg.autoPlayNext.value)

    Column(modifier = modifier.fillMaxWidth()) {
        PreferenceCategory(title = "自动播放下一个")
        SwitchPreferenceItem(
            title = "播完自动滑到下一个视频",
            summary = "视频播放到结尾后自动切换到下一个，不再原地循环播放",
            checked = enabled
        ) { on ->
            cfg.autoPlayNext.value = on
        }
    }
}
