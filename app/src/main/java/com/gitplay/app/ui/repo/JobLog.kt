@file:OptIn(ExperimentalMaterial3Api::class)

package com.gitplay.app.ui.repo

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gitplay.app.GitPlayApp
import com.gitplay.app.data.model.GhJob
import com.gitplay.app.data.model.GhStep
import com.gitplay.app.data.safeCall
import com.gitplay.app.data.toUserMessage
import com.gitplay.app.ui.code.CODE_CHAR_WIDTH_EM
import com.gitplay.app.ui.code.codeTextStyle
import com.gitplay.app.ui.code.rememberCodeColors
import com.gitplay.app.ui.components.BackTopBar
import com.gitplay.app.ui.components.LoadingState
import com.gitplay.app.ui.components.LocalBase
import com.gitplay.app.ui.components.shareText
import com.gitplay.app.ui.downloads.Downloads
import com.gitplay.app.ui.theme.StatusColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss")
private val DATE_TIME = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm:ss")
private const val COPY_LIMIT = 100_000 // Android's clipboard fails on very large text
private const val KEEP_LINES = 20_000
private const val FONT = 12.5f

private fun instant(iso: String?): Instant? = iso?.let { runCatching { java.time.OffsetDateTime.parse(it).toInstant() }.getOrNull() }
private fun format(iso: String?, with: DateTimeFormatter): String? = instant(iso)?.let { with.format(it.atZone(ZoneId.systemDefault())) }

internal fun clockTime(iso: String?): String? = format(iso, CLOCK)
internal fun dateTime(iso: String?): String? = format(iso, DATE_TIME)

private enum class Kind { PLAIN, ERROR, WARNING, COMMAND }

/** A colour run from the log's own terminal codes; [color] is the ANSI number 0..7, or null for the default. */
private class Tint(val start: Int, val end: Int, val color: Int?, val bright: Boolean, val bold: Boolean)

private class LogLine(val index: Int, val second: Long, val time: String?, val text: String, val runs: List<Tint>, val kind: Kind, val heading: Boolean) {
    /** The section this line sits in (the index of its heading line), or null outside one. */
    var group: Int? = null
    fun shown(timestamps: Boolean) = if (timestamps && time != null) "$time  $text" else text
}

private val ESCAPE = Regex("\u001B\\[([0-9;]*)([A-Za-z])")
private val ERROR_LINE = Regex("^\\s*(error(\\[[^\\]]*\\])?:|e: |FAILURE:|\\* What went wrong)", RegexOption.IGNORE_CASE)
private val WARNING_LINE = Regex("^\\s*(warning:|w: )", RegexOption.IGNORE_CASE)

/** Takes the terminal codes out of a line and remembers which characters they coloured. */
private fun ansi(source: String): Pair<String, List<Tint>> {
    if ('\u001B' !in source) return source to emptyList()
    val out = StringBuilder()
    val runs = ArrayList<Tint>()
    var color: Int? = null
    var bright = false
    var bold = false
    var from = 0
    fun add(piece: String) {
        if (piece.isEmpty()) return
        val start = out.length
        out.append(piece)
        if (color != null || bold) runs.add(Tint(start, out.length, color, bright, bold))
    }
    for (match in ESCAPE.findAll(source)) {
        add(source.substring(from, match.range.first))
        from = match.range.last + 1
        if (match.groupValues[2] != "m") continue
        val codes = match.groupValues[1].split(';').map { it.toIntOrNull() ?: 0 }
        var i = 0
        while (i < codes.size) {
            when (val c = codes[i]) {
                0 -> { color = null; bold = false }
                1 -> bold = true
                22 -> bold = false
                39 -> color = null
                in 30..37 -> { color = c - 30; bright = false }
                in 90..97 -> { color = c - 90; bright = true }
                38, 48 -> i += if (codes.getOrNull(i + 1) == 2) 4 else 2 // extended colours are skipped
            }
            i++
        }
    }
    add(source.substring(from))
    return out.toString() to runs
}

private fun parse(raw: List<String>): List<LogLine> {
    val out = ArrayList<LogLine>(raw.size)
    var open: Int? = null
    var second = 0L
    for (source in raw) {
        val line = source.removePrefix("\uFEFF")
        val stamp = line.substringBefore(' ')
        val at = instant(stamp)
        if (at != null) second = at.epochSecond
        var body = if (at == null) line else line.substringAfter(' ', "")
        if (body.startsWith("##[endgroup]")) { open = null; continue }
        val heading = body.startsWith("##[group]")
        var kind = when {
            body.startsWith("##[error]") -> Kind.ERROR
            body.startsWith("##[warning]") -> Kind.WARNING
            body.startsWith("##[command]") -> Kind.COMMAND
            else -> Kind.PLAIN
        }
        body = body.removePrefix("##[group]").removePrefix("##[error]").removePrefix("##[warning]").removePrefix("##[command]")
        val (text, runs) = ansi(body)
        if (kind == Kind.PLAIN) kind = when {
            ERROR_LINE.containsMatchIn(text) -> Kind.ERROR
            WARNING_LINE.containsMatchIn(text) -> Kind.WARNING
            else -> Kind.PLAIN
        }
        val entry = LogLine(out.size, second, clockTime(stamp), text, runs, kind, heading)
        if (heading) open = entry.index
        entry.group = open
        out.add(entry)
    }
    return out
}

/**
 * One step's part of the job log. GitHub only hands out the whole job, so the cut is made where the step's start
 * time falls, preferring the line that announces a new step when several share that second.
 */
private fun stepLines(all: List<LogLine>, steps: List<GhStep>, wanted: GhStep): List<LogLine> {
    val ran = steps.filter { it.conclusion != "skipped" && instant(it.startedAt) != null }.sortedBy { it.number }
    val which = ran.indexOfFirst { it.number == wanted.number }
    if (which < 0 || all.isEmpty()) return emptyList()
    val starts = IntArray(ran.size)
    for (i in 1 until ran.size) {
        val second = instant(ran[i].startedAt)!!.epochSecond
        var first = (starts[i - 1] + 1).coerceAtMost(all.size)
        while (first < all.size && all[first].second < second) first++
        var marker = first
        while (marker < all.size && all[marker].second == second && !opensStep(all[marker])) marker++
        starts[i] = if (marker < all.size && all[marker].second == second) marker else first
    }
    val end = if (which + 1 < ran.size) starts[which + 1] else all.size
    return all.subList(starts[which], end.coerceAtLeast(starts[which]))
}

private fun opensStep(line: LogLine) = (line.heading && line.text.startsWith("Run ")) ||
    line.text.startsWith("Post job cleanup") || line.text.startsWith("Cleaning up orphan processes")

/**
 * A job's log, or one [step] of it, as a full screen that looks like the file viewer: solid background, line
 * numbers, wrapped lines, the log's own colours, find, and the usual actions under the three dots.
 */
@Composable
internal fun JobLogDialog(owner: String, repo: String, job: GhJob, step: GhStep? = null, toError: Boolean = false, onClose: () -> Unit) {
    // Pages are see-through over the app's backdrop; a full-screen window needs the solid colour underneath.
    val solid = LocalBase.current
    MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(background = solid, surface = solid)) {
        Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val code = rememberCodeColors()
            Surface(Modifier.fillMaxSize(), color = code.bg, contentColor = code.text) {
                LogPage(owner, repo, job, step, toError, onClose)
            }
        }
    }
}

@Composable
private fun LogPage(owner: String, repo: String, job: GhJob, step: GhStep?, toError: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as GitPlayApp).container
    val timestamps by container.prefs.logTimestamps.collectAsStateWithLifecycle()
    val wrap by container.prefs.logWrap.collectAsStateWithLifecycle()
    val numbers by container.prefs.lineNumbers.collectAsStateWithLifecycle()
    val code = rememberCodeColors()
    var lines by remember { mutableStateOf<List<LogLine>?>(null) }
    var cut by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var errorsOnly by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var match by remember { mutableStateOf(0) }
    var closed by remember { mutableStateOf(emptySet<Int>()) }
    var menu by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    var goTo by remember { mutableStateOf<Int?>(null) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val title = step?.name ?: job.name

    LaunchedEffect(job.id, step?.number, attempt) {
        failure = null
        safeCall {
            val raw = container.gitHub.jobLog(owner, repo, job.id, KEEP_LINES)
            cut = raw.size >= KEEP_LINES
            withContext(Dispatchers.Default) {
                val all = parse(raw)
                if (step == null) all else stepLines(all, job.steps, step)
            }
        }.fold(
            onSuccess = {
                lines = it
                if (toError) goTo = it.firstOrNull { line -> line.kind == Kind.ERROR }?.index
            },
            onFailure = { failure = it.toUserMessage() },
        )
    }

    val all = lines.orEmpty()
    val shown = remember(lines, errorsOnly, closed) {
        all.filter { line ->
            if (errorsOnly) line.kind == Kind.ERROR
            else line.heading || line.group == null || line.group !in closed
        }
    }
    val matches = remember(shown, query) {
        if (query.isBlank()) emptyList() else shown.indices.filter { shown[it].text.contains(query, ignoreCase = true) }
    }
    val current = matches.getOrNull(match.coerceIn(0, (matches.size - 1).coerceAtLeast(0)))

    LaunchedEffect(goTo, shown) {
        val wanted = goTo ?: return@LaunchedEffect
        val at = shown.indexOfFirst { it.index == wanted }
        if (at >= 0) {
            list.scrollToItem((at - 3).coerceAtLeast(0))
            goTo = null
        }
    }
    LaunchedEffect(current, query) { current?.let { list.scrollToItem((it - 3).coerceAtLeast(0)) } }

    fun text() = (if (errorsOnly) shown else all).joinToString("\n") { it.shown(timestamps) }
    fun save() {
        if (step == null) return Downloads.startJobLog(context, owner, repo, job.id, job.name)
        val safe = "$repo-${job.name}-${step.name}".replace(Regex("[^A-Za-z0-9._-]+"), "-").take(80)
        val content = all.joinToString("\n") { it.shown(true) }
        scope.launch {
            val saved = Downloads.createText(context, "$safe-${job.id}.txt", content)
            val note = if (saved != null) "Saved ${saved.name} to Downloads/GitPlay" else "Couldn’t save the file"
            Toast.makeText(context, note, Toast.LENGTH_LONG).show()
        }
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        BackTopBar(title, onBack = onClose, subtitle = if (step == null) "Job log" else job.name, actions = {
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Log options") }
            DropdownMenu(menu, { menu = false }) {
                @Composable
                fun option(label: String, enabled: Boolean = true, checked: Boolean = false, onClick: () -> Unit) = DropdownMenuItem(
                    text = { Text(label) },
                    enabled = enabled,
                    leadingIcon = { if (checked) Icon(Icons.Default.Check, "On") },
                    onClick = { menu = false; onClick() },
                )
                val ready = all.isNotEmpty()
                option("Timestamps", checked = timestamps) { container.prefs.setLogTimestamps(!timestamps) }
                option("Wrap long lines", checked = wrap) { container.prefs.setLogWrap(!wrap) }
                option("Line numbers", checked = numbers) { container.prefs.setLineNumbers(!numbers) }
                option("Jump to first error", enabled = all.any { it.kind == Kind.ERROR }) {
                    val first = all.first { it.kind == Kind.ERROR }
                    closed = first.group?.let { closed - it } ?: closed
                    goTo = first.index
                }
                option("Go to top", enabled = ready) { scope.launch { list.scrollToItem(0) } }
                option("Go to end", enabled = shown.isNotEmpty()) { scope.launch { list.scrollToItem(shown.lastIndex) } }
                option("Copy", enabled = ready) {
                    val full = text()
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("$title log", full.takeLast(COPY_LIMIT)))
                    val note = if (full.length > COPY_LIMIT) "Copied the end of the log. Save .txt has more." else "Copied"
                    Toast.makeText(context, note, Toast.LENGTH_SHORT).show()
                }
                option("Share", enabled = ready) { shareText(context, text().takeLast(COPY_LIMIT)) }
                option("Save .txt", enabled = ready) { save() }
            }
        })
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(query, { query = it; match = 0 }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Find in log") })
            if (query.isNotBlank()) {
                Text(if (matches.isEmpty()) "0" else "${match.coerceAtMost(matches.lastIndex) + 1}/${matches.size}", style = MaterialTheme.typography.labelMedium)
                IconButton(enabled = matches.isNotEmpty(), onClick = { match = (match - 1 + matches.size) % matches.size }) { Icon(Icons.Default.KeyboardArrowUp, "Previous match") }
                IconButton(enabled = matches.isNotEmpty(), onClick = { match = (match + 1) % matches.size }) { Icon(Icons.Default.KeyboardArrowDown, "Next match") }
            } else {
                FilterChip(errorsOnly, { errorsOnly = !errorsOnly }, { Text("Errors (${all.count { it.kind == Kind.ERROR }})") })
            }
        }
        Text(
            "${all.size} lines" + if (cut) "  ·  the newest $KEEP_LINES lines of the job" else "",
            Modifier.fillMaxWidth().padding(top = 8.dp).background(code.chrome).padding(horizontal = 16.dp, vertical = 7.dp),
            style = MaterialTheme.typography.labelMedium,
            color = code.muted,
        )
        HorizontalDivider(color = code.border)

        val message = failure
        when {
            message != null -> Column(Modifier.padding(16.dp)) {
                Text("Couldn’t load the log. $message")
                TextButton(onClick = { attempt++ }) { Text("Try again") }
            }
            lines == null -> LoadingState(label = "Reading the log…")
            shown.isEmpty() -> Text(
                if (errorsOnly) "No error lines." else if (step != null) "This step wrote nothing to the log." else "The log is empty.",
                Modifier.padding(16.dp),
            )
            else -> {
                val charWidth = with(LocalDensity.current) { (FONT * CODE_CHAR_WIDTH_EM).sp.toDp() }
                val gutter = if (numbers) charWidth * all.size.toString().length.coerceAtLeast(2) + 20.dp else 4.dp
                val longest = remember(shown) { shown.maxOf { it.text.length } }
                val width = gutter + charWidth * (longest + if (timestamps) 10 else 0).coerceAtMost(600) + 40.dp
                // Line numbers count within what is being read: the step, or the job.
                val base = all.first().index
                Box(if (wrap) Modifier.fillMaxSize() else Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                    SelectionContainer {
                        LazyColumn(if (wrap) Modifier.fillMaxSize() else Modifier.width(width).fillMaxHeight(), state = list) {
                            itemsIndexed(shown, key = { _, line -> line.index }) { position, line ->
                                val tint = when (line.kind) {
                                    Kind.ERROR -> StatusColors.Closed.copy(alpha = 0.18f)
                                    Kind.WARNING -> StatusColors.Pending.copy(alpha = 0.16f)
                                    else -> if (position == current) code.activeLine else Color.Transparent
                                }
                                val folds = line.heading && !errorsOnly
                                Row(
                                    Modifier.fillMaxWidth().background(tint).then(
                                        if (folds) Modifier.clickable { closed = if (line.index in closed) closed - line.index else closed + line.index }
                                        else Modifier
                                    )
                                ) {
                                    if (numbers) DisableSelection {
                                        Text(
                                            (line.index - base + 1).toString(),
                                            Modifier.width(gutter).padding(end = 8.dp),
                                            style = codeTextStyle(FONT, code.lineNumber).copy(textAlign = TextAlign.End),
                                        )
                                    } else Spacer(Modifier.width(gutter))
                                    Text(
                                        render(line, timestamps, if (folds) line.index in closed else null, query, code.match, code.dark, code.muted),
                                        Modifier.weight(1f).padding(start = 8.dp, end = 12.dp),
                                        style = codeTextStyle(FONT, code.text),
                                        softWrap = wrap,
                                        fontWeight = if (line.heading) FontWeight.SemiBold else null,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun ansiColor(number: Int, bright: Boolean, dark: Boolean): Color? = when (number) {
    1 -> if (dark) Color(if (bright) 0xFFFF7B72 else 0xFFF47067) else Color(0xFFCF222E)
    2 -> if (dark) Color(if (bright) 0xFF56D364 else 0xFF57AB5A) else Color(0xFF116329)
    3 -> if (dark) Color(if (bright) 0xFFE3B341 else 0xFFC69026) else Color(0xFF9A6700)
    4 -> if (dark) Color(if (bright) 0xFF79C0FF else 0xFF539BF5) else Color(0xFF0969DA)
    5 -> if (dark) Color(if (bright) 0xFFD2A8FF else 0xFFB083F0) else Color(0xFF8250DF)
    6 -> if (dark) Color(if (bright) 0xFF56D4DD else 0xFF39C5CF) else Color(0xFF1B7C83)
    else -> null // black and white follow the theme, so they stay readable
}

private fun render(line: LogLine, timestamps: Boolean, closed: Boolean?, query: String, match: Color, dark: Boolean, muted: Color): AnnotatedString =
    buildAnnotatedString {
        if (closed != null) append(if (closed) "▸ " else "▾ ")
        if (timestamps && line.time != null) {
            pushStyle(SpanStyle(color = muted))
            append("${line.time}  ")
            pop()
        }
        val start = length
        append(line.text)
        if (line.kind == Kind.COMMAND) ansiColor(4, true, dark)?.let { addStyle(SpanStyle(color = it), start, length) }
        for (run in line.runs) {
            val color = run.color?.let { ansiColor(it, run.bright, dark) }
            addStyle(
                SpanStyle(color = color ?: Color.Unspecified, fontWeight = if (run.bold) FontWeight.Bold else null),
                start + run.start, start + run.end,
            )
        }
        if (query.isNotBlank()) {
            var at = line.text.indexOf(query, ignoreCase = true)
            while (at >= 0) {
                addStyle(SpanStyle(background = match), start + at, start + at + query.length)
                at = line.text.indexOf(query, at + query.length, ignoreCase = true)
            }
        }
    }
