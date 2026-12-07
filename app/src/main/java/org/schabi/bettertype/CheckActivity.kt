package org.schabi.bettertype

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.UserDictionary
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.languagetool.rules.ITSIssueType
import org.languagetool.rules.RuleMatch
import org.schabi.bettertype.ui.theme.BetterTypeTheme
import java.util.Locale

/**
 * Opened from the text selection menu ("Check") or the share menu: the text in an editor that marks LanguageTool's
 * findings. Runs in the engine process, so it uses the languages the spell checker already has loaded.
 */
class CheckActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        KeepAliveService.start(this)
        val original = when (intent.action) {
            Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            else -> null // opened from the launcher
        }?.toString().orEmpty()
        // Only an editable selection can be replaced. Shared text, read-only selections (a web page, a received
        // message) and text written after opening the app can only be shared on.
        val shareOnly = intent.action != Intent.ACTION_PROCESS_TEXT ||
            intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
        // The keep-alive notification shows how far the languages have loaded; this is the app's start screen now.
        if (intent.action == Intent.ACTION_MAIN && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        setContent {
            BetterTypeTheme {
                CheckScreen(
                    original, shareOnly,
                    // Only the "Check" menu item returns to an app; from the launcher or share menu, Back is enough.
                    onCancel = if (intent.action == Intent.ACTION_PROCESS_TEXT) ::finish else null,
                    onSettings = { startActivity(Intent(this, MainActivity::class.java)) },
                ) { text ->
                    if (shareOnly) {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                        // Better Type itself is a share target now; don't offer it for its own result.
                        val chooser = Intent.createChooser(send, null)
                            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this, CheckActivity::class.java)))
                        startActivity(chooser)
                    } else {
                        setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, text))
                        finish()
                    }
                }
            }
        }
    }
}

private enum class Progress(val label: Int) {
    Loading(R.string.loading_engine),
    Checking(R.string.checking),
}

private enum class Kind(val color: Color) {
    // LanguageTool's colors: red for spelling, amber for grammar, blue for style.
    Spelling(Color(0xFFE5484D)),
    Grammar(Color(0xFFF5A623)),
    Style(Color(0xFF3D8AF7)),
}

private data class Issue(
    val from: Int,
    val to: Int,
    val kind: Kind,
    val title: String,
    val message: String,
    val suggestions: List<String>,
    val ruleId: String,
)

private val STYLE_TYPES = setOf(ITSIssueType.Style, ITSIssueType.Register, ITSIssueType.LocaleViolation)

private fun RuleMatch.toIssue(spellers: Set<String>): Issue {
    val kind = when {
        rule.id in spellers || type == RuleMatch.Type.UnknownWord || rule.locQualityIssueType == ITSIssueType.Misspelling -> Kind.Spelling
        rule.locQualityIssueType in STYLE_TYPES -> Kind.Style
        else -> Kind.Grammar
    }
    val title = shortMessage?.takeIf { it.isNotBlank() } ?: rule.description.orEmpty()
    return Issue(fromPos, toPos, kind, title, message, suggestedReplacements.filter { it.isNotEmpty() }.take(5), rule.id)
}

/** Keeps the issues an edit didn't touch, moved along with the text, until the next check replaces them. */
private fun shift(issues: List<Issue>, old: String, new: String): List<Issue> {
    val prefix = old.commonPrefixWith(new).length
    val suffix = old.commonSuffixWith(new).length.coerceAtMost(minOf(old.length, new.length) - prefix)
    val oldEnd = old.length - suffix
    val delta = new.length - old.length
    return issues.mapNotNull {
        when {
            it.to <= prefix -> it
            it.from >= oldEnd -> it.copy(from = it.from + delta, to = it.to + delta)
            else -> null
        }
    }
}

/** LanguageTool marks the suggestions it mentions in a message as <suggestion>…</suggestion>. */
private fun formatMessage(message: String): AnnotatedString = buildAnnotatedString {
    var last = 0
    for (m in Regex("<suggestion>(.*?)</suggestion>").findAll(message)) {
        append(message.substring(last, m.range.first))
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(m.groupValues[1]) }
        last = m.range.last + 1
    }
    append(message.substring(last))
}

/** Only the selected spell checker may write the personal dictionary; otherwise the system's dialog adds the word. */
private fun addToDictionary(context: Context, word: String) {
    try {
        UserDictionary.Words.addWord(context, word, 250, null, null)
    } catch (e: SecurityException) {
        Log.w("BetterType", "Personal dictionary not writable", e)
        try {
            context.startActivity(Intent("com.android.settings.USER_DICTIONARY_INSERT").putExtra("word", word))
        } catch (_: ActivityNotFoundException) {
        }
    }
}

@Composable
private fun CheckScreen(
    original: String,
    readOnly: Boolean,
    onCancel: (() -> Unit)?,
    onSettings: () -> Unit,
    onDone: (String) -> Unit,
) {
    val context = LocalContext.current
    // Saved, because switching a language off in the settings restarts this process.
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(original, TextRange(original.length)))
    }
    var issues by remember { mutableStateOf(emptyList<Issue>()) }
    // Ignored for this session: a rule's finding on a given piece of text.
    val ignored = remember { mutableStateListOf<Pair<String, String>>() }
    // Null when idle; else whether a check is running or still waiting for its language to load.
    var progress by remember { mutableStateOf<Progress?>(null) }
    var open by remember { mutableStateOf<Issue?>(null) }
    // The language picked in the menu; until then the one guessed from the text is shown and used.
    var chosen by remember { mutableStateOf<String?>(null) }
    var guessed by remember { mutableStateOf<String?>(null) }
    var checkedText by remember { mutableStateOf<String?>(null) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var visibleBottom by remember { mutableStateOf(Int.MAX_VALUE) }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    fun update(new: TextFieldValue) {
        if (new.text != value.text) {
            issues = shift(issues, value.text, new.text)
            open = null
        }
        value = new
    }

    val text = value.text
    val visible = issues.filter {
        it.from >= 0 && it.to <= text.length && it.from < it.to && (it.ruleId to text.substring(it.from, it.to)) !in ignored
    }
    // The tap handler outlives compositions, so it reads the issues through this.
    val currentVisible by rememberUpdatedState(visible)

    // Only once the window has focus, else the keyboard opens without being connected to the text field.
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var focusedOnce by remember { mutableStateOf(false) }
    LaunchedEffect(windowFocused) {
        if (windowFocused && !focusedOnce) {
            focusedOnce = true
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }
    LaunchedEffect(text, chosen) {
        // Wait until the user stops typing; a newly chosen language is checked right away.
        if (checkedText != null && text != checkedText) delay(600)
        progress = Progress.Checking
        // A check blocked on a loading language can't be interrupted, so a replaced check still finishes later. Only
        // the current one may touch the progress, else a finished old check hides the new one's progress.
        val current = coroutineContext.job
        try {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val code = chosen ?: LtLanguages.languageFor(context, text, Locale.getDefault())
                    withContext(Dispatchers.Main) {
                        guessed = code
                        if (code != null && !LtLanguages.isReady(context, code, Locale.getDefault())) progress = Progress.Loading
                    }
                    // Snapshot state may be written from any thread.
                    LtLanguages.check(context, text, Locale.getDefault(), code) {
                        if (current.isActive) progress = Progress.Checking
                    }
                }
            }
            result.onSuccess { r -> issues = r.matches.map { it.toIssue(r.spellers) } }
                .onFailure { Log.e("BetterType", "LanguageTool check failed", it) }
            checkedText = text
        } finally {
            if (current.isActive) progress = null
        }
    }

    // A Surface, not a background, so text outside the card gets the theme's on-surface color.
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp, bottom = 12.dp)) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                progress?.let {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(it.label), style = MaterialTheme.typography.labelMedium)
                }
                IconButton(onClick = onSettings) {
                    Icon(painterResource(R.drawable.ic_settings), contentDescription = stringResource(R.string.settings))
                }
            }
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                BoxWithConstraints(Modifier.onGloballyPositioned { visibleBottom = it.boundsInWindow().bottom.toInt() }) {
                    val minHeight = maxHeight - 32.dp
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                        // The popup is anchored to this box, which is exactly the text's layout area.
                        Box {
                            BasicTextField(
                                value = value,
                                onValueChange = ::update,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                onTextLayout = { layout = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = minHeight)
                                    .focusRequester(focusRequester)
                                    .underlines(visible) { layout }
                                    .onTap { position ->
                                        val l = layout ?: return@onTap
                                        if (position.y > l.size.height) return@onTap
                                        val offset = l.getOffsetForPosition(position)
                                        open = currentVisible.firstOrNull { offset in it.from..it.to }
                                    },
                            )
                            val issue = open?.takeIf { it in visible }
                            val l = layout
                            if (issue != null && l != null) {
                                IssuePopup(
                                    issue = issue,
                                    word = wordBounds(l, issue),
                                    visibleBottom = visibleBottom,
                                    onDismiss = { open = null },
                                    onReplace = { s ->
                                        update(TextFieldValue(text.replaceRange(issue.from, issue.to, s), TextRange(issue.from + s.length)))
                                    },
                                    onIgnore = {
                                        ignored += issue.ruleId to text.substring(issue.from, issue.to)
                                        open = null
                                    },
                                    onAddToDictionary = {
                                        val word = text.substring(issue.from, issue.to)
                                        addToDictionary(context, word)
                                        ignored += issue.ruleId to word
                                        open = null
                                    },
                                )
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                (chosen ?: guessed)?.let { current ->
                    LanguageButton(current, LtLanguages.enabled(context) - current) { code ->
                        chosen = code
                        open = null
                    }
                }
                Spacer(Modifier.weight(1f))
                if (onCancel != null) {
                    TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                    Spacer(Modifier.width(8.dp))
                }
                Button(onClick = { onDone(text) }) { Text(stringResource(if (readOnly) R.string.share else R.string.save)) }
            }
        }
    }
}

private fun languageLabel(code: String) = "${LtLanguages.displayName(Locale.forLanguageTag(code))} ${LtLanguages.flag(code)}"

/** The language the text is checked in; opens a menu with the user's other enabled languages. */
@Composable
private fun LanguageButton(current: String, others: Set<String>, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, enabled = others.isNotEmpty()) { Text(languageLabel(current)) }
        // Material's DropdownMenu picks its own spot and sometimes ends up far above the button, so this popup sits
        // right on top of it. Not focusable, so the text field keeps the focus and the keyboard stays open.
        if (expanded) {
            Popup(
                popupPositionProvider = AboveAnchor,
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = false),
            ) {
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shadowElevation = 3.dp,
                    tonalElevation = 3.dp,
                ) {
                    Column(Modifier.width(IntrinsicSize.Max).padding(vertical = 8.dp)) {
                        for (code in LtLanguages.SUPPORTED.filter { it in others }) {
                            DropdownMenuItem(
                                text = { Text(languageLabel(code)) },
                                onClick = {
                                    expanded = false
                                    onSelect(code)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Draws a colored line under each line of every issue, like LanguageTool does. */
private fun Modifier.underlines(issues: List<Issue>, layout: () -> TextLayoutResult?) = drawBehind {
    val l = layout() ?: return@drawBehind
    val length = l.layoutInput.text.length
    val stroke = 2.dp.toPx()
    for (issue in issues) {
        val to = issue.to.coerceAtMost(length)
        var start = issue.from
        while (start < to) {
            val line = l.getLineForOffset(start)
            val lineEnd = l.getLineEnd(line)
            val end = minOf(to, lineEnd)
            if (end <= start) break
            val y = l.getLineBaseline(line) + 3.dp.toPx()
            val x1 = l.getBoundingBox(start).left
            val x2 = l.getBoundingBox(end - 1).right
            drawLine(issue.kind.color, Offset(minOf(x1, x2), y), Offset(maxOf(x1, x2), y), stroke)
            start = end
        }
    }
}

/** Reports taps without consuming them, so the text field still moves its cursor. */
private fun Modifier.onTap(onTap: (Offset) -> Unit) = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val up = waitForUpOrCancellation(PointerEventPass.Initial) ?: return@awaitEachGesture
        val moved = (up.position - down.position).getDistance() > viewConfiguration.touchSlop
        if (!moved && up.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) onTap(up.position)
    }
}

/** The issue's text in the text field's coordinates; for an issue spanning lines, from its first to its last line. */
private fun wordBounds(l: TextLayoutResult, issue: Issue): IntRect {
    val length = l.layoutInput.text.length
    val from = issue.from.coerceIn(0, (length - 1).coerceAtLeast(0))
    val last = (issue.to - 1).coerceIn(from, (length - 1).coerceAtLeast(0))
    val box = l.getBoundingBox(from)
    return IntRect(box.left.toInt(), l.getLineTop(l.getLineForOffset(from)).toInt(), box.right.toInt(), l.getLineBottom(l.getLineForOffset(last)).toInt())
}

/** Below the word if the popup fits above the bottom of the visible text area (keyboard!), else above it. */
/** Puts the popup's bottom on the anchor's top, left-aligned; below the anchor if there is no room above. */
private object AboveAnchor : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = anchorBounds.left.coerceAtMost(windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val above = anchorBounds.top - popupContentSize.height
        return IntOffset(x, if (above >= 0) above else anchorBounds.bottom)
    }
}

private class IssuePositionProvider(private val word: IntRect, private val visibleBottom: Int, private val margin: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin)
        val x = (anchorBounds.left + word.left).coerceIn(margin, maxX)
        val below = anchorBounds.top + word.bottom + margin
        val above = anchorBounds.top + word.top - margin - popupContentSize.height
        val y = if (below + popupContentSize.height <= minOf(visibleBottom, windowSize.height) || above < 0) below else above
        return IntOffset(x, y)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IssuePopup(
    issue: Issue,
    word: IntRect,
    visibleBottom: Int,
    onDismiss: () -> Unit,
    onReplace: (String) -> Unit,
    onIgnore: () -> Unit,
    onAddToDictionary: () -> Unit,
) {
    val margin = with(LocalDensity.current) { 8.dp.roundToPx() }
    Popup(popupPositionProvider = IssuePositionProvider(word, visibleBottom, margin), onDismissRequest = onDismiss) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
            modifier = Modifier.widthIn(max = 360.dp),
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(issue.kind.color, RoundedCornerShape(5.dp)))
                    Spacer(Modifier.width(8.dp))
                    Text(issue.title, style = MaterialTheme.typography.titleSmall)
                }
                Text(formatMessage(issue.message), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
                if (issue.suggestions.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                        for (s in issue.suggestions) SuggestionChip(onClick = { onReplace(s) }, label = { Text(s) })
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                    if (issue.kind == Kind.Spelling) TextButton(onClick = onAddToDictionary) { Text(stringResource(R.string.add_to_dictionary)) }
                    TextButton(onClick = onIgnore) { Text(stringResource(R.string.ignore)) }
                }
            }
        }
    }
}
