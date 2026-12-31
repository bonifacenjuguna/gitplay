@file:OptIn(ExperimentalMaterial3Api::class)

package com.gitplay.app.ui.repo

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gitplay.app.ui.components.shareText
import kotlinx.coroutines.launch
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gitplay.app.GitPlayApp
import com.gitplay.app.data.safeCall
import com.gitplay.app.data.model.GhJob
import com.gitplay.app.data.toUserMessage
import com.gitplay.app.ui.components.BackTopBar
import com.gitplay.app.ui.components.LoadingState
import com.gitplay.app.ui.components.ScreenPadding
import com.gitplay.app.ui.downloads.Downloads
import com.gitplay.app.ui.theme.StatusColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss")
private val DATE_TIME = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm:ss")
private const val COPY_LIMIT = 100_000 // Android's clipboard fails on very large text

private fun format(iso: String?, with: DateTimeFormatter): String? =
    iso?.let { runCatching { with.format(Instant.parse(it).atZone(ZoneId.systemDefault())) }.getOrNull() }

internal fun clockTime(iso: String?): String? = format(iso, CLOCK)
internal fun dateTime(iso: String?): String? = format(iso, DATE_TIME)

private class LogLine(val index: Int, val time: String?, val text: String) {
    /** The section this line sits in (the index of its heading line), or null outside one. */
    var group: Int? = null
    var heading = false
    val error = text.startsWith("##[error]") || text.contains("error:", ignoreCase = true) || text.contains("FAILED")
    val warning = text.startsWith("##[warning]") || text.contains("warning:", ignoreCase = true)
    val label = text.removePrefix("##[group]").removePrefix("##[error]").removePrefix("##[warning]")
    fun shown(timestamps: Boolean) = if (timestamps && time != null) "$time  $label" else label
}

private val ANSI = Regex("\\u001B\\[[0-9;]*[A-Za-z]")

/** Splits off the timestamps and turns GitHub's group markers into sections that fold. */
private fun parse(raw: List<String>): List<LogLine> {
    val out = ArrayList<LogLine>(raw.size)
    var open: Int? = null
    for (source in raw) {
        val line = source.removePrefix("\uFEFF").replace(ANSI, "")
        val time = clockTime(line.substringBefore(' '))
        val text = if (time == null) line else line.substringAfter(' ', "")
        if (text.startsWith("##[endgroup]")) { open = null; continue }
        val entry = LogLine(out.size, time, text)
        if (text.startsWith("##[group]")) { entry.heading = true; open = entry.index }
        entry.group = open
        out.add(entry)
    }
    return out
}

/**
 * One job's log, full screen. Sections fold (those with errors start open), a find box and an errors filter narrow
 * it down, and the three dots hold timestamps (off by default), line wrap, copy, share and save.
 */
@Composable
internal fun JobLogDialog(owner: String, repo: String, job: GhJob, errorsFirst: Boolean = false, onClose: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as GitPlayApp).container
    val timestamps by container.prefs.logTimestamps.collectAsStateWithLifecycle()
    val wrap by container.prefs.logWrap.collectAsStateWithLifecycle()
    var lines by remember { mutableStateOf<List<LogLine>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var errorsOnly by remember { mutableStateOf(errorsFirst) }
    var query by remember { mutableStateOf("") }
    var open by remember { mutableStateOf(emptySet<Int>()) }
    var menu by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(job.id, attempt) {
        failure = null
        safeCall { parse(container.gitHub.jobLog(owner, repo, job.id)) }.fold(
            onSuccess = { all ->
                open = all.filter { it.error }.mapNotNullTo(HashSet()) { it.group }
                lines = all
                // With nothing marked as an error there is nothing to filter to: show the whole log.
                if (all.none { it.error }) errorsOnly = false
            },
            onFailure = { failure = it.toUserMessage() },
        )
    }
    val all = lines.orEmpty()
    val filtering = errorsOnly || query.isNotBlank()
    val shown = when {
        filtering -> all.filter { (!errorsOnly || it.error) && (query.isBlank() || it.label.contains(query, ignoreCase = true)) }
        else -> all.filter { it.heading || it.group == null || it.group in open }
    }
    fun text() = (if (filtering) shown else all).joinToString("\n") { it.shown(timestamps) }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(topBar = {
            BackTopBar(job.name, onBack = onClose, subtitle = "Log", actions = {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Log options") }
                DropdownMenu(menu, { menu = false }) {
                    @Composable
                    fun item(label: String, enabled: Boolean = true, checked: Boolean? = null, onClick: () -> Unit) = DropdownMenuItem(
                        text = { Text(label) },
                        enabled = enabled,
                        trailingIcon = if (checked == true) { { Icon(Icons.Default.Check, "On") } } else null,
                        onClick = { menu = false; onClick() },
                    )
                    val ready = all.isNotEmpty()
                    item("Timestamps", checked = timestamps) { container.prefs.setLogTimestamps(!timestamps) }
                    item("Wrap lines", checked = wrap) { container.prefs.setLogWrap(!wrap) }
                    item("Jump to first error", enabled = all.any { it.error }) {
                        val first = all.first { it.error }
                        errorsOnly = false
                        query = ""
                        val nowOpen = open + listOfNotNull(first.group)
                        open = nowOpen
                        val at = all.filter { it.heading || it.group == null || it.group in nowOpen }.indexOf(first)
                        scope.launch { list.scrollToItem(at.coerceAtLeast(0)) }
                    }
                    item("Jump to end", enabled = shown.isNotEmpty()) { scope.launch { list.scrollToItem(shown.lastIndex) } }
                    item("Copy", enabled = ready) {
                        val full = text()
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("${job.name} log", full.takeLast(COPY_LIMIT)))
                        val note = if (full.length > COPY_LIMIT) "Copied the end of the log. Save .txt has all of it." else "Copied"
                        Toast.makeText(context, note, Toast.LENGTH_SHORT).show()
                    }
                    item("Share", enabled = ready) { shareText(context, text().takeLast(COPY_LIMIT)) }
                    item("Save .txt") { Downloads.startJobLog(context, owner, repo, job.id, job.name) }
                }
            })
        }) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = ScreenPadding),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Find in log") })
                    FilterChip(errorsOnly, { errorsOnly = !errorsOnly }, { Text("Errors (${all.count { it.error }})") })
                }
                val message = failure
                when {
                    message != null -> Column(Modifier.padding(ScreenPadding)) {
                        Text("Couldn’t load the log. $message")
                        TextButton(onClick = { attempt++ }) { Text("Try again") }
                    }
                    lines == null -> LoadingState(label = "Reading the log…")
                    shown.isEmpty() -> Text(if (filtering) "No matching lines." else "The log is empty.", Modifier.padding(ScreenPadding))
                    else -> SelectionContainer {
                        LazyColumn(
                            (if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())).fillMaxSize().padding(horizontal = 8.dp),
                            state = list,
                        ) {
                            items(shown, key = { it.index }) { line ->
                                val folds = line.heading && !filtering
                                val mark = if (!folds) "" else if (line.index in open) "▾ " else "▸ "
                                Text(
                                    mark + line.shown(timestamps),
                                    modifier = if (folds) Modifier.clickable {
                                        open = if (line.index in open) open - line.index else open + line.index
                                    }.padding(vertical = 6.dp) else Modifier,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = if (line.heading) FontWeight.SemiBold else FontWeight.Normal,
                                    style = MaterialTheme.typography.bodySmall,
                                    softWrap = wrap,
                                    color = when {
                                        line.error -> StatusColors.Closed
                                        line.warning -> StatusColors.Pending
                                        else -> MaterialTheme.colorScheme.onSurface
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
