package com.joeblau.flashpaper.feature.menu

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.PkiRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure validation helper enforcing exact case-sensitive parity with
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Security/ResetKeysViewController.swift`:
 * `textField.text == "RESET KEYS"` (no case folding, no whitespace trimming).
 */
object ResetKeysValidator {
    const val CONFIRMATION_KEYWORD: String = Constants.CONFIRM_RESET_KEYS_KEYWORD
    const val PROMPT_BODY: String = "Type \"RESET KEYS\" to reset public and private keys"
    const val SUBTITLE: String = "Reset public and private keys"

    fun isExactMatch(input: String): Boolean = input == CONFIRMATION_KEYWORD
}

/**
 * Immutable UI state for [ResetKeysScreen] and [ResetKeysDialog].
 */
data class ResetKeysUiState(
    val confirmationInput: String = "",
    val isResetting: Boolean = false,
    val resetCompleted: Boolean = false,
    val keyByteCount: Int? = null,
    val errorMessage: String? = null,
) {
    val isConfirmed: Boolean
        get() = ResetKeysValidator.isExactMatch(confirmationInput)

    val canSubmit: Boolean
        get() = isConfirmed && !isResetting
}

/**
 * Controller coordinating typed `"RESET KEYS"` verification, haptic cues
 * (`WARNING` -> `SUCCESS` / `ERROR`, `CANCEL` on dismiss), and [PkiRepository.resetKeys].
 */
class ResetKeysController(
    private val pkiRepository: PkiRepository,
    private val haptics: HapticsEngine? = null,
    private val onBeforeReset: (suspend () -> Unit)? = null,
) {
    private val _uiState = MutableStateFlow(
        ResetKeysUiState(isResetting = pkiRepository.isResettingKeys.value),
    )
    val uiState: StateFlow<ResetKeysUiState> = _uiState.asStateFlow()

    val repositoryIsResetting: StateFlow<Boolean>
        get() = pkiRepository.isResettingKeys

    fun syncExternalResetState(inProgress: Boolean) {
        _uiState.update { current ->
            if (current.isResetting == inProgress) current else current.copy(isResetting = inProgress)
        }
    }

    suspend fun loadKeyInfo() {
        val bytes = runCatching { pkiRepository.keyByteCount() }.getOrNull()
        if (bytes != null && bytes > 0) {
            _uiState.update { it.copy(keyByteCount = bytes) }
        }
    }

    fun onConfirmationInputChanged(input: String) {
        _uiState.update { current ->
            current.copy(
                confirmationInput = input,
                errorMessage = null,
                resetCompleted = if (input.isNotEmpty()) false else current.resetCompleted,
            )
        }
    }

    fun clearInput() {
        _uiState.update { it.copy(confirmationInput = "", errorMessage = null) }
    }

    fun cancel() {
        haptics?.play(HapticCue.CANCEL)
        _uiState.update {
            it.copy(
                confirmationInput = "",
                errorMessage = null,
            )
        }
    }

    /**
     * Validates that [ResetKeysUiState.confirmationInput] matches `"RESET KEYS"` verbatim,
     * emits [HapticCue.WARNING], executes [onBeforeReset] + [PkiRepository.resetKeys],
     * and follows up with [HapticCue.SUCCESS] or [HapticCue.ERROR].
     */
    suspend fun confirmReset(): Result<Unit> {
        val snapshot = _uiState.value
        if (snapshot.isResetting || pkiRepository.isResettingKeys.value) {
            return Result.failure(IllegalStateException("Key reset already in progress."))
        }
        if (!ResetKeysValidator.isExactMatch(snapshot.confirmationInput)) {
            return Result.failure(
                IllegalArgumentException("Confirmation text must exactly match \"${ResetKeysValidator.CONFIRMATION_KEYWORD}\"."),
            )
        }

        haptics?.play(HapticCue.WARNING)
        _uiState.update {
            it.copy(
                isResetting = true,
                errorMessage = null,
                resetCompleted = false,
            )
        }

        return try {
            val (result, updatedBytes) = withContext(NonCancellable) {
                onBeforeReset?.invoke()
                val resetResult = pkiRepository.resetKeys()
                val byteCount = if (resetResult.isSuccess) {
                    runCatching { pkiRepository.keyByteCount() }.getOrNull()
                } else {
                    null
                }
                resetResult to byteCount
            }
            if (result.isSuccess) {
                haptics?.play(HapticCue.SUCCESS)
                _uiState.update { current ->
                    current.copy(
                        confirmationInput = "",
                        isResetting = false,
                        resetCompleted = true,
                        keyByteCount = updatedBytes?.takeIf { it > 0 } ?: current.keyByteCount,
                        errorMessage = null,
                    )
                }
                Result.success(Unit)
            } else {
                val err = result.exceptionOrNull()
                    ?: IllegalStateException("Couldn’t reset encryption keys. Try again.")
                haptics?.play(HapticCue.ERROR)
                _uiState.update {
                    it.copy(
                        isResetting = false,
                        resetCompleted = false,
                        errorMessage = err.message?.takeIf { msg -> msg.isNotBlank() }
                            ?: "Couldn’t reset encryption keys. Try again.",
                    )
                }
                Result.failure(err)
            }
        } catch (e: CancellationException) {
            _uiState.update { it.copy(isResetting = false) }
            throw e
        } catch (t: Throwable) {
            haptics?.play(HapticCue.ERROR)
            _uiState.update {
                it.copy(
                    isResetting = false,
                    resetCompleted = false,
                    errorMessage = t.message?.takeIf { msg -> msg.isNotBlank() }
                        ?: "Couldn’t reset encryption keys. Try again.",
                )
            }
            Result.failure(t)
        }
    }
}

/**
 * Stateful destination entrypoint for Reset Keys wired to [ResetKeysController].
 */
@Composable
fun ResetKeysScreen(
    controller: ResetKeysController,
    onNavigateBack: () -> Unit,
    onResetSuccess: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val uiState by controller.uiState.collectAsStateWithLifecycle()
    val repoResetting by controller.repositoryIsResetting.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    LaunchedEffect(controller) {
        controller.loadKeyInfo()
    }
    LaunchedEffect(repoResetting) {
        if (repoResetting) {
            controller.syncExternalResetState(true)
        }
    }

    ResetKeysScreen(
        uiState = uiState.copy(isResetting = uiState.isResetting || repoResetting),
        onConfirmationInputChanged = controller::onConfirmationInputChanged,
        onClearInput = controller::clearInput,
        onConfirmReset = {
            scope.launch {
                val result = controller.confirmReset()
                if (result.isSuccess) {
                    onResetSuccess()
                }
            }
        },
        onCancel = {
            controller.cancel()
            onNavigateBack()
        },
        modifier = modifier,
    )
}

/**
 * Full-screen destructive Reset Keys security flow mirroring
 * `ResetKeysViewController.swift` with exact `"RESET KEYS"` typed verification.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResetKeysScreen(
    uiState: ResetKeysUiState,
    onConfirmationInputChanged: (String) -> Unit,
    onClearInput: () -> Unit,
    onConfirmReset: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(enabled = uiState.isResetting) {
        // Destructive key reset is in flight; prevent dismissing the screen mid-operation.
    }
    Scaffold(
        modifier = modifier,
        containerColor = FlashpaperColors.BackgroundDark,
        topBar = {
            TopAppBar(
                title = { Text("Reset Keys", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(
                        onClick = onCancel,
                        enabled = !uiState.isResetting,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = FlashpaperColors.BackgroundDark,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                ),
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(FlashpaperColors.RecordCrimson.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Security,
                    contentDescription = null,
                    tint = FlashpaperColors.RecordCrimson,
                    modifier = Modifier.size(36.dp),
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Reset Keys",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = ResetKeysValidator.PROMPT_BODY,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White.copy(alpha = 0.90f),
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "Resetting generates a new end-to-end encryption keypair on this device and publishes your new public key. Unopened taps encrypted for your previous key cannot be decrypted.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }

            if (uiState.keyByteCount != null && uiState.keyByteCount > 0) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = FlashpaperColors.SurfaceDark,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Key representation contains ${uiState.keyByteCount} bytes.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            OutlinedTextField(
                value = uiState.confirmationInput,
                onValueChange = onConfirmationInputChanged,
                enabled = !uiState.isResetting,
                singleLine = true,
                label = { Text("Confirmation") },
                placeholder = { Text(ResetKeysValidator.CONFIRMATION_KEYWORD) },
                trailingIcon = {
                    if (uiState.confirmationInput.isNotEmpty() && !uiState.isResetting) {
                        IconButton(onClick = onClearInput) {
                            Icon(
                                imageVector = Icons.Rounded.Clear,
                                contentDescription = "Clear",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        if (uiState.canSubmit) onConfirmReset()
                    },
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = if (uiState.isConfirmed) {
                        FlashpaperColors.RecordCrimson
                    } else {
                        FlashpaperColors.SelectionBlue
                    },
                    unfocusedBorderColor = Color.White.copy(alpha = 0.24f),
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    cursorColor = FlashpaperColors.RecordCrimson,
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = ResetKeysValidator.CONFIRMATION_KEYWORD
                    },
            )

            if (uiState.errorMessage != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = FlashpaperColors.RecordCrimson.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = FlashpaperColors.RecordCrimson,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = uiState.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White,
                        )
                    }
                }
            }

            if (uiState.resetCompleted) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = FlashpaperColors.ExportSuccessGreen.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = FlashpaperColors.ExportSuccessGreen,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = "Public and private encryption keys have been reset.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onConfirmReset,
                    enabled = uiState.canSubmit,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FlashpaperColors.RecordCrimson,
                        contentColor = Color.White,
                        disabledContainerColor = FlashpaperColors.RecordCrimson.copy(alpha = 0.30f),
                        disabledContentColor = Color.White.copy(alpha = 0.45f),
                    ),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(vertical = 14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (uiState.isResetting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Color.White,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("Resetting Keys…", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    } else {
                        Text("Reset", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    }
                }

                OutlinedButton(
                    onClick = onCancel,
                    enabled = !uiState.isResetting,
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(vertical = 14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Cancel", color = Color.White, fontSize = 16.sp)
                }
            }
        }
    }
}

/**
 * Compact modal AlertDialog variant matching `ResetKeysAlertFactory.makeAlert()` directly,
 * usable when presenting Reset Keys inline over [MenuScreen].
 */
@Composable
fun ResetKeysDialog(
    uiState: ResetKeysUiState,
    onConfirmationInputChanged: (String) -> Unit,
    onClearInput: () -> Unit,
    onConfirmReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!uiState.isResetting) onDismiss() },
        containerColor = FlashpaperColors.SurfaceDark,
        titleContentColor = Color.White,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = {
            Text(
                text = "Reset Keys",
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = ResetKeysValidator.PROMPT_BODY,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = uiState.confirmationInput,
                    onValueChange = onConfirmationInputChanged,
                    enabled = !uiState.isResetting,
                    singleLine = true,
                    placeholder = { Text(ResetKeysValidator.CONFIRMATION_KEYWORD) },
                    trailingIcon = {
                        if (uiState.confirmationInput.isNotEmpty() && !uiState.isResetting) {
                            IconButton(onClick = onClearInput) {
                                Icon(
                                    imageVector = Icons.Rounded.Clear,
                                    contentDescription = "Clear",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { if (uiState.canSubmit) onConfirmReset() },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (uiState.errorMessage != null) {
                    Text(
                        text = uiState.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = FlashpaperColors.RecordCrimson,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !uiState.isResetting,
            ) {
                Text("Cancel", color = Color.White)
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirmReset,
                enabled = uiState.canSubmit,
            ) {
                Text(
                    text = if (uiState.isResetting) "Resetting…" else "Reset",
                    color = if (uiState.canSubmit) {
                        FlashpaperColors.RecordCrimson
                    } else {
                        FlashpaperColors.RecordCrimson.copy(alpha = 0.4f)
                    },
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    )
}
