package com.joeblau.flashpaper.feature.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import com.joeblau.flashpaper.core.model.AuthRepository
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.launch
import com.joeblau.flashpaper.core.design.R as DesignR

/**
 * Recovery sign-in screen displayed when an already-onboarded user signs out or loses session,
 * mirroring `apple/Flashpaper/Types/Root/LoggedOut/LoggedOutViewController.swift` 1:1.
 *
 * - Displays cloud-off icon, Google Account explanation copy, and `"Continue with Google"` CTA.
 * - Plays exact Apple haptics (`TAP` on press, `SUCCESS` on sign-in, `ERROR` on failure).
 * - Sanitizes all errors through [SignInRetryPolicy] with single 0..5s transient retry support.
 */
@Composable
fun LoggedOutScreen(
    authRepository: AuthRepository,
    haptics: HapticsEngine,
    modifier: Modifier = Modifier,
    requestGoogleSignIn: (suspend () -> Result<FlashUser>)? = null,
    onSignedIn: (FlashUser) -> Unit = {},
    enableDemoSignInFallback: Boolean = true,
    followSystemTheme: Boolean = false,
) {
    FlashpaperTheme(followSystemTheme = followSystemTheme) {
        val scope = rememberCoroutineScope()
        var isLoading by remember { mutableStateOf(false) }
        var errorMessage by remember { mutableStateOf<String?>(null) }

        fun runSignIn(action: suspend () -> Result<FlashUser>) {
            if (isLoading) return
            haptics.play(HapticCue.TAP)
            isLoading = true
            errorMessage = null
            scope.launch {
                val result = SignInRetryPolicy.executeWithSingleRetry {
                    runCatching { action() }.getOrElse { Result.failure(it) }
                }
                isLoading = false
                result.fold(
                    onSuccess = { user ->
                        haptics.play(HapticCue.SUCCESS)
                        onSignedIn(user)
                    },
                    onFailure = { error ->
                        haptics.play(HapticCue.ERROR)
                        errorMessage = SignInRetryPolicy.sanitizeErrorMessage(error)
                    },
                )
            }
        }

        Box(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .safeDrawingPadding()
                .padding(horizontal = 32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier.size(72.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(56.dp),
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = stringResource(DesignR.string.title_logged_out),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() },
                )

                Spacer(modifier = Modifier.height(12.dp))

                val statusText = errorMessage
                    ?: stringResource(DesignR.string.body_google_account_use)
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (errorMessage != null) {
                        FlashpaperColors.RecordCrimson
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.Center,
                )

                Spacer(modifier = Modifier.height(28.dp))

                Button(
                    onClick = {
                        runSignIn {
                            if (requestGoogleSignIn != null) {
                                requestGoogleSignIn.invoke()
                            } else {
                                authRepository.signInDemoOffline()
                            }
                        }
                    },
                    enabled = !isLoading,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FlashpaperColors.SelectionBlue,
                        contentColor = Color.White,
                        disabledContainerColor = FlashpaperColors.SelectionBlue.copy(alpha = 0.6f),
                        disabledContentColor = Color.White,
                    ),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(22.dp),
                        )
                    } else {
                        Text(
                            text = stringResource(DesignR.string.onboarding_continue),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                if (enableDemoSignInFallback && requestGoogleSignIn != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(
                        onClick = { runSignIn { authRepository.signInDemoOffline() } },
                        enabled = !isLoading,
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(
                            text = "Continue in Demo Mode",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
