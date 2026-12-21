package com.joeblau.flashpaper.feature.camera

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheetProperties
import com.joeblau.flashpaper.core.design.FlashpaperModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.editor.CameraSensorControlState
import com.joeblau.flashpaper.core.editor.sensorIcon
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.sensors.SensorSettingsMetadata
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupSensorsSheet(
    groups: List<FlashGroup>,
    sensors: List<CameraSensorControlState>,
    onToggle: (SensorSetting, FlashGroup) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = groups.firstOrNull { it.id == selectedId }
    LaunchedEffect(selected) {
        if (selected == null) selectedId = null
    }
    val listState = rememberLazyListState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val close: () -> Unit = {
        scope.launch {
            sheetState.hide()
            if (!sheetState.isVisible) onDismiss()
        }
    }
    FlashpaperModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
        containerColor = FlashpaperColors.SurfaceDark,
        contentColor = Color.White,
    ) {
        BackHandler { if (selected != null) selectedId = null else close() }
        AnimatedContent(
            targetState = selected,
            contentKey = { it?.id },
            transitionSpec = {
                val direction = if (targetState == null) SlideDirection.End else SlideDirection.Start
                slideIntoContainer(direction) togetherWith slideOutOfContainer(direction)
            },
            label = "Sensor groups",
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.55f),
        ) { group ->
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (group != null) {
                        IconButton(onClick = { selectedId = null }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                        }
                    }
                    Text(
                        text = group?.name ?: "Sensors",
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp).semantics { heading() },
                    )
                    IconButton(onClick = close) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }
                if (group != null) {
                    LazyColumn {
                        items(sensors, key = { it.setting }) { sensor ->
                            SensorSwitch(sensor, group) { onToggle(sensor.setting, group) }
                        }
                    }
                } else if (groups.isEmpty()) {
                    Text(
                        text = "Create or join a group to choose which sensors to share.",
                        color = Color.White.copy(alpha = 0.7f),
                        modifier = Modifier.padding(20.dp),
                    )
                } else {
                    LazyColumn(state = listState) {
                        items(groups, key = { it.id }) { target ->
                            SensorGroupRow(target, sensors) { selectedId = target.id }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SensorGroupRow(
    group: FlashGroup,
    sensors: List<CameraSensorControlState>,
    onClick: () -> Unit,
) {
    val active = sensors.filter { it.isOnFor(group) }
    val summary = active.joinToString(", ") { SensorSettingsMetadata.settingsRowTitle(it.setting) }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { stateDescription = summary.ifEmpty { "All off" } }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(group.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        sensors.forEach { sensor ->
            Icon(
                imageVector = sensor.setting.sensorIcon(active = true),
                contentDescription = null,
                tint = if (sensor in active) Color(sensor.activeColorArgb) else Color.White.copy(alpha = 0.3f),
                modifier = Modifier.size(22.dp),
            )
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = Color.Gray)
    }
}

@Composable
private fun SensorSwitch(
    sensor: CameraSensorControlState,
    group: FlashGroup,
    onToggle: () -> Unit,
) {
    val checked = sensor.isOnFor(group)
    val color = Color(sensor.activeColorArgb)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
            .toggleable(checked, enabled = sensor.isEnabled, role = Role.Switch, onValueChange = { onToggle() })
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(sensor.setting.sensorIcon(active = true), contentDescription = null, tint = color)
        Column(Modifier.weight(1f)) {
            Text(SensorSettingsMetadata.settingsRowTitle(sensor.setting), style = MaterialTheme.typography.bodyLarge)
            if (!sensor.isEnabled) {
                Text(
                    text = "Review access in Menu → Sensors",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.7f),
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = sensor.isEnabled,
            colors = SwitchDefaults.colors(checkedTrackColor = color, checkedThumbColor = Color.Black),
        )
    }
}
