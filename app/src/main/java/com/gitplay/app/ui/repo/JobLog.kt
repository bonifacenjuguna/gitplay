@file:OptIn(ExperimentalMaterial3Api::class)

package com.gitplay.app.ui.repo

import android.content.ClipData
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

private class LogLine(val time: String?, val text: String) {
    val error = text.contains("##[error]") || text.contains("error:", ignoreCase = true) || text.contains("FAILED")
    val warning = text.contains("##[warning]") || text.contains("warning:", ignoreCase = true)
    val shown get() = if (time == null) text else "$time  $text"
}

private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]")

private fun parse(raw: String): LogLine {
    val line = raw.removePrefix("\uFEFF").replace(ANSI, "")
    val time = clockTime(line.substringBefore(' '))
    return LogLine(time, if (time == null) line else line.substringAfter(' ', ""))
}

/** One job's log, full screen: timestamps, errors in red, an errors-only filter, copy and save. */
@Composable
internal fun JobLogDialog(owner: String, repo: String, job: GhJob, onClose: () -> Unit) {
    val context = LocalContext.current
    var lines by remember { mutableStateOf<List<LogLine>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var errorsOnly by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    LaunchedEffect(job.id, attempt) {
        failure = null
        safeCall { (context.applicationContext as GitPlayApp).container.gitHub.jobLog(owner, repo, job.id).map(::parse) }
            .fold(onSuccess = { lines = it }, onFailure = { failure = it.toUserMessage() })
    }
    val shown = lines.orEmpty().let { all -> if (errorsOnly) all.filter { it.error } else all }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(topBar = { BackTopBar(job.name, onBack = onClose, subtitle = "Log") }) { padding ->
            androidx.compose.foundation.layout.Column(Modifier.padding(padding).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = ScreenPadding), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(errorsOnly, { errorsOnly = !errorsOnly }, { Text("Errors (${lines.orEmpty().count { it.error }})") })
                    androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                    TextButton(enabled = shown.isNotEmpty(), onClick = {
                        val text = shown.joinToString("\n") { it.shown }
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("${job.name} log", text.takeLast(COPY_LIMIT)))
                        val note = if (text.length > COPY_LIMIT) "Copied the end of the log. Save .txt has all of it." else "Copied"
                        Toast.makeText(context, note, Toast.LENGTH_SHORT).show()
                    }) { Text("Copy") }
                    TextButton(onClick = { Downloads.startJobLog(context, owner, repo, job.id, job.name) }) { Text("Save .txt") }
                }
                val message = failure
                when {
                    message != null -> androidx.compose.foundation.layout.Column(Modifier.padding(ScreenPadding)) {
                        Text("Couldn’t load the log. $message")
                        TextButton(onClick = { attempt++ }) { Text("Try again") }
                    }
                    lines == null -> LoadingState(label = "Reading the log…")
                    shown.isEmpty() -> Text(if (errorsOnly) "No error lines found." else "The log is empty.", Modifier.padding(ScreenPadding))
                    else -> SelectionContainer {
                        LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
                            items(shown) { line ->
                                Text(
                                    line.shown,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall,
                                    softWrap = false,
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
