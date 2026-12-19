package com.joeblau.flashpaper

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun DemoInviteWarning(onLogOut: suspend () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val amber = Color(0xFFFFC247)

    BackHandler { /* Logging out is the only way to continue. */ }
    Box(
        modifier = modifier.fillMaxSize().background(FlashpaperColors.BackgroundDark)
            .safeDrawingPadding().verticalScroll(rememberScrollState()).padding(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Icon(Icons.Filled.Warning, contentDescription = null, tint = amber, modifier = Modifier.size(76.dp))
            Text(
                "You’re on a demo account",
                modifier = Modifier.semantics { heading() },
                color = Color.White,
                style = TextStyle(lineBreak = LineBreak.Heading),
                fontWeight = FontWeight.ExtraBold,
                fontSize = 34.sp,
                lineHeight = 39.sp,
                textAlign = TextAlign.Center,
            )
            Text(
                "Demo accounts can’t join groups. Log out and sign in with Google to use this invite.",
                color = Color.White,
                fontSize = 18.sp,
                lineHeight = 26.sp,
                textAlign = TextAlign.Center,
            )
            if (failed) {
                Text("Couldn’t log out. Please try again.", color = amber, textAlign = TextAlign.Center)
            }
            Button(
                onClick = {
                    if (busy) return@Button
                    busy = true
                    failed = false
                    scope.launch {
                        try {
                            onLogOut()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failed = true
                            busy = false
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = amber, contentColor = Color.Black),
            ) {
                Text(if (busy) "Logging Out…" else "Log Out", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
        }
    }
}
