package pro.translate.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import android.content.pm.ActivityInfo
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalContext
import android.content.res.Configuration
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import pro.translate.app.AppViewModel
import pro.translate.app.Languages
import pro.translate.app.SpeechListener

private val ThemColor = Color(0xFF2E7D5B)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DialogueScreen(vm: AppViewModel) {
    val ctx = LocalContext.current
    val listener = remember { SpeechListener(ctx) }
    var listening by remember { mutableStateOf<Boolean?>(null) } // side being heard: true = me
    var ready by remember { mutableStateOf(false) }
    var partial by remember { mutableStateOf("") }
    var level by remember { mutableFloatStateOf(0f) }
    var pendingSide by remember { mutableStateOf<Boolean?>(null) }
    var picker by remember { mutableStateOf<Boolean?>(null) }
    var convo by remember { mutableStateOf(false) } // auto turns running
    var misses by remember { mutableIntStateOf(0) }
    LaunchedEffect(vm.dMe, vm.dThem) { vm.warmUp(vm.dMe, vm.dThem); vm.warmUp(vm.dThem, vm.dMe) }

    DisposableEffect(Unit) { onDispose { listener.stop(); vm.speaker.stop(); vm.dClearLive() } }
    StopWhenBackgrounded { listener.stop(); vm.speaker.stop(); listening = null; partial = ""; level = 0f; convo = false; vm.dClearLive() }
    // Auto-rotate button: follow the phone's sensor in Dialogue, even with the system rotation lock on.
    val activity = ctx.findActivity()
    DisposableEffect(vm.dRotate) {
        activity?.requestedOrientation = if (vm.dRotate) ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    LaunchedEffect(Unit) { vm.refreshModels() }

    // Fallback: the system voice dialog when SpeechRecognizer isn't available.
    val dialogVoice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val t = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        val side = pendingSide; pendingSide = null
        if (!t.isNullOrBlank() && side != null) vm.dSend(side, t)
    }

    fun listen(mine: Boolean) {
        vm.speaker.stop()
        val lang = if (mine) vm.dMe else vm.dThem
        if (!listener.available()) {
            pendingSide = mine
            try {
                dialogVoice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, SpeechListener.speechTag(lang)))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(ctx, "Нет сервиса распознавания речи — установите приложение Google", Toast.LENGTH_LONG).show()
            }
            return
        }
        listening = mine; ready = false; partial = ""
        vm.configure(listener)
        listener.start(lang,
            onReady = { ready = true },
            onLevel = { level = it },
            onPartial = { partial = it; if (it.isBlank()) vm.dClearLive() else vm.dPartial(mine, it) },
            onFinal = { t ->
                listening = null; partial = ""; level = 0f; misses = 0
                vm.dSend(mine, t) { if (convo && vm.dAutoTurn) listen(!mine) else convo = false }
            },
            onError = { e ->
                listening = null; partial = ""; level = 0f; vm.dClearLive()
                val silent = e == "Ничего не расслышал"
                if (convo && vm.dAutoTurn && silent && ++misses < 3) listen(mine)
                else { convo = false; misses = 0; if (!silent || !vm.dAutoTurn) Toast.makeText(ctx, e, Toast.LENGTH_SHORT).show() }
            })
    }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val side = pendingSide; pendingSide = null
        if (ok && side != null) listen(side)
        else if (!ok) Toast.makeText(ctx, "Без микрофона можно писать текстом", Toast.LENGTH_SHORT).show()
    }

    fun onMic(mine: Boolean) {
        if (listening == mine) {
            if (partial.isBlank()) { convo = false; listener.stop(); listening = null; vm.dClearLive() } // nothing said: stop
            else listener.finishNow() // second tap = done, translate now
            return
        }
        convo = vm.dAutoTurn
        if (listening != null) { listener.stop(); listening = null; partial = "" }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingSide = mine; micPermission.launch(Manifest.permission.RECORD_AUDIO); return
        }
        listen(mine)
    }

    var focused by remember { mutableStateOf<Boolean?>(null) }
    val imeOpen = WindowInsets.isImeVisible

    @Composable
    fun Side(mine: Boolean, modifier: Modifier) = DialoguePanel(
        vm = vm, mine = mine, modifier = modifier,
        listening = listening == mine, ready = ready, partial = if (listening == mine) partial else "",
        liveTranslation = if (vm.dLiveMine == !mine) vm.dLiveTr else "",
        level = if (listening == mine) level else 0f,
        onMic = { onMic(mine) }, onPickLang = { picker = mine },
        onErase = { listener.erase() },
        onFocus = { f -> if (f) focused = mine else if (focused == mine) focused = null }
    )
    // keyboard open: the half you type in gets most of the space, the other one shrinks
    fun w(mine: Boolean) = if (imeOpen && focused != null) (if (focused == mine) 1f else 0.4f) else 1f

    // Auto-rotate: portrait = top/bottom, landscape = left/right. The button overrides it
    // until the phone is turned again.
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var lastLandscape by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(landscape) }
    LaunchedEffect(landscape) { if (landscape != lastLandscape) { lastLandscape = landscape; vm.resetSplitToAuto() } }
    val split = vm.dManual ?: if (landscape) "horizontal" else "vertical"
    val vertical = split == "vertical"
    val flip = if (vertical) vm.dFlipV else vm.dFlipH
    val themMod = Modifier.graphicsLayer { if (flip) rotationZ = 180f }
    if (vertical) {
        Column(Modifier.fillMaxSize().imePadding().padding(8.dp)) {
            Side(false, themMod.weight(w(false)).fillMaxWidth())
            if (!imeOpen) ControlBar(vm, horizontal = true, split = split, flip = flip) else Spacer(Modifier.height(8.dp))
            Side(true, Modifier.weight(w(true)).fillMaxWidth())
        }
    } else {
        Row(Modifier.fillMaxSize().imePadding().padding(8.dp)) {
            Side(true, Modifier.weight(1f).fillMaxHeight())
            ControlBar(vm, horizontal = false, split = split, flip = flip)
            Side(false, themMod.weight(1f).fillMaxHeight())
        }
    }

    picker?.let { mine ->
        LanguagePicker(if (mine) vm.dMe else vm.dThem, false, vm.downloaded,
            { vm.setDLang(mine, it); picker = null }, { picker = null })
    }
}

@Composable
private fun ControlBar(vm: AppViewModel, horizontal: Boolean, split: String, flip: Boolean) {
    val ctx2 = LocalContext.current
    val items: List<Triple<androidx.compose.ui.graphics.vector.ImageVector, String, () -> Unit>> = listOf(
        Triple(if (vm.dRotate) Icons.Default.ScreenRotation else Icons.Default.ScreenLockRotation, "Автоповорот", vm::toggleRotate),
        Triple(if (split == "vertical") Icons.Default.ViewColumn else Icons.Default.ViewAgenda,
            if (split == "vertical") "Лево / право" else "Верх / низ") { vm.toggleSplit(split) },
        Triple(Icons.Default.Flip, "Развернуть собеседника") { vm.toggleFlip(split == "vertical") },
        Triple(Icons.Default.SwapHoriz, "Поменять языки", vm::swapDLangs),
        Triple(if (vm.dAutoSpeak) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
            "Автоозвучка", vm::toggleAutoSpeak),
        Triple(Icons.Default.Autorenew, "Автоочередь", vm::toggleAutoTurn),
        Triple(Icons.AutoMirrored.Filled.Undo, "Стереть последнюю фразу", vm::dDeleteLast),
        Triple(Icons.Default.DeleteSweep, "Очистить", vm::clearDialogue),
    )
    val content: @Composable () -> Unit = {
        items.forEach { (icon, desc, action) ->
            IconButton(onClick = {
                action()
                if (desc == "Автоповорот") android.widget.Toast.makeText(ctx2,
                    if (!vm.dRotate) "Автоповорот выключен" else "Автоповорот: поверните телефон — лево/право", android.widget.Toast.LENGTH_SHORT).show()
            }, Modifier.size(44.dp)) {
                Icon(icon, desc, tint = if ((desc == "Развернуть собеседника" && flip) || (desc == "Автоочередь" && vm.dAutoTurn) || (desc == "Автоповорот" && vm.dRotate)) Accent
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (horizontal) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
        Arrangement.SpaceEvenly, Alignment.CenterVertically) { content() }
    else Column(Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(horizontal = 2.dp),
        Arrangement.SpaceEvenly, Alignment.CenterHorizontally) { content() }
}

@Composable
private fun DialoguePanel(
    vm: AppViewModel, mine: Boolean, modifier: Modifier,
    listening: Boolean, ready: Boolean, partial: String, liveTranslation: String, level: Float,
    onMic: () -> Unit, onPickLang: () -> Unit, onErase: () -> Unit, onFocus: (Boolean) -> Unit,
) {
    val color = if (mine) Accent else ThemColor
    val lang = if (mine) vm.dMe else vm.dThem
    val otherLang = if (mine) vm.dThem else vm.dMe
    var text by remember { mutableStateOf("") }
    val state = rememberLazyListState()
    val msgs = vm.dMsgs
    LaunchedEffect(msgs.size, msgs.lastOrNull()?.translated, partial, liveTranslation) {
        val n = msgs.size + (if (partial.isNotEmpty() || liveTranslation.isNotEmpty()) 1 else 0)
        if (n > 0) state.animateScrollToItem(n - 1)
    }

    val shape = RoundedCornerShape(22.dp)
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, shape)) {
        // voice waves rise from the bottom of the half that is speaking (behind the content)
        VoiceWaves(listening && ready, level, color, Modifier.fillMaxWidth().fillMaxHeight(0.5f)
            .align(Alignment.BottomCenter).clip(shape))
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(8.dp))
                Text(if (mine) "Вы" else "Собеседник", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                AssistChip(onClick = onPickLang, label = { Text(Languages.displayName(lang), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingIcon = { Icon(Icons.Default.ArrowDropDown, null) })
            }

            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = state, contentPadding = PaddingValues(10.dp)) {
                if (msgs.isEmpty() && partial.isEmpty() && liveTranslation.isEmpty()) item {
                    Text(if (mine) "Нажмите микрофон и говорите. Ваш язык: ${Languages.displayName(lang)}"
                        else "Нажмите микрофон — говорит собеседник. Его язык: ${Languages.displayName(lang)}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(8.dp))
                }
                items(msgs, key = { it.id }) { m ->
                    val own = m.mine == mine
                    // Own phrase: what I said. The other side's phrase: its translation into my language.
                    val main = if (own) m.original else (m.translated ?: if (m.failed) "⚠ не удалось перевести" else "…")
                    val sub = if (own) (m.translated?.let { "→ $it" } ?: if (m.failed) "⚠ нет перевода — нажмите, чтобы повторить" else "перевожу…") else m.original
                    Bubble(main, sub, own, if (m.mine) Accent else ThemColor) {
                        when {
                            m.failed -> vm.dRetry(m)
                            own -> m.translated?.let { vm.speaker.speak(it, Languages.locale(otherLang)) }
                            else -> m.translated?.let { vm.speaker.speak(it, Languages.locale(lang)) }
                        }
                    }
                }
                if (liveTranslation.isNotEmpty()) item("live") {
                    // the other person is speaking: their words, already in my language
                    Text(liveTranslation, Modifier.fillMaxWidth().padding(8.dp), fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge)
                }
                if (partial.isNotEmpty()) item("partial") {
                    Text(partial, Modifier.fillMaxWidth().padding(8.dp), fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleMedium)
                }
            }

            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (listening) {
                    // erase what was heard and keep listening
                    FilledTonalIconButton(onClick = onErase, Modifier.size(56.dp), shape = RoundedCornerShape(16.dp)) {
                        Icon(Icons.AutoMirrored.Filled.Backspace, "Стереть")
                    }
                    Spacer(Modifier.width(8.dp))
                    StopBar(onMic, Modifier.weight(1f))
                }
                else OutlinedTextField(text, { text = it }, Modifier.weight(1f).onFocusChanged { onFocus(it.isFocused) },
                    singleLine = true, placeholder = { Text("Текст…") }, shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { vm.dSend(mine, text); text = "" }),
                    trailingIcon = {
                        if (text.isNotBlank()) IconButton({ vm.dSend(mine, text); text = "" }) {
                            Icon(Icons.AutoMirrored.Filled.Send, "Отправить", tint = color)
                        }
                    })
                Spacer(Modifier.width(12.dp))
                MicButton(listening, ready, level, bump = partial, color = color, onClick = onMic)
            }
        }
    }
}

@Composable
private fun Bubble(main: String, sub: String, own: Boolean, color: Color, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = if (own) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(Modifier.fillMaxWidth(0.88f).clip(RoundedCornerShape(18.dp))
            .background(if (own) color.copy(alpha = 0.22f) else MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(main, style = if (own) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.titleLarge)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun android.content.Context.findActivity(): android.app.Activity? {
    var c: android.content.Context? = this
    while (c is android.content.ContextWrapper) { if (c is android.app.Activity) return c; c = c.baseContext }
    return null
}
