package com.nova.iptv.ui

import android.widget.Toast
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.focusable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.text.DateFormat
import java.util.Date

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun SettingsCard(title: String, summary: String? = null, content: @Composable () -> Unit) {
    // Folded sections: one line each (▸ name · current choice); OK / click opens it, opening one closes the other.
    val key = title.substringBefore(" (")
    val open = SettingsFold.open == key
    val ctx = LocalContext.current
    val no = SettingsNumbers.number[key]
    val eng = SettingsNumbers.engine[key]
    val newOn = EngineState.newOn ?: com.nova.iptv.download.LiveBuffer.on(ctx).also { EngineState.newOn = it }
    val engineOff = eng != null && (eng == "new") != newOn
    val tag: String? = when {
        eng != null && engineOff -> if (key in SettingsNumbers.mainSwitch) "OFF · values kept" else "follows switch ${if (eng == "new") 5 else 7}"
        eng != null && key in SettingsNumbers.mainSwitch -> "RUNNING"
        key in SettingsNumbers.both -> "BOTH ENGINES"
        else -> null
    }
    // Opening a section closes the one above it, which can push this title off the top of the screen:
    // bring it back into view, so what you just opened is always in front of you.
    val bring = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    var clicked by remember { mutableStateOf(false) }
    LaunchedEffect(open, clicked) {
        if (open && clicked) {
            kotlinx.coroutines.delay(80)
            runCatching { bring.bringIntoView() }
            clicked = false
        }
    }
    Column(
        Modifier
            .bringIntoViewRequester(bring)
            .fillMaxWidth()
            .widthIn(max = 900.dp)
            .alpha(if (engineOff) 0.5f else 1f)
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FocusBox(
            onClick = {
                SettingsFold.open = if (open) null else key
                clicked = !open
                android.util.Log.i("NovaTest", "SETTINGS ${if (open) "closed" else "opened"} $key")
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (open) "▾" else "▸", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp, modifier = Modifier.width(24.dp))
                if (no != null) Text(
                    "$no", color = Color(0xFF04130C), fontWeight = FontWeight.ExtraBold, fontSize = 13.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.padding(end = 10.dp).background(Color(0xFF3DDC97), RoundedCornerShape(50)).widthIn(min = 28.dp).padding(horizontal = 5.dp, vertical = 3.dp),
                )
                // Title first (takes the width left and wraps by itself); the tag and the current choice go on a second
                // line, so a narrow phone never squeezes them into one letter per line.
                Column(Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, fontSize = 16.sp)
                    val showSummary = summary != null && !open && !engineOff
                    if (tag != null || showSummary) androidx.compose.foundation.layout.FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        if (tag != null) Text(
                            tag, fontWeight = FontWeight.ExtraBold, fontSize = 11.sp, maxLines = 1, softWrap = false,
                            color = if (tag == "RUNNING") Color(0xFF04130C) else Color.White,
                            modifier = Modifier
                                .background(if (tag == "RUNNING") Color(0xFF3DDC97) else Color(0xFF55607A), RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                        if (showSummary) Text(
                            summary!!, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                            maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (open) {
            Column(
                Modifier.padding(start = 10.dp, end = 10.dp, bottom = 12.dp).pinGuard(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                content()
            }
        }
    }
}

/** The permanent section numbers (shown on each section), and which streaming engine a section belongs to. */
object SettingsNumbers {
    val number: Map<String, Int> = listOf(
        "Accounts", "Backup & restore", "Hidden items & parental control", "VPN",
        "📼 New engine", "🎬 Films & series save-ahead",
        "📺 Classic engine — Live TV buffer", "Rolling buffer", "Live stream format", "Films & series buffer",
        "🐈 CATWATCH", "Stream watchdog", "Channels that don't work",
        "Player selection", "↗ External players", "🌙 Night mode", "🎧 Bluetooth sound sync",
        "● Recording", "⬛ Hide picture", "Built-in player", "Playback engine",
        "Downloads", "Web browser",
        "Storage", "Drives", "File organisation", "Buffers",
        "Display", "Sorting", "Films & series view", "Live TV view", "🔗 Paired devices & receiving", "Start-up", "Remote control",
        "🔑 Permissions & start-up", "Advanced", "Last problem & playback report", "Reset",
        "Updates",
    ).mapIndexed { i, k -> k to i + 1 }.toMap()
    val engine: Map<String, String> = mapOf(
        "📼 New engine" to "new", "🎬 Films & series save-ahead" to "new",
        "📺 Classic engine — Live TV buffer" to "classic", "Rolling buffer" to "classic",
        "Live stream format" to "classic", "Films & series buffer" to "classic",
    )
    val mainSwitch = setOf("📼 New engine", "📺 Classic engine — Live TV buffer")
    val both = setOf("🐈 CATWATCH", "Stream watchdog", "Channels that don't work")
}

/** Which engine runs (📼 New ON = Classic OFF), shared by every section so all of them change together. */
object EngineState {
    var newOn by mutableStateOf<Boolean?>(null)
}

/** A sub-section heading inside a group (e.g. "📼 NEW ENGINE"). */
@Composable
fun SettingsSubHeader(text: String) {
    Row(Modifier.padding(start = 6.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(3.dp).height(14.dp).background(Color(0xFF3DDC97)))
        Text(
            text, color = Color(0xFF3DDC97), fontWeight = FontWeight.ExtraBold, fontSize = 11.5.sp,
            letterSpacing = 0.5.sp, modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** The main ON / OFF of a streaming engine. One engine always runs: switching one ON turns the other OFF (asked first, 10 s). */
@Composable
fun EngineSwitch(engine: String) {
    val ctx = LocalContext.current
    val newOn = EngineState.newOn ?: com.nova.iptv.download.LiveBuffer.on(ctx)
    val isOn = if (engine == "new") newOn else !newOn
    var ask by remember { mutableStateOf<Boolean?>(null) }
    val name = if (engine == "new") "📼 New engine" else "📺 Classic engine"
    Text("Main switch", fontWeight = FontWeight.Medium)
    ChoiceRow(listOf("on" to "ON", "off" to "OFF"), if (isOn) "on" else "off") { v ->
        val want = v == "on"
        if (want != isOn) ask = want
    }
    Hint(
        if (isOn) "$name runs every live channel and film. The other engine is OFF; its settings are kept."
        else "OFF: all its settings are kept. Switch ON to use it — the other engine then turns OFF."
    )
    ask?.let { want ->
        val targetNew = if (engine == "new") want else !want
        val to = if (targetNew) "📼 New engine" else "📺 Classic engine"
        val from = if (targetNew) "📺 Classic engine" else "📼 New engine"
        var secs by remember { mutableStateOf(10) }
        val apply = {
            com.nova.iptv.download.LiveBuffer.setOn(ctx, targetNew)
            EngineState.newOn = targetNew
            android.util.Log.i("NovaTest", "ENGINE switched: ${if (targetNew) "new" else "classic"} ON")
            ask = null
        }
        LaunchedEffect(want) {
            while (secs > 0) { kotlinx.coroutines.delay(1000); secs-- }
            apply()
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { ask = null },
            title = { Text("Switch to the $to?") },
            text = {
                Text(
                    "The $from turns OFF (its settings are kept). The next channel or film plays with the $to. " +
                        (if (!targetNew) "The New engine's saved live minutes are deleted. " else "") + "Recordings keep going."
                )
            },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { apply() }) { Text("Switch now ($secs)") } },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { ask = null }) { Text("✕ Keep the $from") } },
        )
    }
}

/** Which Settings section is open (Accounts at first). */
object SettingsFold {
    var open by mutableStateOf<String?>("Accounts")
}

@Composable
private fun Hint(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ChoiceRow(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    // Wraps onto a second line on a narrow screen (nothing is cut off).
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { (value, label) -> Chip(label, value == selected, { onSelect(value) }) }
    }
}

// =============================================================================== DISPLAY & START-UP

@Composable
fun DisplaySettings(vm: MainViewModel) {
    val s by vm.settings.collectAsStateWithLifecycle()

    SettingsCard("Display") {
        Text("Clock on screen", fontWeight = FontWeight.Medium)
        ChoiceRow(
            listOf("off" to "Off", "tl" to "Top left", "tr" to "Top right", "bl" to "Bottom left", "br" to "Bottom right"),
            s.clockPosition, vm::setClockPosition,
        )
        Text("📂 Open each section on", fontWeight = FontWeight.Medium)
        Hint("Which group Live TV, Films and Series show when you open them. First group = the top group of your ✎ Edit order (hidden groups skipped). If Favorites is empty, the first group opens instead.")
        ChoiceRow(
            listOf("first" to "First group", "fav" to "★ Favorites", "last" to "🕘 Last group I opened"),
            s.startGroup, vm::setStartGroup,
        )
        Text("Group list", fontWeight = FontWeight.Medium)
        Hint("On TV the full group list is always on the left. On phones you can keep it on the left too, instead of behind the ☰ button.")
        ChoiceRow(
            listOf("left" to "Always on the left", "button" to "Behind ☰ button (phones)"),
            if (s.groupsAlwaysLeft) "left" else "button",
        ) { vm.setGroupsAlwaysLeft(it == "left") }
        Hint("Open a group as soon as you move onto it with the remote, so its channels appear on the right without pressing OK.")
        ChoiceRow(
            listOf("on" to "Open while moving", "off" to "Open with OK only"),
            if (s.openGroupOnFocus) "on" else "off",
        ) { vm.setOpenGroupOnFocus(it == "on") }
        PhoneOrientationPart(vm)
    }

    SettingsCard("Sorting") {
        Hint("How lists are sorted. You can also change it with the ⇅ button above each list. “My order” keeps the order you set with ✎ Edit.")
        Text("Live TV", fontWeight = FontWeight.Medium)
        ChoiceRow(Sorts.live, s.sorts["live"] ?: "custom") { vm.setSort("live", it) }
        Text("Films", fontWeight = FontWeight.Medium)
        ChoiceRow(Sorts.vod, s.sorts["movie"] ?: "custom") { vm.setSort("movie", it) }
        Text("Series", fontWeight = FontWeight.Medium)
        ChoiceRow(Sorts.vod, s.sorts["series"] ?: "custom") { vm.setSort("series", it) }
    }

    SettingsCard("Films & series view") {
        Hint("Number of poster columns. “Auto” fits as many as the poster size allows; the number of rows follows the screen size.")
        Text("Columns on phones", fontWeight = FontWeight.Medium)
        ChoiceRow(
            listOf("0" to "Auto", "2" to "2", "3" to "3", "4" to "4", "5" to "5", "6" to "6"),
            s.posterColumnsPhone.toString(),
        ) { vm.setPosterColumns(false, it.toInt()) }
        Text("Columns on TV & tablets", fontWeight = FontWeight.Medium)
        ChoiceRow(
            listOf("0" to "Auto", "4" to "4", "5" to "5", "6" to "6", "7" to "7", "8" to "8", "9" to "9", "10" to "10"),
            s.posterColumnsTv.toString(),
        ) { vm.setPosterColumns(true, it.toInt()) }
        Text("Poster size (with Auto columns)", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("small" to "Small", "medium" to "Medium", "large" to "Large"), s.posterSize, vm::setPosterSize)
        Text("Titles under posters", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("on" to "Show", "off" to "Hide"), if (s.posterTitles) "on" else "off") { vm.setPosterTitles(it == "on") }
    }

    SettingsCard("Live TV view") {
        Text("Row height", fontWeight = FontWeight.Medium)
        Hint("Compact shows more channels on the screen; Large is easier to read from the sofa.")
        ChoiceRow(listOf("compact" to "Compact", "normal" to "Normal", "large" to "Large"), s.liveRowSize, vm::setLiveRowSize)
        Text("Channel logos", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("on" to "Show", "off" to "Hide"), if (s.liveLogos) "on" else "off") { vm.setLiveLogos(it == "on") }
        Text("Programme on air under each channel", fontWeight = FontWeight.Medium)
        Hint("Asks the provider's guide for every channel on screen, so lists can take a little longer to fill in.")
        ChoiceRow(listOf("on" to "Show", "off" to "Hide"), if (s.liveNowLine) "on" else "off") { vm.setLiveNowLine(it == "on") }
        Text("See-through level of the lists over the video", fontWeight = FontWeight.Medium)
        Hint("For the ◀ groups & channels list and the recently watched bar shown while a channel plays.")
        ChoiceRow(
            listOf("0" to "Solid", "15" to "15 %", "25" to "25 %", "40" to "40 %", "55" to "55 %", "70" to "70 %"),
            s.overlayTransparency.toString(),
        ) { vm.setOverlayTransparency(it.toInt()) }
        Text("Channel list columns (TV & tablets)", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("1" to "1 column", "2" to "2 columns"), s.liveColumns.toString()) { vm.setLiveColumns(it.toInt()) }
    }

    AudioFirstCard()
    ReceiveFromPhonesCard()
    CastToOtherTvCard()
    FloatingWindowCard()

    SettingsCard("Start-up") {
        val ctx = LocalContext.current
        val st = vm.appStorage
        var boot by remember { mutableStateOf(st.startOnBoot) }
        var askPermission by remember { mutableStateOf(false) }
        // Re-read the permission when coming back from Android's screen.
        var allowed by remember { mutableStateOf(true) }
        val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
        androidx.compose.runtime.DisposableEffect(lifecycle) {
            fun check() { allowed = android.os.Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(ctx) }
            check()
            val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) check() }
            lifecycle.lifecycle.addObserver(obs)
            onDispose { lifecycle.lifecycle.removeObserver(obs) }
        }
        fun openPermission() {
            val pkg = android.net.Uri.parse("package:" + ctx.packageName)
            val ok = runCatching {
                ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); true
            }.getOrDefault(false) || runCatching {
                ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); true
            }.getOrDefault(false)
            if (!ok) Toast.makeText(ctx, "Open Android Settings › Apps › Nova IPTV › Display over other apps", Toast.LENGTH_LONG).show()
        }
        Text("Open Nova when the box starts", fontWeight = FontWeight.Medium)
        Hint("The box goes straight into Nova after switching on (about 10–30 s after Android's home screen).")
        ChoiceRow(listOf("off" to "Off", "on" to "On"), if (boot) "on" else "off") {
            boot = it == "on"; st.startOnBoot = boot
            if (boot && !allowed) askPermission = true
        }
        if (boot) {
            Text(
                if (allowed) "✓ “Display over other apps” allowed" else "⚠ “Display over other apps” is needed so Android lets Nova open by itself",
                fontSize = 13.sp, color = if (allowed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
            if (!allowed) OutlinedButton(onClick = { openPermission() }) { Text("Open the Android screen") }
        }
        Text("When Nova opens", fontWeight = FontWeight.Medium)
        Hint("Start the last channel or video you watched, your first ★ favourite channel, or just open the menu.")
        ChoiceRow(
            listOf("last" to "Play last watched", "fav" to "★ First favourite channel", "menu" to "Open the menu"),
            s.startupMode,
        ) { vm.setStartupMode(it) }
        if (s.startupMode == "fav") Hint(
            if (s.firstFavorite.isNotBlank()) "Plays the first channel of your ★ Favorites list (in the order you set). Now: ${s.firstFavorite}."
            else "Your ★ Favorites list has no channel yet: Nova plays the last watched channel instead."
        )
        if (askPermission) androidx.compose.material3.AlertDialog(
            onDismissRequest = { askPermission = false },
            title = { Text("One permission needed") },
            text = { Text("Android lets an app open by itself at start only with “Display over other apps”. On the next screen, select Nova IPTV and switch it on, then press Back.") },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { askPermission = false; openPermission() }) { Text("Open the Android screen") } },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { askPermission = false }) { Text("Cancel") } },
        )
    }
}

// =============================================================================== PARENTAL CONTROL

@Composable
fun ParentalSettings(vm: MainViewModel) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val o by vm.org.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val hidden = remember(o) { vm.hiddenEntries(o) }

    var askPinFor by remember { mutableStateOf<String?>(null) } // "list", "change", "remove"
    var setNewPin by remember { mutableStateOf(false) }
    var showList by remember { mutableStateOf(false) }
    var pendingAge by remember { mutableStateOf<(() -> Unit)?>(null) }

    var showUrls by remember { mutableStateOf(com.nova.iptv.data.UrlPrivacy.show(context)) }
    SettingsCard("Hidden items & parental control", summary = "${hidden.size} hidden  ·  " + (if (s.hasPin) "PIN on" else "no PIN") + "  ·  links " + if (showUrls) "shown" else "hidden") {
        Text("🔗 Web addresses of streams", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("hide" to "Hide", "show" to "Show"), if (showUrls) "show" else "hide") {
            showUrls = it == "show"; com.nova.iptv.data.UrlPrivacy.setShow(context, showUrls)
        }
        Hint("Stream addresses hold your account name and password. Hidden: the player and Downloads show “🔗 hidden”. 📋 Copy link and ▦ QR still work when you press them.")
        Hint(
            if (s.hasPin) "A PIN protects your hidden groups and channels. They can only be shown again from the list below, after entering the PIN."
            else "Set a PIN so hidden groups and channels can only be shown again with it. Hide things with ✎ Edit in Live TV, Films or Series."
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (s.hasPin) {
                OutlinedButton(onClick = { if (PinGate.unlocked(true)) setNewPin = true else askPinFor = "change" }) { Text("Change PIN") }
                OutlinedButton(onClick = {
                    if (PinGate.unlocked(true)) {
                        vm.setPin(null)
                        PinGate.lock()
                        Toast.makeText(context, "PIN removed", Toast.LENGTH_SHORT).show()
                    } else askPinFor = "remove"
                }) { Text("Remove PIN") }
            } else {
                Button(onClick = { setNewPin = true }) { Text("Set PIN") }
            }
        }
        Button(onClick = { if (s.hasPin && !PinGate.unlocked(true)) askPinFor = "list" else showList = true }) {
            Text("Hidden items (${hidden.size})")
        }
        AgeFilterSettings(vm, guard = { action -> if (s.hasPin && !PinGate.unlocked(true)) { pendingAge = action; askPinFor = "age" } else action() })
    }

    askPinFor?.let { purpose ->
        PinDialog(
            title = "Enter your PIN",
            onDismiss = { askPinFor = null },
        ) { pin ->
            if (vm.checkPin(pin)) {
                askPinFor = null
                PinGate.unlockNow()
                when (purpose) {
                    "list" -> showList = true
                    "age" -> { pendingAge?.invoke(); pendingAge = null }
                    "change" -> setNewPin = true
                    "remove" -> {
                        vm.setPin(null)
                        Toast.makeText(context, "PIN removed", Toast.LENGTH_SHORT).show()
                    }
                }
                true
            } else {
                false
            }
        }
    }

    if (setNewPin) {
        NewPinDialog(onDismiss = { setNewPin = false }) { pin ->
            vm.setPin(pin)
            PinGate.unlockNow() // you just chose it: stay unlocked while you are in Settings
            setNewPin = false
            Toast.makeText(context, "PIN saved", Toast.LENGTH_SHORT).show()
        }
    }

    if (showList) {
        HiddenItemsDialog(vm, hidden) { showList = false }
    }
}

/** Asks for a PIN; [onPin] returns false when it is wrong. */
@Composable
fun PinDialog(title: String, onDismiss: () -> Unit, onPin: (String) -> Boolean) {
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                TvTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(8); wrong = false },
                    singleLine = true,
                    label = { Text("PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
                if (wrong) Text("Wrong PIN", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = { wrong = !onPin(pin) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun NewPinDialog(onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var pin by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New PIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvTextField(
                    value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(8); error = null },
                    singleLine = true, label = { Text("PIN (4 to 8 digits)") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
                TvTextField(
                    value = again, onValueChange = { again = it.filter(Char::isDigit).take(8); error = null },
                    singleLine = true, label = { Text("Repeat PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                error = when {
                    pin.length < 4 -> "Use at least 4 digits"
                    pin != again -> "The two PINs are different"
                    else -> null
                }
                if (error == null) onSave(pin)
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun HiddenItemsDialog(vm: MainViewModel, entries: List<HiddenEntry>, onDismiss: () -> Unit) {
    val zones = listOf("Live TV", "Films", "Series")
    var zone by remember { mutableStateOf(zones.firstOrNull { z -> entries.any { it.zoneLabel == z } } ?: "Live TV") }
    val shown = entries.filter { it.zoneLabel == zone }
    var confirm by remember { mutableStateOf<HiddenEntry?>(null) }
    val context = LocalContext.current
    confirm?.let { e ->
        val noFocus = remember { androidx.compose.ui.focus.FocusRequester() }
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Show “${e.name.substringBefore("  ")}” again?") },
            text = {
                Text(
                    if (e.isGroup) "This group will appear again in ${e.zoneLabel}."
                    else "This will appear again in ${e.zoneLabel}" + (Regex("""\(([^)]*)\)$""").find(e.name)?.let { m -> ", in the group “${m.groupValues[1]}”." } ?: ".")
                )
                LaunchedEffect(Unit) { kotlinx.coroutines.delay(100); runCatching { noFocus.requestFocus() } }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }, modifier = Modifier.focusRequester(noFocus)) { Text("No, keep it hidden") }
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.unhide(e)
                    android.util.Log.i("NovaTest", "UNHIDDEN ${e.name}")
                    Toast.makeText(context, "“${e.name.substringBefore("  ")}” is shown again", Toast.LENGTH_SHORT).show()
                    confirm = null
                }) { Text("Yes, show it") }
            },
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Hidden items (${entries.size})") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Hidden groups and channels appear only here. “Show again” puts one back in its list (after a Yes / No question).",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    zones.forEach { z -> Chip("$z (${entries.count { it.zoneLabel == z }})", z == zone, { zone = z }) }
                }
                if (shown.isEmpty()) {
                    Text("Nothing hidden in $zone.", modifier = Modifier.padding(vertical = 12.dp))
                } else {
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        itemsIndexed(shown, key = { _, e -> e.orgKey }) { _, e ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(e.name, maxLines = 2)
                                    Text(
                                        if (e.isGroup) "Group" else "Channel / title", fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                SmallButton("Show again", { confirm = e })
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

// =============================================================================== BACKUP

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun BackupSettings(vm: MainViewModel) {
    val context = LocalContext.current
    var savePassword by remember { mutableStateOf<String?>(null) }
    var saveKind by remember { mutableStateOf("all") }
    var showSave by remember { mutableStateOf(false) }
    val saveTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) {
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(vm.backupText(savePassword, saveKind).toByteArray()) }
            }.isSuccess
            Toast.makeText(context, if (ok) "Backup saved" else "Could not save the backup", Toast.LENGTH_LONG).show()
        }
    }

    SettingsCard("Backup & restore") {
        Hint(
            "Choose 📦 Everything, 📺 IPTV only (servers with passwords, favorites, hidden items, order, settings) or 🌐 Web browser only. " +
                "Keep it private, or protect it with a password. Restoring replaces only the part(s) you choose."
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { showSave = true }) { Text("Save backup") }
            RestoreBackupButton(vm, "Restore a backup")
        }
        Text("📲 Between your devices (home Wi-Fi)", fontWeight = FontWeight.Medium)
        Hint("Phone → TV box (or any Nova): no file to copy. Show the QR on the device that receives, scan it with the phone; or send from here to a Nova found on the Wi-Fi. It always asks before restoring.")
        var sendNova by remember { mutableStateOf(false) }
        var receiveNova by remember { mutableStateOf(false) }
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = { receiveNova = true }) { Text("📷 Receive from another device") }
            OutlinedButton(onClick = { sendNova = true }) { Text("📲 Send to another Nova") }
        }
        if (sendNova) SendNovaDialog { sendNova = false }
        if (receiveNova) ReceiveNovaQr(inline = false) { receiveNova = false }
        ListsBackup(vm)
    }
    if (showSave) SaveBackupDialog(
        vm,
        onSaveTo = { pw, kind -> savePassword = pw; saveKind = kind; saveTo.launch(vm.backupFileName(kind)) },
        onDismiss = { showSave = false },
    )
}

/** A button that opens "Restore my backup" (from the box / USB / SD or any web link). */
@Composable
fun RestoreBackupButton(vm: MainViewModel, label: String, modifier: Modifier = Modifier, filled: Boolean = false) {
    var show by remember { mutableStateOf(false) }
    if (filled) androidx.compose.material3.Button(onClick = { show = true }, modifier = modifier) { Text(label, fontWeight = FontWeight.Bold) }
    else OutlinedButton(onClick = { show = true }, modifier = modifier) { Text(label) }
    if (show) RestoreDialog(vm) { show = false }
}

@Suppress("unused")
private fun keep(f: File) = f

// =============================================================================== PLAYERS

/** Settings › Channels that don't work: open a channel / video that can't be played here in another app. */
@Composable
fun OtherAppSettings(vm: MainViewModel) {
    val context = LocalContext.current
    val st = vm.appStorage
    val apps = remember { com.nova.iptv.player.ExternalPlayer.installed(context) }
    var app by remember { mutableStateOf(st.failApp) }
    var whenFail by remember { mutableStateOf(st.failAppWhen) }
    Text("Open in another app", fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
    Hint(
        "When a channel (or film) can't be played here, hand it to another app on this device. Nova closes its player first, " +
            "so the server connection is free for that app. When you leave that app, you are back in your Nova list."
    )
    val choices = listOf("none" to "Nothing", "ask" to "Ask each time") + apps.map { it.packageName to it.label }
    ChoiceRow(if (choices.any { it.first == app }) choices else choices + (app to app), app) { app = it; st.failApp = it }
    if (apps.isEmpty()) Hint("Only the video players installed on this device are shown (none yet: install VLC, MX Player or Just Player).")
    else Hint("Only the video players installed on this device are shown.")
    if (app != "none") {
        Text("When", fontWeight = FontWeight.Medium)
        ChoiceRow(
            listOf("format" to "Format problems only (recommended)", "any" to "Any failure"),
            whenFail,
        ) { whenFail = it; st.failAppWhen = it }
        Hint(
            "Format problems = the channel arrives but this device can't decode it (orange dot): another app often succeeds. " +
                "Any failure = also “no signal” and server errors: another app usually fails too."
        )
    }
}

/** ▶ Player › 🔊 Player & sound (14–17) when [part] is 1; 🎞 Playback & recording (18–20) when 2. */
@Composable
fun PlayerSettings(vm: MainViewModel, part: Int) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val apps = remember { com.nova.iptv.player.ExternalPlayer.installed(context) }
    val choices = listOf("builtin" to "Built-in player", "ask" to "Ask each time") + apps.map { it.packageName to it.label }

    if (part == 1) SettingsCard("Player selection") {
        Hint(
            "Choose the player for each kind of content. External players (VLC, MX Player, Just Player, Kodi…) " +
                "appear here once installed on the box."
        )
        listOf(
            "live" to "Live TV",
            "movie" to "Films",
            "series" to "Series",
            "catchup" to "Catch-up",
            "recordings" to "Recordings & downloads",
        ).forEach { (kind, label) ->
            Text(label, fontWeight = FontWeight.Medium)
            val current = s.players[kind] ?: "builtin"
            ChoiceRow(
                if (choices.any { it.first == current }) choices else choices + (current to current),
                current,
            ) { vm.setPlayerFor(kind, it) }
        }
        Hint("“When a channel can't be played here → open it in another app” is in 📡 Streaming engines › 13 Channels that don't work.")
        if (apps.isEmpty()) {
            Hint("No external player is installed yet. Install VLC, MX Player or Just Player from the store, then come back.")
        }
    }

    if (part == 1) {
        ExternalPlayersCard()
        NightModeCard()
        SoundSyncCard()
        return
    }

    RecordingCard()

    HidePictureCard()

    SettingsCard("Built-in player") {
        Text("Video decoder", fontWeight = FontWeight.Medium)
        Hint("Hardware uses the box's chip (needed for 4K, HEVC and HDR). Software can help with a few unusual SD/HD streams but is slow for 4K.")
        ChoiceRow(listOf("hardware" to "Hardware decoder", "software" to "Software decoder"), s.videoDecoder, vm::setVideoDecoder)

        Text("Audio decoding", fontWeight = FontWeight.Medium)
        Hint("Box first keeps Dolby / DTS going to a soundbar or receiver. App decoders first plays more audio formats (DTS, AC3, E-AC3, TrueHD) on any TV.")
        ChoiceRow(listOf("device" to "Box first (passthrough)", "ffmpeg" to "App decoders first"), s.audioDecoder, vm::setAudioDecoder)

        Hint("Memory size for live TV: 📡 Streaming engines › 7 Classic engine (Memory).")

        Text("Hardware-accelerated audio", fontWeight = FontWeight.Medium)
        Hint("Sends audio to the box's audio processor (audio offload). Saves power; switch off if sound stutters or is missing.")
        ChoiceRow(listOf("off" to "Off", "on" to "On"), if (s.audioOffload) "on" else "off") { vm.setAudioOffload(it == "on") }

        Text("Video output", fontWeight = FontWeight.Medium)
        Hint("Standard is best for 4K, HDR and tunneled playback. OpenGL texture can fix black or green video on some TVs.")
        ChoiceRow(listOf("surface" to "Standard surface", "texture" to "OpenGL texture"), s.videoSurface, vm::setVideoSurface)
    }
}

// =============================================================================== VPN

@Composable
fun VpnSettings(vm: MainViewModel) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var active by remember { mutableStateOf(com.nova.iptv.player.Vpn.isActive(context)) }
    val apps = remember { com.nova.iptv.player.Vpn.installedApps(context) }
    val pickProfile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !com.nova.iptv.player.Vpn.importProfile(context, uri)) {
            Toast.makeText(context, "Install OpenVPN for Android or WireGuard first, then import the profile.", Toast.LENGTH_LONG).show()
        }
    }

    SettingsCard("VPN") {
        Text(
            if (active) "● VPN connected" else "○ No VPN connected",
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Bold,
        )
        Hint(
            "Nova uses the VPN apps on your box (OpenVPN for Android, OpenVPN Connect, WireGuard). " +
                "Import your provider's profile (.ovpn or .conf) into one of them, connect, and everything — including Nova — goes through the VPN." +
                if (apps.isEmpty()) " No VPN app is installed yet." else " Installed: " + apps.joinToString { it.second } + "."
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { pickProfile.launch(arrayOf("*/*")) }) { Text("Import VPN profile") }
            OutlinedButton(onClick = { com.nova.iptv.player.Vpn.openApp(context) }) { Text("Open VPN app") }
            OutlinedButton(onClick = { active = com.nova.iptv.player.Vpn.isActive(context) }) { Text("Check") }
        }
        Text("Only play when a VPN is connected", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("off" to "Off", "on" to "On"), if (s.requireVpn) "on" else "off") { vm.setRequireVpn(it == "on") }
    }
}

// =============================================================================== STREAM WATCHDOG

@Composable
fun WatchdogSettings(vm: MainViewModel) {
    val storage = vm.appStorage
    var version by remember { mutableStateOf(0) }
    var showLog by remember { mutableStateOf(false) }
    val on = remember(version) { storage.watchdog }
    SettingsCard(
        "Stream watchdog",
        summary = remember(version) { if (!storage.watchdog) "Off" else if (storage.watchdogMode == "live") "Live button only" else "Full repair" },
    ) {
        Hint(
            "Checks every second that a live channel is still moving: data arriving, picture changing, clock running. " +
                "If it stops without an error (a common provider / VPN problem), Nova reconnects by itself — usually before you notice. " +
                "A weak signal is not a dead one: Nova then pauses and refills instead of reconnecting. " +
                "If a channel keeps failing: safer player settings, then the same channel on your other account."
        )
        val mode = remember(version) { if (!storage.watchdog) "off" else storage.watchdogMode }
        ChoiceRow(
            listOf("live" to "Live button only", "full" to "Full repair", "off" to "Off"),
            mode,
        ) {
            if (it == "off") storage.watchdog = false else { storage.watchdog = true; storage.watchdogMode = it }
            version++
        }
        Hint(
            when (mode) {
                "live" -> "When the picture or clock gets stuck for 10 s, Nova does what the Live ⏭ button does: jumps to live inside the " +
                    "disk buffer and restarts the picture there — nothing else, at most once every 20 s. Only if no video arrives at all " +
                    "for 30 s does it renew the connection (the stored video is kept)."
                "full" -> "Every repair: jump / restart, pause & refill on a weak signal, safer player settings, then your other account."
                else -> "No automatic repairs. The Live ⏭ button (or the remote button you give it) still fixes a stuck picture."
            }
        )
        if (on) {
            Text("🐈 Frozen picture, sound still playing — fix after", fontWeight = FontWeight.Medium)
            ChoiceRow(
                listOf("2" to "2 s", "3" to "3 s", "5" to "5 s", "7" to "7 s (as before)"),
                remember(version) { storage.frozenSoundSecs.toString() },
            ) { storage.frozenSoundSecs = it.toInt(); version++ }
            Hint("CATWATCH steps to the next key picture. With 3 s the freeze you see is about 3 s instead of 7 s. Only used when the sound is still playing, so a stuck connection is judged as before.")
        }
        if (on && mode == "full") {
            Text("Sensitivity", fontWeight = FontWeight.Medium)
            ChoiceRow(
                listOf("5" to "Fast (5 s)", "8" to "Normal (8 s)", "15" to "Relaxed (15 s, slow internet)"),
                remember(version) { storage.watchdogSecs.toString() },
            ) { storage.watchdogSecs = it.toInt(); version++ }
            Text("On a weak signal (video still arriving, but too slowly)", fontWeight = FontWeight.Medium)
            ChoiceRow(
                listOf("15" to "Pause & refill 15 s", "30" to "Pause & refill 30 s", "60" to "Pause & refill 60 s", "0" to "Off"),
                remember(version) { storage.weakRefillSecs.toString() },
            ) { storage.weakRefillSecs = it.toInt(); version++ }
            Hint(
                "Instead of reconnecting (which throws away what is stored), Nova pauses the picture, keeps the video " +
                    "on disk and plays on once this much is stored. The channel then keeps a bigger cushion until you change channel."
            )
            Text("If a channel keeps failing", fontWeight = FontWeight.Medium)
            ChoiceRow(
                listOf("on" to "Try it on my other account", "off" to "Stay on this account"),
                if (remember(version) { storage.watchdogOtherAccount }) "on" else "off",
            ) { storage.watchdogOtherAccount = it == "on"; version++ }
            Text("Note on screen when it acts", fontWeight = FontWeight.Medium)
            ChoiceRow(listOf("on" to "Show", "off" to "Hide (default)"), if (remember(version) { storage.watchdogNotes }) "on" else "off") {
                storage.watchdogNotes = it == "on"; version++
            }
            Hint("Off by default: repairs still happen exactly as set above, Nova just stays silent about it on the live picture " +
                "(no orange 🔧 notice, no toast) — everything still goes into the Stream health log below.")
        }
        OutlinedButton(onClick = { showLog = true }) { Text("Stream health log (${storage.healthLog.size})") }
    }
    if (showLog) {
        val events = remember(version) { storage.healthLog }
        AlertDialog(
            onDismissRequest = { showLog = false },
            title = { Text("Stream health log") },
            text = {
                if (events.isEmpty()) Text("Nothing happened yet — all streams ran smoothly.")
                else androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    itemsIndexed(events) { _, e ->
                        val p = e.split('|')
                        Column(Modifier.padding(vertical = 5.dp)) {
                            Text("${p.getOrNull(0).orEmpty()}  ·  ${p.getOrNull(1).orEmpty()}", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            Text("${p.getOrNull(2).orEmpty()} → ${p.getOrNull(3).orEmpty()}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showLog = false }) { Text("Close") } },
            dismissButton = {
                if (events.isNotEmpty()) TextButton(onClick = { storage.healthLog = emptyList(); version++ }) { Text("Clear") }
            },
        )
    }
}


/**
 * Parental PIN for changes: Edit / Reorder and every change in Settings ask for it (Settings can still be viewed).
 * One correct PIN unlocks for 5 minutes of use, until you leave Settings or finish editing.
 */
object PinGate {
    private const val UNLOCK_MS = 5 * 60_000L
    private var unlockedUntil by mutableStateOf(0L)
    var asking by mutableStateOf(false)
    private var pending: (() -> Unit)? = null

    private fun now() = android.os.SystemClock.elapsedRealtime()
    fun unlocked(hasPin: Boolean) = !hasPin || now() < unlockedUntil
    val isOpen: Boolean get() = unlockedUntil > 0 && now() < unlockedUntil
    fun unlockNow() { unlockedUntil = now() + UNLOCK_MS }
    fun lock() { unlockedUntil = 0L }
    fun touch() { if (isOpen) unlockedUntil = now() + UNLOCK_MS }

    /** Runs [action] now, or after the PIN is entered. */
    fun require(hasPin: Boolean, action: () -> Unit) {
        if (unlocked(hasPin)) { touch(); action(); return }
        android.util.Log.i("NovaTest", "PIN asked")
        pending = action
        asking = true
    }

    fun ask() = require(true) {}

    fun entered() {
        unlockNow()
        asking = false
        val p = pending
        pending = null
        p?.invoke()
    }

    fun cancel() { asking = false; pending = null }
}

/** Shows the PIN pop-up when something asked for it (put once on each screen root). */
@Composable
fun PinGateHost(vm: MainViewModel) {
    if (!PinGate.asking) return
    PinDialog(title = "Parental PIN", onDismiss = { PinGate.cancel() }) { pin ->
        if (vm.appStorage.hasPin && vm.checkPin(pin)) {
            android.util.Log.i("NovaTest", "PIN accepted")
            PinGate.entered()
            true
        } else false
    }
}

/** With a PIN set: any tap / OK inside asks for the PIN first (scrolling and reading still work). */
@Composable
private fun Modifier.pinGuard(): Modifier {
    val hasPin = LocalPinSet.current
    if (!hasPin) return this
    return this
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (PinGate.unlocked(true)) { PinGate.touch(); return@awaitEachGesture }
                val up = waitForUpOrCancellation(pass = PointerEventPass.Initial) ?: return@awaitEachGesture
                if ((up.position - down.position).getDistance() < 24f) {
                    up.consume()
                    PinGate.ask()
                }
            }
        }
        .onPreviewKeyEvent { e ->
            val code = e.nativeKeyEvent.keyCode
            val ok = code == android.view.KeyEvent.KEYCODE_DPAD_CENTER || code == android.view.KeyEvent.KEYCODE_ENTER ||
                code == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
            if (!ok) return@onPreviewKeyEvent false
            if (PinGate.unlocked(true)) { PinGate.touch(); return@onPreviewKeyEvent false }
            if (e.nativeKeyEvent.action == android.view.KeyEvent.ACTION_UP) PinGate.ask()
            true
        }
}

/** Whether a parental PIN is set (provided by the Settings screen). */
val LocalPinSet = androidx.compose.runtime.staticCompositionLocalOf { false }


// =============================================================================== AGE FILTER (USA ratings)

private class AgeStats(val summary: String, val groupCounts: Map<String, Int>)

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AgeFilterSettings(vm: MainViewModel, guard: (() -> Unit) -> Unit) {
    val context = LocalContext.current
    val storage = (context.applicationContext as com.nova.iptv.NovaApp).storage
    val AF = com.nova.iptv.data.AgeFilter
    val ageV by AF.version.collectAsStateWithLifecycle()
    val checking by AF.busy.collectAsStateWithLifecycle()
    val status by vm.ageStatus.collectAsStateWithLifecycle()
    val diagnosis by AF.diagnosis.collectAsStateWithLifecycle()
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val level = remember(ageV) { storage.ageLevel }
    val source = remember(ageV) { storage.ageSource }
    val hideUnknown = remember(ageV) { storage.ageHideUnknown }
    val liveMode = remember(ageV) { storage.ageLiveMode }
    var key by remember { mutableStateOf(storage.tmdbKey) }
    var showHidden by remember { mutableStateOf(false) }
    var addTo by remember { mutableStateOf<com.nova.iptv.data.AgeFilter.WordGroup?>(null) }
    // Counts are worked out in the background (tens of thousands of titles).
    val stats by androidx.compose.runtime.produceState(AgeStats("", emptyMap()), ageV, checking, accounts) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            AgeStats(
                AF.summary(accounts),
                AF.WORD_GROUPS.associate { g -> g.id to AF.countWords(AF.wordsOf(storage, g), accounts).first },
            )
        }
    }
    val green = androidx.compose.ui.graphics.Color(0xFF2EE66B)
    val nf = remember { java.text.NumberFormat.getIntegerInstance() }

    Text("🛡 Age filter — USA ratings (MPA)", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
    Hint("The highest rating allowed: everything above it is hidden from lists, Search, Recent and Favourites. " +
        "G = all ages · PG = parental guidance · PG-13 = not for under 13 · R = under 17 with a parent · NC-17 = adults (only 18+ / X hidden).")
    ChoiceRow(AF.LEVELS.mapIndexed { i, n -> i.toString() to n }, level.toString()) { v ->
        guard { vm.setAge { it.ageLevel = v.toInt() } }
    }
    Hint("Series use the US TV ratings: G = TV-Y · TV-Y7 · TV-G  |  PG = TV-PG  |  PG-13 = TV-14  |  R / NC-17 = TV-MA")
    if (level != 0) {

    Text("Where the rating comes from", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    ChoiceRow(listOf("tmdb" to "Film database (TMDB) · US rating", "rules" to "Genre & name rules"), source) { v ->
        guard { vm.setAge { it.ageSource = v } }
    }
    if (source == "tmdb") {
        val setKey = { v: String -> key = v.trim(); storage.tmdbKey = key; AF.configure(storage) }
        TvTextField(
            value = key, onValueChange = { setKey(it) },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("TMDB key") },
            placeholder = { Text(if (AF.defaultKey.isNotBlank()) "Default key (built in)" else "No default key — paste yours") },
            visualTransformation = PasswordVisualTransformation(),
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PasteButton { setKey(it) }
                    if (key.isNotEmpty() && AF.defaultKey.isNotBlank()) TextButton(onClick = { setKey("") }) { Text("↺ Default") }
                }
            },
        )
        Hint("Empty = Nova's default key. You can use your own free key: themoviedb.org → Settings → API. " +
            "French titles and names like “FR_Le Roi Lion_4K (2019)” are cleaned and matched with the year.")
    }

    Text("Titles with no age found", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    ChoiceRow(listOf("show" to "Show them", "hide" to "Hide them (stricter)"), if (hideUnknown) "hide" else "show") { v ->
        guard { vm.setAge { it.ageHideUnknown = v == "hide" } }
    }

    Text("Live channels", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    ChoiceRow(listOf("name" to "Hide by name (Adult, XXX, Horror…)", "allow" to "Only groups I allow"), liveMode) { v ->
        guard { vm.setAge { it.ageLiveMode = v } }
    }
    if (liveMode == "allow") {
        val groups = remember(ageV) { vm.liveGroupsForAge() }
        val allowed = remember(ageV) { storage.ageAllowedGroups }
        val multi = accounts.size > 1
        Hint("Tick the live groups the children may watch (${allowed.size} allowed). All other groups are hidden.")
        if (groups.isEmpty()) Hint("Open Live TV once so the groups are loaded.")
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            itemsIndexed(groups) { _, g ->
                val on = g.key in allowed
                FocusBox(onClick = {
                    guard { vm.setAge { st -> st.ageAllowedGroups = if (on) st.ageAllowedGroups - g.key else st.ageAllowedGroups + g.key } }
                }, selected = on, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        (if (on) "☑  " else "☐  ") + g.name + (if (multi) "  ·  " + vm.accountName(g.accountId) else ""),
                        color = if (on) green else MaterialTheme.colorScheme.onSurface, fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    )
                }
            }
        }
    }

    }

    // ---- words in the name: a separate filter with its own On / Off (works with the age filter on or OFF) ----
    val wordsOn = remember(ageV) { storage.ageWordsOn }
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("🔤 Word filter — hide films & series with these words in the name", fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Chip(if (wordsOn) "● On" else "○ Off", wordsOn, { guard { vm.setAge { it.ageWordsOn = !wordsOn } } })
    }
    Hint(if (wordsOn) "Works on its own: with the age filter on or OFF." else "Word filter is off — no title is hidden because of its name.")
    val hasPin = vm.settings.collectAsStateWithLifecycle().value.hasPin
    var wordsOpen by remember { mutableStateOf(false) }
    if (!wordsOn) { /* nothing more to show */ } else if (hasPin && !wordsOpen) {
        // Locked: the words are not shown to the children.
        val onGroups = remember(ageV) { AF.WORD_GROUPS.filter { AF.groupOn(storage, it) } }
        val count = remember(ageV) { onGroups.sumOf { AF.wordsOf(storage, it).size } }
        Text(
            "🔒 Word list locked — ${onGroups.size} groups on · $count words" +
                (stats.groupCounts.filterKeys { k -> onGroups.any { it.id == k } }.values.sum().takeIf { it > 0 }?.let { " · ${nf.format(it)} titles hidden" } ?: ""),
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(onClick = { guard { wordsOpen = true } }) { Text("🔓 Show / edit the words (PIN)") }
    } else {
    if (hasPin) TextButton(onClick = { wordsOpen = false }) { Text("🔒 Hide the words again") }
    Hint("Upper/lower case and accents ignored · also found in “FR_Love_Story_4K” · plurals too (kiss → kisses) · ✕ removes a word.")
    AF.WORD_GROUPS.forEach { g ->
        val on = remember(ageV) { AF.groupOn(storage, g) }
        val words = remember(ageV) { AF.wordsOf(storage, g) }
        Column(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(g.title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        if (!on) "off" else stats.groupCounts[g.id]?.let { "${nf.format(it)} titles" } ?: "",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Chip(if (on) "● On" else "○ Off", on, {
                    guard {
                        vm.setAge { st ->
                            val cur = AF.WORD_GROUPS.filter { AF.groupOn(st, it) }.map { it.id }.toSet()
                            st.ageWordGroupsOn = if (on) cur - g.id else cur + g.id
                        }
                    }
                })
            }
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                words.forEach { w ->
                    FocusBox(onClick = { guard { vm.setAge { st -> st.setAgeWords(g.id, AF.wordsOf(st, g) - w) } } }, shape = RoundedCornerShape(12.dp)) {
                        Text("$w ✕", fontSize = 12.sp, color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
                FocusBox(onClick = { guard { addTo = g } }, shape = RoundedCornerShape(12.dp)) {
                    Text(if (words.isEmpty()) "＋ add a word" else "＋ add", fontSize = 12.sp, color = green, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                }
                if (AF.wordsOf(storage, g) != g.defaults && g.defaults.isNotEmpty()) {
                    FocusBox(onClick = { guard { vm.setAge { st -> st.setAgeWords(g.id, null) } } }, shape = RoundedCornerShape(12.dp)) {
                        Text("↺ Nova's list", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
            }
        }
    }

    }

    // ---- status ----
    Text(
        when {
            checking && status.isNotBlank() -> status
            status.startsWith("Age check stopped") || status.startsWith("Add your") -> status
            stats.summary.isBlank() -> "Counting…"
            else -> stats.summary
        },
        fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFFBFF5D3),
        modifier = Modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Color(0xFF0F2A1C), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 7.dp),
    )
    if (source == "tmdb" && diagnosis.isNotBlank()) {
        Text(
            diagnosis, fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFFFFE2A8),
            modifier = Modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Color(0xFF2A2112), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 7.dp),
        )
    }
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Button(onClick = { guard { showHidden = true } }) { Text("👁 Show hidden (age & words)") }
        if (source == "tmdb") {
            OutlinedButton(onClick = { vm.checkAges() }, enabled = !checking) { Text(if (checking) "Checking…" else "⟳ Check now") }
            TextButton(onClick = { guard { AF.forget(context); vm.checkAges() } }, enabled = !checking) { Text("Check all again") }
        }
    }
    Text("🔒 Changes ask for your PIN" + if (!vm.settings.value.hasPin) " (set a PIN above first)" else "",
        fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFFFFD27A))

    if (showHidden) AgeHiddenDialog(vm) { showHidden = false }
    addTo?.let { g -> AddWordDialog(g, accounts, onDismiss = { addTo = null }) { w ->
        vm.setAge { st -> st.setAgeWords(g.id, (AF.wordsOf(st, g) + w).distinct()) }
        addTo = null
    } }
}

@Composable
private fun AddWordDialog(
    g: com.nova.iptv.data.AgeFilter.WordGroup,
    accounts: List<com.nova.iptv.data.Account>,
    onDismiss: () -> Unit,
    onAdd: (String) -> Unit,
) {
    var word by remember { mutableStateOf("") }
    val preview by androidx.compose.runtime.produceState<Pair<Int, List<String>>?>(null, word) {
        val w = word.trim()
        if (w.length < 2) { value = null; return@produceState }
        kotlinx.coroutines.delay(400)
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { com.nova.iptv.data.AgeFilter.countWord(w, accounts) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add a word") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Group: " + g.title, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TvTextField(
                    value = word, onValueChange = { word = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Word") }, trailingIcon = { PasteButton { word = it.trim() } },
                )
                preview?.let { (n, ex) ->
                    Text(
                        "Will hide ${java.text.NumberFormat.getIntegerInstance().format(n)} titles" +
                            (if (ex.isNotEmpty()) ", e.g. " + ex.joinToString(", ") { "“$it”" } else "") + ".",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { if (word.trim().length >= 2) onAdd(word.trim()) }, enabled = word.trim().length >= 2) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** "👁 Hidden by age": everything the filter hides, ☑ hidden / ☐ allowed anyway (an exception that stays). */
@Composable
private fun AgeHiddenDialog(vm: MainViewModel, onDismiss: () -> Unit) {
    val AF = com.nova.iptv.data.AgeFilter
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val ageV by AF.version.collectAsStateWithLifecycle()
    val names = remember { vm.ageGroupNames() }
    val lists by androidx.compose.runtime.produceState<Map<String, List<com.nova.iptv.data.AgeFilter.HiddenRow>>?>(null) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { AF.hiddenList(accounts, names) }
    }
    var tab by remember { mutableStateOf("movie") }
    var query by remember { mutableStateOf("") }
    var onlyAllowed by remember { mutableStateOf(false) }
    var infoFor by remember { mutableStateOf<com.nova.iptv.data.AgeFilter.HiddenRow?>(null) }
    infoFor?.let { r -> AgeInfoDialog(vm, r) { infoFor = null } }
    val exceptions = remember(ageV) { AF.exceptions }
    val nf = remember { java.text.NumberFormat.getIntegerInstance() }
    val green = androidx.compose.ui.graphics.Color(0xFF2EE66B)
    var by by remember { mutableStateOf("all") }
    val rows = remember(lists, tab, query, onlyAllowed, exceptions, by) {
        val q = AF.normalize(query.trim())
        lists?.get(tab).orEmpty().filter { r ->
            (q.isEmpty() || AF.normalize(r.name).contains(q)) && (!onlyAllowed || r.exKey in exceptions) &&
                (by == "all" || (by == "words") == r.reason.startsWith("word:"))
        }
    }
    val multi = accounts.size > 1
    val state = androidx.compose.foundation.lazy.rememberLazyListState()

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        androidx.compose.material3.Surface(
            shape = RoundedCornerShape(18.dp), color = androidx.compose.ui.graphics.Color(0xFF1B2029),
            modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 900.dp).fillMaxHeight(0.92f),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "👁 Hidden · " + (if (AF.level == 0) "age filter OFF" else "age up to " + AF.LEVELS.getOrElse(AF.level) { "" }) +
                        " · word filter " + (if (vm.appStorage.ageWordsOn) "on" else "OFF"),
                    fontWeight = FontWeight.Bold, fontSize = 19.sp,
                )
                Text("☑ hidden · ☐ allowed anyway (an exception that stays). OK / tap to switch · ▶ ℹ Info = the film page.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ChoiceRow(
                    listOf("movie" to "🎬 Films", "series" to "🎞 Series", "live" to "📺 Channels").map { (k, l) ->
                        k to (l + (lists?.get(k)?.let { " " + nf.format(it.size) } ?: ""))
                    }, tab,
                ) { tab = it }
                if (tab != "live") {
                    val all = lists?.get(tab).orEmpty()
                    val w = all.count { it.reason.startsWith("word:") }
                    ChoiceRow(
                        listOf("all" to "All ${nf.format(all.size)}", "age" to "🔞 Age ${nf.format(all.size - w)}", "words" to "🔤 Words ${nf.format(w)}"),
                        by,
                    ) { by = it }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvTextField(value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.weight(1f),
                        placeholder = { Text("🔍 Search a title…") })
                    Chip("All", !onlyAllowed, { onlyAllowed = false })
                    Chip("Allowed only (${exceptions.count { it.startsWith("$tab|") }})", onlyAllowed, { onlyAllowed = true })
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        lists == null -> Text("Looking through all titles…", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp))
                        rows.isEmpty() -> Text(if (onlyAllowed) "No exceptions here." else "Nothing hidden here.", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp))
                        else -> LazyColumn(
                            Modifier.fillMaxSize().scrollBar(state), state = state,
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(end = 14.dp),
                        ) {
                            items(rows.size, key = { rows[it].exKey }) { i ->
                                val r = rows[i]
                                val allowed = r.exKey in exceptions
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FocusBox(
                                    onClick = { vm.toggleAgeException(r.exKey) },
                                    modifier = Modifier.weight(1f).background(
                                        if (allowed) androidx.compose.ui.graphics.Color(0xFF1D3326) else androidx.compose.ui.graphics.Color(0xFF232A35), RoundedCornerShape(10.dp),
                                    ),
                                ) {
                                    Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(if (allowed) "☐" else "☑", fontSize = 18.sp, color = if (allowed) MaterialTheme.colorScheme.onSurfaceVariant else green, modifier = Modifier.width(28.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(r.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                            Text(
                                                (if (multi) vm.accountName(r.accountId) else "") + (if (allowed) (if (multi) " · " else "") + "allowed (exception)" else ""),
                                                fontSize = 11.5.sp, color = if (allowed) green else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                                            )
                                        }
                                        val bad = r.reason.startsWith("R") || r.reason.startsWith("NC") || r.reason.startsWith("18") || r.reason.contains("adult")
                                        Text(
                                            r.reason, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold,
                                            color = if (bad) androidx.compose.ui.graphics.Color(0xFFFFB3AD) else androidx.compose.ui.graphics.Color(0xFFFFD27A),
                                            modifier = Modifier.background(androidx.compose.ui.graphics.Color(0x33FFFFFF), RoundedCornerShape(6.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                if (r.code != "live") FocusBox(onClick = { infoFor = r }, shape = RoundedCornerShape(12.dp)) {
                                    Text("ℹ Info", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = androidx.compose.ui.graphics.Color(0xFF9FC3FF),
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp))
                                }
                                }
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${exceptions.size} exceptions · Back = close", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    Button(onClick = onDismiss) { Text("Done") }
                }
            }
        }
    }
}


/** Settings › 7 System: why Nova closed by itself last time (to send to the developer). */
@Composable
fun LastProblemSettings(vm: MainViewModel) {
    val context = LocalContext.current
    var text by remember { mutableStateOf(com.nova.iptv.data.CrashLog.last(context)) }
    LaunchedEffect(Unit) { com.nova.iptv.data.CrashLog.seen(context) }
    SettingsCard("Last problem & playback report", summary = if (text == null) "none" else text!!.lineSequence().drop(1).firstOrNull()?.take(60)) {
        if (text == null) {
            Hint("Nova has not closed by itself since this was cleared.")
        } else {
            Hint("Why Nova closed by itself last time. Share it so the problem can be fixed (also saved in Download/NovaIPTV/Logs).")
            Text(text!!.take(1500), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    // A .txt file (nova-problem-build86-2026-10-24-1156.txt) + the same text in the message.
                    val body = text.orEmpty()
                    val build = Regex("""build (\d+)""").find(body.lineSequence().firstOrNull().orEmpty())?.groupValues?.get(1) ?: "x"
                    val name = "nova-problem-build$build-" + java.text.SimpleDateFormat("yyyy-MM-dd-HHmm", java.util.Locale.US).format(java.util.Date()) + ".txt"
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(android.content.Intent.EXTRA_TEXT, body)
                        .putExtra(android.content.Intent.EXTRA_SUBJECT, name)
                    runCatching {
                        val dir = java.io.File(context.filesDir, "reports").apply { mkdirs() }
                        dir.listFiles { f -> f.name.startsWith("nova-problem-") }?.forEach { it.delete() }
                        val f = java.io.File(dir, name).apply { writeText(body) }
                        val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", f)
                        send.putExtra(android.content.Intent.EXTRA_STREAM, uri).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching { context.startActivity(android.content.Intent.createChooser(send, "Share the problem").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }) { Text("Share (.txt file)") }
                OutlinedButton(onClick = { com.nova.iptv.data.CrashLog.clear(context); text = null }) { Text("Clear") }
            }
        }
        PlaybackReportSection()
        SpeedTestPart(vm)
    }
}

/** Settings › System › Last problem › Playback report: share a .txt for development (no logins inside). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PlaybackReportSection() {
    val context = LocalContext.current
    val app = context.applicationContext as com.nova.iptv.NovaApp
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var days by remember { mutableStateOf(3) }
    var glance by remember { mutableStateOf("") }
    var view by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(days) {
        glance = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.nova.iptv.data.PlaybackLog.glance(days) }
    }
    fun build(): String {
        val st = app.storage
        val settings = listOf(
            if (st.liveDiskBuffer) "disk buffer ${st.liveDiskMinutes} min" else "memory buffer",
            "cushion ${st.cushionSeconds} s ${st.liveStart}",
            "grow ${st.liveGrowTarget} s",
            "read-ahead ${st.maxBufferSeconds} s",
            "live format ${st.liveFormat}",
            "watchdog ${if (st.watchdog) st.watchdogMode else "off"}",
            if (st.autoSkip) "skip after ${st.skipTimeoutSec} s" else "stay and retry",
            "slow line: ${st.liveSlowAction}",
            "other app: ${if (st.failApp == "none") "none" else st.failApp + " (" + st.failAppWhen + ")"}",
            "films read-ahead ${st.readAheadMb} MB",
            "accounts ${st.accounts.size}",
        ).joinToString(" · ")
        return com.nova.iptv.data.PlaybackLog.report(context, days, settings, st.healthLog)
    }
    Text("Playback report", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
    Hint(
        "One line for every channel, film and episode you play: start time, picture quality, decoder, line speed vs what it needs, " +
            "cushion, interruptions, watchdog actions and the result. App problems and your main settings are added at the end. " +
            "Kept 7 days. No usernames, passwords or stream addresses — servers appear by their account name."
    )
    Text("Period", fontWeight = FontWeight.Medium)
    ChoiceRow(listOf("1" to "Today", "3" to "Last 3 days", "7" to "Last 7 days"), days.toString()) { days = it.toInt() }
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Chip("⤴ Share report (.txt)", true, {
            scope.launch {
                val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        val text = build()
                        val public = runCatching { com.nova.iptv.data.PlaybackLog.save(context, text) }.getOrNull()
                        val dir = java.io.File(context.filesDir, "reports").apply { mkdirs() }
                        dir.listFiles()?.forEach { it.delete() }
                        val name = public?.name ?: ("nova-report-" + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()) + ".txt")
                        val f = java.io.File(dir, name).apply { writeText(text) }
                        f to public
                    }.getOrNull()
                }
                if (r == null) { Toast.makeText(context, "Could not make the report", Toast.LENGTH_LONG).show(); return@launch }
                val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", r.first)
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    .putExtra(android.content.Intent.EXTRA_SUBJECT, r.first.name)
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                runCatching {
                    context.startActivity(android.content.Intent.createChooser(send, "Share ${r.first.name}").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                if (r.second != null) Toast.makeText(context, "Also saved: Download/NovaIPTV/Logs/${r.second!!.name}", Toast.LENGTH_LONG).show()
            }
        })
        Chip("👁 View", false, {
            scope.launch { view = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { build() }.getOrNull() } }
        })
        Chip("🗑 Clear", false, { com.nova.iptv.data.PlaybackLog.clear(); glance = "Nothing played yet in this period." })
    }
    Text("This period at a glance", fontWeight = FontWeight.Medium)
    Text(glance, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    view?.let { t ->
        androidx.compose.ui.window.Dialog(onDismissRequest = { view = null }) {
            androidx.compose.foundation.layout.Box(
                Modifier.fillMaxWidth().fillMaxHeight(0.9f)
                    .background(MaterialTheme.colorScheme.surface, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                    .padding(12.dp),
            ) {
                val sc = androidx.compose.foundation.rememberScrollState()
                Text(
                    t, fontSize = 11.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    modifier = Modifier.fillMaxSize().verticalScroll(sc).focusable(),
                )
            }
        }
    }
}


// =============================================================================== LISTS BACKUP (_list.bakL)

@Composable
private fun ListsBackup(vm: MainViewModel) {
    val context = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    var chooser by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<Pair<String, String>?>(null) } // (file name, text)
    var askPin by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching { context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }.getOrNull()
            if (text == null) Toast.makeText(context, "Could not read this file", Toast.LENGTH_LONG).show()
            else ask = (uri.lastPathSegment?.substringAfterLast('/') ?: "file") to text
        }
    }
    Text("📋 My lists only (_list.bakL)", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
    Hint("No servers, no passwords, no settings — only how you arranged your lists: group & item order (channels, films, series), " +
        "favorites, the groups and items you hid yourself, and open / closed server sections. Restoring replaces only your lists.")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = {
            scope.launch {
                val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { vm.saveLists() }.getOrNull() }
                Toast.makeText(context, when {
                    r == null -> "Could not save the lists"
                    r.first == null -> r.second
                    else -> "Lists saved (${r.second}): Download/NovaIPTV/Backups/${r.first!!.name}"
                }, Toast.LENGTH_LONG).show()
            }
        }) { Text("📋 Save my lists") }
        // Restoring can bring hidden items back: it asks for the PIN.
        OutlinedButton(onClick = { if (s.hasPin && !PinGate.unlocked(true)) askPin = true else chooser = true }) { Text("Restore my lists") }
    }
    if (askPin) PinDialog("Enter your PIN", onDismiss = { askPin = false }) { pin ->
        if (vm.checkPin(pin)) { PinGate.unlockNow(); askPin = false; chooser = true; true } else false
    }
    if (chooser) {
        val files = remember { vm.listsFiles() }
        AlertDialog(
            onDismissRequest = { chooser = false },
            title = { Text("Restore my lists") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (files.isEmpty()) Hint("No _list.bakL file in Download/NovaIPTV/Backups.")
                    LazyColumn(Modifier.heightIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        itemsIndexed(files) { _, f ->
                            val what = remember(f) { vm.listsSummary(f) }
                            FocusBox(onClick = { chooser = false; ask = f.name to f.readText() }, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                                    Text("📋 " + f.name, fontSize = 14.sp)
                                    Text(what.ifBlank { "(empty — nothing to restore)" }, fontSize = 12.sp,
                                        color = if (what.isBlank()) androidx.compose.ui.graphics.Color(0xFFFF8A80) else MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                    AllFilesNotice()
                }
            },
            confirmButton = { TextButton(onClick = { chooser = false; pick.launch(arrayOf("*/*")) }) { Text("Other file…") } },
            dismissButton = { TextButton(onClick = { chooser = false }) { Text("Cancel") } },
        )
    }
    ask?.let { (name, text) ->
        ConfirmOverlayDialog(
            title = "Restore these lists?",
            text = "$name\nYour current order, favorites and hidden items are replaced. Servers and settings stay.",
            yes = "Yes, restore",
            onYes = {
                runCatching { vm.restoreLists(text) }
                    .onSuccess {
                        val n = vm.appStorage.lastListsMatched
                        Toast.makeText(context, "Lists restored" + if (n > 0) " ($n server${if (n > 1) "s" else ""} found by address & username)" else "", Toast.LENGTH_LONG).show()
                    }
                    .onFailure { Toast.makeText(context, it.message ?: "Could not restore", Toast.LENGTH_LONG).show() }
                ask = null
            },
            onDismiss = { ask = null },
        )
    }
}

@Composable
private fun ConfirmOverlayDialog(title: String, text: String, yes: String, onYes: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onYes) { Text(yes) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// =============================================================================== FILM PAGE (Hidden by age › ℹ Info)

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AgeInfoDialog(vm: MainViewModel, row: com.nova.iptv.data.AgeFilter.HiddenRow, onDismiss: () -> Unit) {
    val AF = com.nova.iptv.data.AgeFilter
    val ageV by AF.version.collectAsStateWithLifecycle()
    val allowed = remember(ageV) { row.exKey in AF.exceptions }
    val info by androidx.compose.runtime.produceState<Pair<com.nova.iptv.data.MediaDetails, String?>?>(null, row.key) {
        value = runCatching { vm.ageInfo(row.code, row.key) }.getOrNull() ?: (com.nova.iptv.data.MediaDetails() to null)
    }
    val green = androidx.compose.ui.graphics.Color(0xFF2EE66B)
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        androidx.compose.material3.Surface(
            shape = RoundedCornerShape(16.dp), color = androidx.compose.ui.graphics.Color(0xFF20262F),
            modifier = Modifier.fillMaxWidth(0.92f).widthIn(max = 760.dp),
        ) {
            BoxWithConstraintsInfo { wide ->
                val d = info?.first
                val poster: @Composable (Modifier) -> Unit = { m ->
                    Logo(info?.second, row.name, m.background(androidx.compose.ui.graphics.Color(0xFF2B3D5C), RoundedCornerShape(10.dp)),
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                }
                val text: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val year = d?.releaseDate?.take(4)?.takeIf { it.all(Char::isDigit) }
                        Text(row.name + (year?.let { " ($it)" } ?: ""), fontWeight = FontWeight.Bold, fontSize = 19.sp)
                        Text(
                            listOfNotNull(d?.genre, d?.duration, d?.rating?.let { "★ %.1f".format(it) }, vm.accountName(row.accountId)).joinToString(" · "),
                            fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            when {
                                info == null -> "Loading the page from your server…"
                                d?.plot.isNullOrBlank() -> "Your server has no synopsis for this title."
                                else -> d!!.plot!!
                            },
                            fontSize = 13.5.sp, lineHeight = 20.sp, maxLines = 10,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                        Text(
                            "Hidden because: ${row.reason}" + if (allowed) " · now allowed (exception)" else "",
                            fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFFFFE2A8),
                            modifier = Modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Color(0xFF2A2112), RoundedCornerShape(8.dp)).padding(horizontal = 9.dp, vertical = 6.dp),
                        )
                        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { if (!allowed) vm.toggleAgeException(row.exKey); onDismiss() }) { Text("☐ Allow it (show to the children)") }
                            OutlinedButton(onClick = { if (allowed) vm.toggleAgeException(row.exKey); onDismiss() }) { Text("Keep hidden", color = green) }
                            TextButton(onClick = onDismiss) { Text("Close") }
                        }
                    }
                }
                if (wide) Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    poster(Modifier.width(150.dp).height(220.dp)); Box(Modifier.weight(1f)) { text() }
                } else Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    poster(Modifier.fillMaxWidth().height(170.dp)); text()
                }
            }
        }
    }
}

@Composable
private fun BoxWithConstraintsInfo(content: @Composable (wide: Boolean) -> Unit) {
    androidx.compose.foundation.layout.BoxWithConstraints { content(maxWidth >= 560.dp) }
}


/** Files made by an earlier install of Nova are hidden by Android until "All files access" is allowed. */
@Composable
fun AllFilesNotice() {
    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R || com.nova.iptv.data.Folders.hasAllFilesAccess()) return
    val context = LocalContext.current
    Text(
        "Files saved by an earlier install of Nova are hidden by Android. Allow “All files access” once to see them all — or use “Other file…”.",
        fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFFFFD27A),
    )
    TextButton(onClick = {
        runCatching { context.startActivity(com.nova.iptv.data.Folders.allFilesAccessIntent(context).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Toast.makeText(context, "Open Android Settings › Apps › Nova IPTV › All files access", Toast.LENGTH_LONG).show() }
    }) { Text("🔓 Allow all files access") }
}


/** Settings › Players › ↗ External players: your order (▲▼ one place), show / hide in "Play with…", ask or always the 1st. */
@Composable
private fun ExternalPlayersCard() {
    val context = LocalContext.current
    val st = (context.applicationContext as com.nova.iptv.NovaApp).storage
    var version by remember { mutableStateOf(0) }
    val entries = remember(version) { com.nova.iptv.player.ExternalPlayer.entries(context) }
    var mode by remember { mutableStateOf(st.extMode) }
    SettingsCard("↗ External players", summary = entries.filter { it.visible }.joinToString(" · ") { it.app.label }.ifBlank { "none installed" }) {
        Hint("Your order (top = first in “Play with…”). ▲▼ move one place · the switch shows / hides an app. Downloaders (1DM…), file managers and browsers are hidden until you switch them on.")
        if (entries.isEmpty()) Hint("No app that plays videos is installed. Install VLC, MX Player or Just Player from the store.")
        var n = 0
        entries.forEachIndexed { i, e ->
            val number = if (e.visible) (++n).toString() else "–"
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(number, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(22.dp))
                Text(
                    e.app.label + (if (!e.player) "  (not a video player)" else "") + (if (i == 0 && e.visible) "  · default" else ""),
                    fontSize = 15.sp, modifier = Modifier.weight(1f),
                    color = if (e.visible) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SmallButton("▲", { com.nova.iptv.player.ExternalPlayer.move(context, e.app.packageName, -1); version++ })
                SmallButton("▼", { com.nova.iptv.player.ExternalPlayer.move(context, e.app.packageName, 1); version++ })
                androidx.compose.material3.Switch(
                    checked = e.visible,
                    onCheckedChange = { on -> com.nova.iptv.player.ExternalPlayer.setVisible(context, e, on); version++ },
                )
            }
        }
        Text("When I press ↗ External player", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("ask" to "Ask me (my list)", "first" to "Always the 1st one"), mode) { mode = it; st.extMode = it }
        Text("Where the external player gets the video", fontWeight = FontWeight.Medium)
        var bridge by remember { mutableStateOf(st.extBridge) }
        ChoiceRow(listOf("on" to "From Nova (one connection, Nova's buffer)", "off" to "Directly from the provider"), if (bridge) "on" else "off") { bridge = it == "on"; st.extBridge = bridge }
        Hint("From Nova: Nova downloads with its own buffer settings and gives the player a local address (this box only), so the player doesn't get stuck on a slow provider. Live TV in .ts and films are fed this way; HLS (.m3u8) lists use the direct link.")
    }
}


/** Settings › 🌙 Night mode (sound): the player's 🌙 button switches it on / off; these are its settings. */
@Composable
private fun NightModeCard() {
    val context = LocalContext.current
    val st = (context.applicationContext as com.nova.iptv.NovaApp).storage
    var strength by remember { mutableStateOf(st.nightStrength) }
    var ceiling by remember { mutableStateOf(st.nightCeiling) }
    var dialogue by remember { mutableStateOf(st.nightDialogue) }
    var speed by remember { mutableStateOf(st.nightSpeed) }
    var auto by remember { mutableStateOf(st.nightAuto) }
    var from by remember { mutableStateOf(st.nightFrom) }
    var to by remember { mutableStateOf(st.nightTo) }
    var scope by remember { mutableStateOf(st.nightScope) }
    fun hm(m: Int) = "%02d:%02d".format(m / 60, m % 60)
    SettingsCard("🌙 Night mode (sound)", summary = "${strength} · " + when (auto) { "always" -> "always on"; "hours" -> "${hm(from)}–${hm(to)}"; else -> "player button" }) {
        Hint("Keeps the sound at a calm, even level for watching with family: loud scenes softened, quiet voices lifted. " +
            "Switch it on / off from the player (🌙 button) — these are its settings. The picture is not changed.")
        Text("Strength", fontWeight = FontWeight.Medium)
        Hint("How much loud scenes are reduced.")
        ChoiceRow(listOf("light" to "Light", "medium" to "Medium", "strong" to "Strong"), strength) { strength = it; st.nightStrength = it }
        Text("Maximum loudness", fontWeight = FontWeight.Medium)
        Hint("Loud scenes never go above this ceiling.")
        ChoiceRow(listOf("high" to "High", "medium" to "Medium", "low" to "Low"), ceiling) { ceiling = it; st.nightCeiling = it }
        Text("Dialogue clarity", fontWeight = FontWeight.Medium)
        Hint("More weight on voices (5.1 films played on the TV's speakers).")
        ChoiceRow(listOf("off" to "Off", "on" to "On"), if (dialogue) "on" else "off") { dialogue = it == "on"; st.nightDialogue = dialogue }
        Text("Reaction speed", fontWeight = FontWeight.Medium)
        Hint("Smooth = natural · Fast = catches sudden bangs harder.")
        ChoiceRow(listOf("smooth" to "Smooth", "fast" to "Fast"), speed) { speed = it; st.nightSpeed = it }
        Text("Switch on automatically", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("never" to "Never", "always" to "Always", "hours" to "During hours"), auto) { auto = it; st.nightAuto = it }
        if (auto == "hours") {
            Hint("From")
            ChoiceRow(listOf(19, 20, 21, 22, 23).map { (it * 60).toString() to hm(it * 60) }, from.toString()) { from = it.toInt(); st.nightFrom = from }
            Hint("Until")
            ChoiceRow(listOf(5, 6, 7, 8, 9).map { (it * 60).toString() to hm(it * 60) }, to.toString()) { to = it.toInt(); st.nightTo = to }
        }
        Text("Applies to", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("all" to "Everything", "vod" to "Films & series", "live" to "Live TV"), scope) { scope = it; st.nightScope = it }
        Hint("Works with Nova's own sound decoding (the default). Not applied to Dolby / DTS sent untouched to a soundbar. The player's 🌙 button always wins for the video you are watching.")
    }
}


/** Settings › 🐈 CATWATCH: damaged parts of live TV stepped over at the next good key picture, before they play. */
@Composable
fun CatWatchCard() {
    val context = LocalContext.current
    val C = com.nova.iptv.player.CatWatch
    var on by remember { mutableStateOf(C.on(context)) }
    var note by remember { mutableStateOf(C.note(context)) }
    val today = remember { C.todayText(context) }
    SettingsCard("🐈 CATWATCH", summary = if (on) "On · $today" else "Off") {
        Hint("Checks the stored live video ahead of what you watch. A damaged part is skipped to the next good key picture " +
            "(usually 0.5–2 s) before the picture freezes. Nova never jumps to live while stored video remains.")
        Text("CATWATCH", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("on" to "On", "off" to "Off (default · switched off at every update)"), if (on) "on" else "off") { on = it == "on"; C.setOn(context, on) }
        Text("Show a small note when it skips", fontWeight = FontWeight.Medium)
        Hint("A note at the top right for 3 s: \"🐈 skipped 0.8 s (damaged part)\". Off by default — silent on the live picture either way.")
        ChoiceRow(listOf("yes" to "Yes", "no" to "No (default)"), if (note) "yes" else "no") { note = it == "yes"; C.setNote(context, note) }
        Hint("Today: $today")
    }
}

/** Settings › 5 📼 New engine: live TV saved behind the scenes as .ts parts and played from there (classic player look). */
@Composable
fun NewEngineCard() {
    val context = LocalContext.current
    val L = com.nova.iptv.download.LiveBuffer
    var keep by remember { mutableStateOf(L.keepMin(context)) }
    var place by remember { mutableStateOf(L.place(context)) }
    var start by remember { mutableStateOf(L.startMode(context)) }
    val keepTxt = if (keep >= 60) "${keep / 60} h" else "$keep min"
    SettingsCard("📼 New engine", summary = "Live TV · keeps $keepTxt") {
        EngineSwitch("new")
        Hint("Live TV plays as usual, but Nova keeps the channel you're watching on the box behind the scenes: a slow or broken " +
            "line never reaches the picture, and you can pause or rewind. Deleted when you change channel or leave with Back. " +
            "Nothing is shown as a recording.")
        Text("Keep the last", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("30" to "30 min", "60" to "60 min", "120" to "2 h", "240" to "4 h"), keep.toString()) {
            keep = it.toInt(); L.setKeepMin(context, keep)
        }
        Hint("How far you can pause or rewind, and how far behind live you can fall after stalls. Saved in 30-minute .ts files; older ones are deleted by themselves.")
        Text("Saved on", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("internal" to "Internal storage", "rec" to "Same as recordings"), place) { place = it; L.setPlace(context, it) }
        Text("Start a channel", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("fast" to "As soon as 4 s are saved", "steady" to "With a 15 s cushion (steadier)"), start) { start = it; L.setStartMode(context, it) }
        Hint("Channels sent only as HLS (.m3u8) and web links play with the simple direct player.")
    }
}

/** Settings › 6 🎬 Films & series save-ahead (New engine): the film is saved ahead of you on the box and played from there. */
@Composable
fun NewEngineFilmsCard() {
    val context = LocalContext.current
    val L = com.nova.iptv.download.LiveBuffer
    var mb by remember { mutableStateOf(L.filmMb(context)) }
    var keep by remember { mutableStateOf(L.filmKeep(context)) }
    val mbTxt = when { mb < 0 -> "whole film"; mb >= 1000 -> "${mb / 1000} GB"; else -> "$mb MB" }
    SettingsCard("🎬 Films & series save-ahead", summary = "$mbTxt · " + if (keep == "keep") "keep on close" else "delete on close") {
        Hint("While a film or episode plays, Nova saves it ahead of you on the box and the player reads from there, so short internet " +
            "drops never stop the picture. Used when the 📼 New engine is ON (with the Classic engine: section 10).")
        Text("Save ahead while watching", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("500" to "500 MB", "1000" to "1 GB", "2000" to "2 GB", "-1" to "Whole film"), mb.toString()) {
            mb = it.toInt(); L.setFilmMb(context, mb)
        }
        Hint("About ${if (mb < 0) "the whole film (as far as free space allows)" else "${(if (mb < 0) 0 else mb) * 8 / 5 / 60} min of an HD film"} ahead of you.")
        Text("When you close the film", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("delete" to "Delete the saved copy", "keep" to "Keep it in Downloads"), keep) { keep = it; L.setFilmKeep(context, it) }
        Hint(if (keep == "keep") "The film you leave is finished in Downloads (one connection), so you can watch it again without the internet."
            else "Nothing stays on the box after you leave the film.")
    }
}

/** Settings › ● Recording: background recording, its time limit, watching from it, free space and box restarts. */
@Composable
private fun RecordingCard() {
    val context = LocalContext.current
    val L = com.nova.iptv.download.LiveRec
    var hours by remember { mutableStateOf(L.hours(context)) }
    var fromRec by remember { mutableStateOf(L.fromRecording(context)) }
    var minGb by remember { mutableStateOf(L.minFreeGb(context)) }
    var partGb by remember { mutableStateOf(L.partGb(context)) }
    var boot by remember { mutableStateOf(L.continueAfterBoot(context)) }
    val free = remember { L.freeBytes(context) }
    val now by L.state.collectAsStateWithLifecycle()
    val freeText = if (free >= 0) " · ${L.size(free)} free" else ""
    SettingsCard("● Recording", summary = "Background · $hours h$freeText") {
        Hint("Recording continues in the background: when you change channel, watch films, go to the home screen, turn the TV off " +
            "or leave home. Open the channel or the recording to watch from the saved file.")
        Text("Record for", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("1" to "1 h", "2" to "2 h", "3" to "3 h", "4" to "4 h"), hours.toString()) { hours = it.toInt(); L.setHours(context, hours) }
        Hint("When the time is up you're asked \"Keep recording?\" (10 s). If nobody answers, the recording is stopped and saved.")
        Text("Watching a recording channel", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("rec" to "From the recording (no extra connection)", "live" to "Live stream"), if (fromRec) "rec" else "live") {
            fromRec = it == "rec"; L.setFromRecording(context, fromRec)
        }
        Text("Size of each recording file", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("1" to "1 GB", "2" to "2 GB", "4" to "4 GB", "8" to "8 GB"), partGb.toString()) { partGb = it.toInt(); L.setPartGb(context, partGb) }
        Hint("When a file is full the recording continues in a new file (… part 2, part 3 …) — nothing is lost — until the free space limit below or the recording time ends. A USB drive formatted FAT32 can't hold more than 3.8 GB per file.")
        Text("Stop when free space is below", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("1" to "1 GB", "2" to "2 GB", "5" to "5 GB"), minGb.toString()) { minGb = it.toInt(); L.setMinFreeGb(context, minGb) }
        Text("After a power cut / box restart", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("yes" to "Continue the recording", "no" to "Don't continue"), if (boot) "yes" else "no") {
            boot = it == "yes"; L.setContinueAfterBoot(context, boot)
        }
        val s = now
        Hint(
            (if (s != null) "Now: ● ${s.title} · ${L.words(s.seconds)} · ${L.size(s.bytes)} · ends ${L.hhmm(s.endsAt)}" +
                (if (s.gaps > 0) " · ${s.gaps} reconnection${if (s.gaps == 1) "" else "s"}" else "") + "  |  " else "") +
                "4 h ≈ 3.6 GB (SD) · 6 GB (HD)"
        )
    }
}


/** Settings › 🎧 Bluetooth sound sync: each sound device keeps its own correction, applied automatically. */
@Composable
private fun SoundSyncCard() {
    val context = LocalContext.current
    val S = com.nova.iptv.player.SoundSync
    var devices by remember { mutableStateOf(S.devices(context)) }
    val now = remember { S.device(context) }
    var safe by remember { mutableStateOf(S.safePath(context)) }
    val nowMs = devices[now] ?: 0
    SettingsCard("🎧 Bluetooth sound sync", summary = if (now == S.TV) "TV speakers ${S.label(nowMs)} · ${devices.size - 1} Bluetooth" else "$now ${S.label(nowMs)}") {
        Hint("Earbuds and Bluetooth speakers often play the sound late. Each device keeps its own correction, applied automatically " +
            "to every film and channel while it is connected. + = sound earlier (when voices come after the lips). " +
            "You can also adjust it while watching: 🔊 Sound sync button.")
        devices.forEach { (name, ms) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f)) {
                    Text((if (name == S.TV) "📺 " else "🎧 ") + name, fontWeight = FontWeight.Medium, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text((if (name == now) "● connected · " else "") + S.label(ms), fontSize = 12.sp,
                        color = if (ms != 0) Color(0xFF3DDC84) else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                fun set(v: Int) { S.setDeviceMs(context, name, v); devices = S.devices(context) }
                OutlinedButton(onClick = { set(ms - 25) }) { Text("− 25") }
                OutlinedButton(onClick = { set(ms + 25) }) { Text("+ 25") }
                OutlinedButton(onClick = { set(0) }) { Text("↺") }
                if (name != S.TV && name != now) OutlinedButton(onClick = { S.forget(context, name); devices = S.devices(context) }) { Text("✕") }
            }
        }
        Text("Safer sound path with Bluetooth", fontWeight = FontWeight.Medium)
        Hint("While Bluetooth sound is connected, Nova doesn't use tunneling / audio offload: the box can then report the earbuds' delay, and the correction above works.")
        ChoiceRow(listOf("on" to "On", "off" to "Off"), if (safe) "on" else "off") { safe = it == "on"; S.setSafePath(context, safe) }
    }
}


/** Settings › Players › ⬛ Hide picture: what one OK does while watching (fake "signal error" over the picture). */
@Composable
private fun HidePictureCard() {
    val context = LocalContext.current
    val st = (context.applicationContext as com.nova.iptv.NovaApp).storage
    var mode by remember { mutableStateOf(st.hideMode) }
    var secs by remember { mutableStateOf(st.hideSeconds) }
    SettingsCard("⬛ Hide picture", summary = when (mode) { "skip" -> "skip ahead"; "wait" -> "wait"; else -> "until OK" } + " · ${if (secs >= 60) "1 min" else "$secs s"}") {
        Hint("☰ Menu (only Menu) covers the picture with a fake “Video signal error” and turns the sound off; Menu again shows it. Change the key in Settings › Remote control.")
        Text("When I hide the picture", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("skip" to "Skip ahead", "wait" to "Wait", "stay" to "Until I press OK"), mode) { mode = it; st.hideMode = it }
        Hint(when (mode) {
            "skip" -> "Black for 2 s, then Nova jumps ahead by the rest of the hide time, so the scene passes quickly. Live TV: only inside what is stored ahead (a jump uses up part of your safety margin); with less stored, the black stays until the time has passed."
            "wait" -> "Black (sound off) until the hide time is over, then the picture and sound come back."
            else -> "Black (sound off) until you press OK."
        })
        if (mode != "stay") {
            Text("Hide time", fontWeight = FontWeight.Medium)
            ChoiceRow(listOf("15" to "15 s", "30" to "30 s", "60" to "1 min"), secs.toString()) { secs = it.toInt(); st.hideSeconds = secs }
        }
    }
}


/** 🔌 Nova connector: links Nova to the private relay so Claude can read the records and run fixed tests. */
@Composable
fun ConnectorCard() {
    val C = com.nova.iptv.data.NovaConnector
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val st by C.status.collectAsStateWithLifecycle()
    var on by remember { mutableStateOf(C.enabled) }
    var auto by remember { mutableStateOf(C.autoUpload) }
    var tests by remember { mutableStateOf(C.allowTests) }
    var rec by remember { mutableStateOf(C.sendRecord) }
    var rep by remember { mutableStateOf(C.sendReport) }
    var hl by remember { mutableStateOf(C.sendHealth) }
    var key by remember { mutableStateOf(C.key) }
    var show by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    val light = when (st.light) { "green" -> "🟢"; "yellow" -> "🟡"; "red" -> "🔴"; else -> "⚫" }
    SettingsCard("🔌 Nova connector", summary = "$light " + st.line) {
        Hint("Links this Nova to your private relay (${C.repo}) so Claude can read its records and run a few fixed tests. Off until you switch it on. Stream links, passwords, account names and IP addresses are removed before anything is sent.")
        ChoiceRow(listOf("on" to "Connector ON", "off" to "Off"), if (on) "on" else "off") { on = it == "on"; C.enabled = on }
        // 🔓 Claude access: 24 h, then it switches itself off. Off = every request is ignored.
        var accessLeft by remember { mutableStateOf(C.accessLeftMs()) }
        androidx.compose.runtime.LaunchedEffect(on) { while (true) { accessLeft = C.accessLeftMs(); kotlinx.coroutines.delay(1000) } }
        Text(if (accessLeft > 0) "🔓 Claude access" else "🔒 Claude access", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        ChoiceRow(listOf("on" to "ON for 24 h", "off" to "OFF"), if (accessLeft > 0) "on" else "off") { C.setAccess(it == "on" && on); accessLeft = C.accessLeftMs() }
        if (accessLeft > 0) {
            val sec = accessLeft / 1000
            Text("%d:%02d:%02d left — then it switches itself off".format(sec / 3600, (sec / 60) % 60, sec % 60), fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Hint("Claude can read the records now — no need to tap Send. Reading the records needs no box (a notice shows on the screen); playing a channel or any other test still asks first, and the default answer is No. Checked every 15 s while Nova is on screen.")
        } else {
            Hint("OFF: every request from Claude is ignored and nothing is read. Turn it on when you want me to look, it switches itself off after 24 h.")
        }
        Text("Relay key (a GitHub token limited to the one relay repo; kept on this device only)", fontSize = 13.sp)
        OutlinedTextField(
            value = key, onValueChange = { key = it; C.key = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { show = !show }) { Text(if (show) "🙈 Hide" else "👁 Show") }
            OutlinedButton(onClick = { key = ""; C.key = "" }) { Text("🗑 Forget key") }
        }
        Text("Records", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        ChoiceRow(listOf("on" to "Send automatically (every hour + on a problem)", "off" to "Only when I tap Send now"), if (auto) "on" else "off") { auto = it == "on"; C.autoUpload = auto }
        ChoiceRow(listOf("on" to "☑ 7-day record", "off" to "☐ 7-day record"), if (rec) "on" else "off") { rec = it == "on"; C.sendRecord = rec }
        ChoiceRow(listOf("on" to "☑ Playback report", "off" to "☐ Playback report"), if (rep) "on" else "off") { rep = it == "on"; C.sendReport = rep }
        ChoiceRow(listOf("on" to "☑ Health log", "off" to "☐ Health log"), if (hl) "on" else "off") { hl = it == "on"; C.sendHealth = hl }
        Button(onClick = { msg = "Sending…"; scope.launch { val r = C.upload("sent by you"); msg = if (r.isEmpty()) "✔ Sent" else "⚠ $r" } }, enabled = on && key.isNotBlank()) { Text("⬆ Send now") }
        if (msg.isNotBlank()) Text(msg, fontSize = 13.sp)
        Text("Tests from Claude", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        ChoiceRow(listOf("on" to "Allow fixed tests", "off" to "Never"), if (tests) "on" else "off") { tests = it == "on"; C.allowTests = tests }
        Hint("Allowed: play a live channel for a few minutes and report · send the records now · check which paired Nova devices answer. Never: read your files, change settings or run anything else. Each test shows a popup first (Accept / Decline; no answer = Decline). Requests are checked only while Nova is open.")
        st.waiting?.let { Text("🟡 Waiting for your answer: $it", fontSize = 13.sp) }
    }
}

/** 🔊 First-choice audio language (French by default). */
@Composable
private fun AudioFirstCard() {
    val ctx = LocalContext.current
    val st = (ctx.applicationContext as com.nova.iptv.NovaApp).storage
    var v by remember { mutableStateOf(st.audioFirst) }
    SettingsCard("🔊 First-choice audio language", summary = if (v == "fr") "French" else "The video's own default") {
        ChoiceRow(listOf("fr" to "French first", "orig" to "Video's default"), v) { v = it; st.audioFirst = it }
        Hint("When a video has several sound tracks, Nova starts with the French one (found by its language tag, or by a name like FR / French / Français / VF). Without a French track the default plays. A track you pick by hand holds for that video only. External players (VLC…) choose their own.")
    }
}

/** 🔗 Paired devices: Nova devices that can send to each other (paired once with a code); every item asks first. */
@Composable
private fun ReceiveFromPhonesCard() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(com.nova.iptv.data.Cast.receiving) }
    var devices by remember { mutableStateOf(com.nova.iptv.data.Cast.pairedDevices()) }
    SettingsCard("🔗 Paired devices & receiving", summary = (if (on) "On" else "Off") + " · name “Nova · ${com.nova.iptv.data.LocalShare.deviceName(ctx)}”") {
        Hint("Nova on any of your devices (TV box, phone, tablet) can send a link to another paired Nova: play it, download and play it, or only download it. The sender decides; this device only says Accept or Decline — every time. Only the link is sent, never the video. The first time, one device shows a 4-digit code to type on the other; after that each can send to the other.")
        Text("Receive from my paired devices", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("on" to "On", "off" to "Off"), if (on) "on" else "off") { on = it == "on"; com.nova.iptv.data.Cast.receiving = on }
        Text(if (devices.isEmpty()) "No device paired yet" else "Paired devices:", fontSize = 13.sp)
        devices.forEach { (id, name) ->
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("🔗 $name", modifier = Modifier.weight(1f), fontSize = 14.sp)
                OutlinedButton(onClick = { com.nova.iptv.data.Cast.forget(id); devices = com.nova.iptv.data.Cast.pairedDevices() }) { Text("Forget") }
            }
        }
        if (devices.size > 1) OutlinedButton(onClick = { com.nova.iptv.data.Cast.forgetPhones(); devices = emptyList() }) { Text("Forget all paired devices") }
        Hint("To pair a new device: open any film or channel there → 📤 Send to a device → choose this device.")
        var dlna by remember { mutableStateOf(com.nova.iptv.data.Dlna.mode) }
        Text("DLNA apps (BubbleUPnP, Web Video Caster, gallery “cast”…)", fontWeight = FontWeight.Medium)
        Hint("This device appears as “${com.nova.iptv.data.Dlna.friendlyName()}” in DLNA cast apps on any phone of this Wi-Fi. “Ask me first” shows a popup that plays after 10 s unless you refuse.")
        ChoiceRow(listOf("ask" to "Ask me first (10 s)", "direct" to "Play directly", "off" to "Off"), dlna) { dlna = it; com.nova.iptv.data.Dlna.mode = it }
        Hint("Works while Nova is open, or always if “Open Nova when the box starts” is on with “Display over other apps” allowed.")
    }
}

/** 📺 Casting (sending) to a TV that isn't Nova — DLNA/UPnP renderers and Chromecast devices, found under
 * 📤 Send to a device → "Other TVs on this Wi-Fi". Both settings here only affect that path, never the
 * Nova-to-Nova "paired devices" casting above. */
@Composable
private fun CastToOtherTvCard() {
    val ctx = LocalContext.current
    val st = (ctx.applicationContext as com.nova.iptv.NovaApp).storage
    var awake by remember { mutableStateOf(st.castKeepAwake) }
    var dlnaHdr by remember { mutableStateOf(st.castDlnaHeaders) }
    var battery by remember { mutableStateOf(com.nova.iptv.data.Rights.allowed(ctx, "battery")) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) battery = com.nova.iptv.data.Rights.allowed(ctx, "battery") }
        lifecycle.lifecycle.addObserver(obs)
        onDispose { lifecycle.lifecycle.removeObserver(obs) }
    }
    SettingsCard("📺 Casting to other TVs", summary = (if (awake) "Keep awake: On" else "Keep awake: Off") + " · DLNA headers: " + (if (dlnaHdr) "On" else "Off")) {
        Text("Keep the phone fully serving the cast", fontWeight = FontWeight.Medium)
        Hint("The screen can still lock — a foreground service (small notification) with a full-performance Wi-Fi lock and a wake lock together keep the small server feeding the TV from being frozen, Wi-Fi-throttled or killed once the phone locks or Nova goes to the background. Stops itself a while after the TV stops reading. On by default; turning it off may make a long cast (a live match, a film) stop partway once the phone sleeps.")
        ChoiceRow(listOf("on" to "On (default)", "off" to "Off"), if (awake) "on" else "off") { awake = it == "on"; st.castKeepAwake = awake }
        Text("DLNA streaming headers", fontWeight = FontWeight.Medium)
        Hint("Extra headers some DLNA TVs (Samsung's own app included) expect on a never-ending live feed. On by default and harmless to a TV that ignores them; only turn this off if a specific TV behaves worse with it on.")
        ChoiceRow(listOf("on" to "On (default)", "off" to "Off"), if (dlnaHdr) "on" else "off") { dlnaHdr = it == "on"; st.castDlnaHeaders = dlnaHdr }
        Text("Battery optimisation for Nova", fontWeight = FontWeight.Medium)
        Hint("On some phones (Samsung's own battery manager included) even a foreground service can still be killed in the background unless Nova itself is exempted from battery optimisation. The two settings above already do most of the work; this is the last piece some phones also need for a long cast to never drop.")
        if (battery) Text("✔ Nova is already exempted", fontSize = 13.sp, color = Color(0xFF9FB3E0))
        else OutlinedButton(onClick = { com.nova.iptv.data.Rights.open(ctx, "battery") }) { Text("Exempt Nova from battery optimisation") }
    }
}


/** 🗗 Floating window: a 🗗 button on the player controls (Live TV, Films and Series alike) puts the video in a
 * true floating window on top of other apps (Android's own Picture-in-Picture) — freely resizable by dragging a
 * corner, closed by swiping it away or tapping back into Nova. Off by default: the button only appears once this
 * is turned on. Needs Android 8.0 or newer; the toggle and button are hidden entirely on an older box/phone. */
@Composable
private fun FloatingWindowCard() {
    val ctx = LocalContext.current
    val st = (ctx.applicationContext as com.nova.iptv.NovaApp).storage
    var on by remember { mutableStateOf(st.floatingWindow) }
    if (android.os.Build.VERSION.SDK_INT < 26) return
    SettingsCard("🗗 Floating window", summary = if (on) "On" else "Off (default)") {
        Text("Show a floating-window button while watching", fontWeight = FontWeight.Medium)
        Hint("Adds a 🗗 button to the player controls. Tapping it puts the video in a small window that floats on top of your other apps, resizable by dragging a corner — keep watching while you do something else. Works for Live TV, Films and Series alike. Off by default.")
        ChoiceRow(listOf("off" to "Off (default)", "on" to "On"), if (on) "on" else "off") { on = it == "on"; st.floatingWindow = on }
    }
}

/** 📱 Phone orientation of the player: follow the phone (default), start upright, or landscape only. */
@Composable
private fun PhoneOrientationPart(vm: MainViewModel) {
    val st = vm.appStorage
    var mode by remember { mutableStateOf(st.phoneOrientation) }
    Text("📱 Phone orientation", fontWeight = FontWeight.Medium)
    run {
        Hint("Phones only — the TV box and tablets stay landscape. The video never stops when it turns. Upright: the video on top, the info and buttons under it (live TV: the channel list below).")
        ChoiceRow(listOf("follow" to "Follow the phone", "portrait" to "Start in portrait", "landscape" to "Landscape only"), mode) { mode = it; st.phoneOrientation = it }
        Hint("Follow the phone = upright or sideways like the phone (uses the phone's auto-rotate switch). The ⟲ Rotate button in the player always switches by hand.")
    }
}


/** ⚡ Speed test: a film of your account downloaded for 15 s (not shown), with or without VPN; results ranked. */
@Composable
private fun SpeedTestPart(vm: MainViewModel) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as com.nova.iptv.NovaApp
    remember { com.nova.iptv.data.SpeedTest.init(ctx) }
    val results by com.nova.iptv.data.SpeedTest.results.collectAsStateWithLifecycle()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(-1) }
    var vpnOn by remember { mutableStateOf(com.nova.iptv.player.Vpn.isActive(ctx)) }
    val target = remember { vm.speedTestTarget() }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) vpnOn = com.nova.iptv.player.Vpn.isActive(ctx) }
        lifecycle.lifecycle.addObserver(obs)
        onDispose { lifecycle.lifecycle.removeObserver(obs) }
    }
    val time = remember { java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.ENGLISH) }
    Text("⚡ Speed test", fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
    run {
        Hint("Nova downloads a film of your account for 15 s (nothing is shown or kept) and measures the real speed — with or without a VPN. To compare VPN servers, change the server in your VPN app, come back and test again.")
        Text(if (vpnOn) "🔒 VPN connected" else "⚠ No VPN", fontWeight = FontWeight.Bold,
            color = if (vpnOn) MaterialTheme.colorScheme.primary else Color(0xFFFFD27A))
        Text(target?.let { "Film used for the test: ${it.title}" } ?: "Watch a film once (or add one to Favorites) — the test uses it.", fontSize = 12.sp)
        TvTextField(name, { name = it }, singleLine = true, label = { Text("Name (optional), e.g. France #12") }, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.material3.Button(onClick = {
                val t = target ?: return@Button
                if (running >= 0) return@Button
                running = 0
                vpnOn = com.nova.iptv.player.Vpn.isActive(ctx)
                scope.launch {
                    com.nova.iptv.data.SpeedTest.run(app.http, app.storage.userAgent, t.url, name.trim(), vpnOn) { running = it }
                    running = -1
                }
            }, enabled = target != null && running < 0) { Text(if (running >= 0) "Testing… ${running} s" else "▶ Test (15 s)") }
            OutlinedButton(onClick = { com.nova.iptv.player.Vpn.pickApp(ctx) }) { Text("🔒 Open my VPN app") }
        }
        if (running >= 0) androidx.compose.material3.LinearProgressIndicator(progress = { running / 15f }, modifier = Modifier.fillMaxWidth())
        val ranked = remember(results) { com.nova.iptv.data.SpeedTest.ranked() }
        if (ranked.isNotEmpty()) {
            Text("Results — best first", fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 6.dp))
            val best = ranked.firstOrNull { it.error == null }
            ranked.forEach { r ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text((if (r == best) "🏆 " else "") + r.name + if (r.vpn) "" else " · no VPN", fontWeight = if (r == best) FontWeight.Bold else FontWeight.Normal,
                            color = if (r.error != null) Color(0xFFFFB4A8) else if (r == best) MaterialTheme.colorScheme.primary else Color.Unspecified)
                        Text(
                            (r.error?.let { "✗ $it" } ?: ("%.1f Mbit/s".format(r.mbps) + " · start %.1f s".format(r.startMs / 1000.0))) + " · " + time.format(java.util.Date(r.at)),
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    androidx.compose.material3.TextButton(onClick = { com.nova.iptv.data.SpeedTest.remove(r) }) { Text("🗑") }
                }
            }
            Hint("A film needs about 4–8 Mbit/s (HD), 15+ Mbit/s (4K). Keep the fastest one for films in your VPN app.")
            OutlinedButton(onClick = { com.nova.iptv.data.SpeedTest.clear() }) { Text("Clear results") }
        }
    }
}


// =============================================================================== PERMISSIONS & START-UP

@Composable
fun PermissionsSettings(vm: MainViewModel) {
    val ctx = LocalContext.current
    val st = vm.appStorage
    var tick by remember { mutableStateOf(0) }
    var guided by remember { mutableStateOf(false) }
    var boot by remember { mutableStateOf(st.startOnBoot) }
    var vpnMode by remember { mutableStateOf(st.vpnMode) }
    var vpnPkg by remember { mutableStateOf(st.vpnPkg) }
    var pickVpn by remember { mutableStateOf(false) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    // Back from an Android screen: re-check; in the guided flow the next missing right opens by itself.
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                tick++
                if (guided) {
                    val next = com.nova.iptv.data.Rights.missing(ctx).firstOrNull()
                    if (next == null) { guided = false; Toast.makeText(ctx, "✓ All permissions allowed", Toast.LENGTH_LONG).show() }
                    else com.nova.iptv.data.Rights.open(ctx, next.id)
                }
            }
        }
        lifecycle.lifecycle.addObserver(obs)
        onDispose { lifecycle.lifecycle.removeObserver(obs) }
    }
    val missing = remember(tick) { com.nova.iptv.data.Rights.missing(ctx) }
    SettingsCard("🔑 Permissions & start-up", summary = if (missing.isEmpty()) "all allowed" else "${missing.size} missing") {
        Hint("Nova works best with all of these allowed. Each button opens the exact Android screen; on it select Nova IPTV and switch it on, then press Back.")
        if (missing.isNotEmpty()) OutlinedButton(onClick = {
            guided = true
            com.nova.iptv.data.Rights.open(ctx, missing.first().id)
        }) { Text("▶ Allow all, step by step (${missing.size})") }
        com.nova.iptv.data.Rights.all.forEach { r ->
            val ok = com.nova.iptv.data.Rights.allowed(ctx, r.id).also { tick }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (ok) "✓" else "✕", color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                Column(Modifier.weight(1f)) {
                    Text(r.title, fontWeight = FontWeight.Medium)
                    Text(r.why, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!ok) SmallButton("Allow", { if (!com.nova.iptv.data.Rights.open(ctx, r.id)) Toast.makeText(ctx, "Open Android Settings › Apps › Nova IPTV", Toast.LENGTH_LONG).show() })
            }
        }
        Text("🚀 Start with the box", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        Text("Open Nova when the box starts", fontWeight = FontWeight.Medium)
        ChoiceRow(listOf("off" to "Off", "on" to "On"), if (boot) "on" else "off") {
            boot = it == "on"; st.startOnBoot = boot
            if (boot && !com.nova.iptv.data.Rights.allowed(ctx, "overlay")) com.nova.iptv.data.Rights.open(ctx, "overlay")
        }
        Text("VPN at start", fontWeight = FontWeight.Medium)
        ChoiceRow(
            listOf("off" to "Off", "open" to "VPN app first, then Nova", "warn" to "Only warn me"),
            vpnMode,
        ) { vpnMode = it; st.vpnMode = it }
        Hint("Android doesn't let Nova press “Connect” in another VPN app. “VPN app first”: at a box start Nova opens your VPN app, waits up to 30 s until the VPN is up, then returns to Nova — this works if your VPN app connects by itself when opened (check its own auto-connect and battery “no restrictions”). “Only warn me”: a popup with “Open VPN app”.")
        if (vpnMode != "off") {
            val names = remember(tick) { com.nova.iptv.player.Vpn.allVpnApps(ctx) }
            val cur = names.firstOrNull { it.first == vpnPkg }?.second ?: names.firstOrNull()?.second ?: "none found"
            OutlinedButton(onClick = { pickVpn = true }) { Text("🔒 VPN app: $cur  ▸") }
        }
        Text("Last box start: " + com.nova.iptv.data.BootInfo.get(ctx).also { tick }, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (pickVpn) {
            val apps = com.nova.iptv.player.Vpn.allVpnApps(ctx)
            AlertDialog(
                onDismissRequest = { pickVpn = false },
                title = { Text("VPN app to open at start") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (apps.isEmpty()) Text("No VPN app found on this device.")
                        apps.forEach { (pkg, name) -> OutlinedButton(onClick = { vpnPkg = pkg; st.vpnPkg = pkg; pickVpn = false }) { Text("🔒 $name") } }
                    }
                },
                confirmButton = { TextButton(onClick = { pickVpn = false }) { Text("Close") } },
            )
        }
    }
}

