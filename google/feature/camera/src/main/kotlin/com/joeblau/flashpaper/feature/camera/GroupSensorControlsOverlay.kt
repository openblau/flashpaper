package com.joeblau.flashpaper.feature.camera

import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.editor.CameraEditorToolOrdering
import com.joeblau.flashpaper.core.editor.CameraFloatingControls
import com.joeblau.flashpaper.core.editor.CameraSensorControlState
import com.joeblau.flashpaper.core.editor.sensorIcon
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.SensorSetting

@Composable
fun GroupSensorControlsOverlay(
    editState: CameraEditState,
    motionControl: CameraSensorControlState,
    weatherControl: CameraSensorControlState,
    locationControl: CameraSensorControlState,
    onToggleSensorGroup: (SensorSetting, FlashGroup) -> Unit,
    onOpenTool: (CameraEditorTool) -> Unit,
    onFlipCamera: () -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    musicLabel: String = CameraEditorToolOrdering.DEFAULT_MUSIC_LABEL,
) {
    if (editState.isEditing) return
    var showSensors by rememberSaveable { mutableStateOf(false) }
    CameraFloatingControls(
        editState = editState,
        onOpenSensors = { showSensors = true },
        onOpenTool = onOpenTool,
        onFlipCamera = onFlipCamera,
        modifier = modifier,
        haptics = haptics,
        musicLabel = musicLabel,
    )
    if (showSensors) {
        GroupSensorsSheet(
            groups = motionControl.groups,
            sensors = listOf(motionControl, weatherControl, locationControl),
            onToggle = onToggleSensorGroup,
            onDismiss = { showSensors = false },
        )
    }
}

/**
 * Explicit first-time sharing consent dialog for Motion, Weather, and Location sensors,
 * matching Apple's `SensorSharingPrompt` copy 1:1.
 */
@Composable
fun SensorConsentDialog(
    consent: PendingSensorConsent?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (consent == null) return
    val accentColor = Color(CameraEditorToolOrdering.sensorActiveColorArgb(consent.setting))

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = FlashpaperColors.SurfaceDark,
        titleContentColor = Color.White,
        textContentColor = Color.White.copy(alpha = 0.82f),
        icon = {
            Icon(
                imageVector = consent.setting.sensorIcon(active = true),
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(28.dp),
            )
        },
        title = {
            Text(
                text = consent.prompt.title,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Text(
                text = consent.prompt.formattedMessage(consent.access),
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = consent.prompt.actionLabel,
                    color = accentColor,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = consent.prompt.cancelLabel,
                    color = Color.White.copy(alpha = 0.72f),
                )
            }
        },
    )
}
