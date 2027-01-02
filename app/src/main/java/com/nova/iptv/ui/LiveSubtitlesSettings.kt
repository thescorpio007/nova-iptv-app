package com.nova.iptv.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.sp
import com.nova.iptv.player.LiveSubtitles

/**
 * Settings → Player → AI Live Subtitles (experimental, cloud engine only for now — a fully
 * on-device engine is a planned separate phase, selectable alongside this one once it exists).
 *
 * Translates whatever is currently playing (live TV, films, series) into English subtitles using a
 * free Groq API key, which you get yourself at console.groq.com — the key lives only in this app's
 * own settings storage and is sent only to Groq, never anywhere else.
 */
@Composable
fun LiveSubtitlesSettings(vm: MainViewModel) {
    val storage = vm.appStorage
    var key by remember { mutableStateOf(storage.groqApiKey) }
    var enabledByDefault by remember { mutableStateOf(storage.liveSubtitlesEnabled) }

    SettingsCard("🗨 AI Live Subtitles (experimental)") {
        Text(
            "Translates the channel/film/series you're watching into English subtitles, using your own free Groq " +
                "API key (no card needed — get one at console.groq.com → API Keys). A button on the player lets you " +
                "turn this on or off per session; the switch below only sets whether it starts on by default.",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
        )
        TvTextField(
            value = key,
            onValueChange = { v ->
                key = v
                storage.groqApiKey = v
                LiveSubtitles.apiKey = v
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Groq API key") },
            placeholder = { Text("gsk_...") },
            visualTransformation = PasswordVisualTransformation(),
            trailingIcon = { PasteButton { v -> key = v; storage.groqApiKey = v; LiveSubtitles.apiKey = v } },
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Start subtitles on automatically", fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth().weight(1f))
            Switch(
                checked = enabledByDefault,
                onCheckedChange = { v ->
                    enabledByDefault = v
                    storage.liveSubtitlesEnabled = v
                    LiveSubtitles.enabled = v
                },
            )
        }
        Text(
            "Known limits: always translates to English (not yet configurable), runs a few seconds behind live audio " +
                "(it has to listen to a chunk before it can translate it), and uses your Groq account's free quota " +
                "(generous for normal watching, but not unlimited).",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
        )
    }
}
