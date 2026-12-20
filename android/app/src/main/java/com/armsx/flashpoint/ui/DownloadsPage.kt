package com.armsx.flashpoint.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The Downloads tab, Flashpoint 14.2's Downloads page: how far the queue is, its failures and
 * speed, the speed limit, Stop / Resume and Clear, then what each worker is fetching.
 */
@Composable
fun DownloadsPage(vm: BrowseVm) {
    val q = DownloadQueue
    Column(Modifier.fillMaxSize().background(Fp.Browse).padVerticalScroll().padding(14.dp)) {
        Text("Downloads", color = Fp.Strong, fontWeight = FontWeight.Black, fontSize = 24.sp)
        Spacer(Modifier.height(12.dp))
        HomeBox("Queue") {
            Text("Task completion: ${q.done} / ${q.tasks.size}", color = Fp.Text, fontSize = 14.sp)
            Text("Failures: ${q.failures}", color = Fp.Text, fontSize = 14.sp)
            Text("Total speed: ${bytesText(q.speed)}/s", color = Fp.Text, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            RateLimitField(vm)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (q.busy) Chip(if (q.running) "Stop" else "Resume", on = false) { if (q.running) q.stop() else q.start() }
                Chip("Clear", on = false) { q.clear() }
            }
            if (q.tasks.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Nothing in the queue. Use Download Results above the game list, or long-press a playlist and pick Download.",
                    color = Fp.TextDim, fontSize = 13.sp,
                )
            }
        }
        HomeBox("Workers") {
            q.workers.forEach { w -> WorkerRow(w) }
        }
        // Worked out again only when a task changes, not with each speed update.
        val failed by remember { androidx.compose.runtime.derivedStateOf { q.tasks.filter { it.state == DownloadQueue.State.FAILED } } }
        if (failed.isNotEmpty()) {
            HomeBox("Failed", action = "Try Again" to { q.add(failed.map { it.id to it.title }) }) {
                failed.take(100).forEach { t ->
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text(t.title, color = Fp.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        if (t.note.isNotEmpty()) Text(t.note, color = Fp.TextDim, fontSize = 12.sp)
                    }
                }
                if (failed.size > 100) Text("And ${failed.size - 100} more", color = Fp.TextDim, fontSize = 13.sp)
            }
        }
    }
}

/** One worker: "Worker 1", the game, the step, and its bar with bytes done of the total. */
@Composable
private fun WorkerRow(w: DownloadQueue.Worker) {
    val t = w.task
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Worker ${w.n}", color = Fp.Strong, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Spacer(Modifier.width(10.dp))
            Text(t?.title ?: "Idle", color = if (t == null) Fp.TextDim else Fp.Text, fontSize = 14.sp, maxLines = 1)
        }
        if (t != null) {
            Text(w.step, color = Fp.TextDim, fontSize = 12.sp)
            val frac = if (w.total > 0) (w.done.toFloat() / w.total).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), color = Fp.Play)
            Text("${bytesText(w.done)} / ${if (w.total > 0) sizeText(w.total) else "?"}", color = Fp.TextDim, fontSize = 12.sp)
        }
    }
}

/** [sizeText], but nothing reads "0 KB" (sizeText shows at least 1 KB, for files). */
private fun bytesText(b: Long) = if (b <= 0) "0 KB" else sizeText(b)

/** The desktop's "Rate limit (KB/s)": 0 or empty for no limit. Shared with Config. */
@Composable
fun RateLimitField(vm: BrowseVm) {
    val pref = vm.prefs2.downloadRateLimit
    var text by remember { mutableStateOf(pref.value.takeIf { it > 0 }?.toString() ?: "") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Rate limit (KB/s):", color = Fp.Text, fontSize = 14.sp)
        Spacer(Modifier.width(8.dp))
        PadTextBox(Modifier.widthIn(max = 140.dp)) { m ->
            OutlinedTextField(
                text,
                {
                    text = it.filter(Char::isDigit).take(7)
                    pref.value = text.toIntOrNull() ?: 0
                    DownloadQueue.settingsChanged()
                },
                singleLine = true,
                placeholder = { Text("0") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = m,
            )
        }
        Spacer(Modifier.width(8.dp))
        if (pref.value <= 0) Text("(unlimited)", color = Fp.TextDim, fontSize = 13.sp)
    }
}
