package app.epubtools

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val files = mutableStateListOf<Source>()
    val results = mutableStateListOf<Result>()
    var mode by mutableStateOf(Mode.NEG_PDF)
    var online by mutableStateOf(true)
    var paper by mutableStateOf(Paper.A5)
    var fontSize by mutableFloatStateOf(13f)
    var negative by mutableStateOf(true)
    var running by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var status by mutableStateOf("")
    var updateMessage by mutableStateOf<String?>(null)
    var updateRelease by mutableStateOf<UpdateChecker.Release?>(null)
    var checkingUpdate by mutableStateOf(false)

    /** Asks GitHub for the latest release; shows a dialog with the result. */
    fun checkForUpdate() {
        if (checkingUpdate) return
        checkingUpdate = true
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            try {
                val release = withContext(Dispatchers.IO) { UpdateChecker.fetchLatestRelease() }
                val current = UpdateChecker.currentVersion(ctx)
                if (UpdateChecker.isNewer(release.version, current)) {
                    updateRelease = release
                    updateMessage = release.notes.ifBlank { "No release notes." }
                } else {
                    updateRelease = null
                    updateMessage = "EPUB Tools $current is the latest version."
                }
            } catch (e: Exception) {
                updateRelease = null
                updateMessage = "Could not check for updates. Check your connection and try again."
            } finally {
                checkingUpdate = false
            }
        }
    }

    fun dismissUpdate() {
        updateMessage = null
        updateRelease = null
    }

    private val inbox = File(app.cacheDir, "inbox").apply { mkdirs() }

    /** Copies the picked books into the app's cache right away (shared links are only valid for a while). */
    fun add(uris: List<Uri>) {
        viewModelScope.launch(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            for (uri in uris) {
                var name = uri.lastPathSegment?.substringAfterLast('/') ?: "book"
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst() && !it.isNull(0)) name = it.getString(0)
                }
                try {
                    val f = File(inbox, UUID.randomUUID().toString())
                    resolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
                    var ext = name.substringAfterLast('.', "").lowercase()
                    if (ext !in Converter.EXTENSIONS) ext = sniff(f, resolver.getType(uri))
                    if (ext !in Converter.EXTENSIONS) {
                        f.delete()
                        withContext(Dispatchers.Main) { results.add(Result(name, null, null, null, "Unsupported format (use EPUB, TXT or PDF).")) }
                        continue
                    }
                    val named = File(inbox, "${f.name}.$ext")
                    f.renameTo(named)
                    withContext(Dispatchers.Main) { files.add(Source(named, name, ext)) }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { results.add(Result(name, null, null, null, "Could not read the file: ${e.message}")) }
                }
            }
        }
    }

    /** Works out the format from the mime type, or failing that from the file's first bytes. */
    private fun sniff(f: File, mime: String?): String {
        when (mime) {
            "application/epub+zip" -> return "epub"
            "application/pdf" -> return "pdf"
            "text/plain" -> return "txt"
        }
        val head = f.inputStream().use { i -> ByteArray(1024).let { b -> b.copyOf(maxOf(i.read(b), 0)) } }
        return when {
            head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() -> "epub"
            head.size >= 4 && String(head, 0, 4, Charsets.ISO_8859_1) == "%PDF" -> "pdf"
            head.isNotEmpty() && head.none { it == 0.toByte() } -> "txt"
            else -> ""
        }
    }

    /** Switching tabs wipes the "Done" bar and the finished-file cards. */
    fun switchMode(m: Mode) {
        if (running || mode == m) return
        mode = m
        results.clear()
        status = ""
        progress = 0f
    }

    fun remove(s: Source) {
        files.remove(s)
        s.file.delete()
    }

    fun convertAll() {
        if (running || files.isEmpty()) return
        running = true
        results.removeAll { true }
        val batch = files.toList()
        val ctx = getApplication<Application>()
        val options = Options(online, paper, fontSize.toInt(), negative)
        viewModelScope.launch {
            batch.forEachIndexed { i, src ->
                val r = Converter.convert(ctx, mode, src, options) { p, label ->
                    progress = (i + p) / batch.size
                    status = "${i + 1}/${batch.size}  ${src.displayName}: $label"
                }
                results.add(r)
                files.remove(src)
                src.file.delete()
            }
            progress = 1f
            status = "Done"
            running = false
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PDFBoxResourceLoader.init(applicationContext)
        enableEdgeToEdge()
        setContent { AppTheme { Screen(::share, ::open) } }
        handle(intent, savedInstanceState == null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent, true)
    }

    private val vmHolder by lazy { androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java] }

    private fun handle(i: Intent, fresh: Boolean) {
        if (!fresh) return
        val uris = when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
            Intent.ACTION_VIEW -> listOfNotNull(i.data)
            else -> emptyList()
        }
        if (uris.isNotEmpty()) vmHolder.add(uris)
    }

    private fun open(r: Result) {
        val uri = r.uri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, r.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
        }
    }

    private fun share(r: Result) {
        val uri = r.uri ?: return
        val send = Intent(Intent.ACTION_SEND).setType(r.mime).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, null))
    }
}

private val TABS = listOf(Mode.NEG_PDF, Mode.TXT)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    MaterialTheme(
        colorScheme = if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx),
        content = content,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Screen(onShare: (Result) -> Unit, onOpen: (Result) -> Unit, vm: MainViewModel = viewModel()) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.add(it) }
    val ctx = LocalContext.current
    vm.updateMessage?.let { msg ->
        val rel = vm.updateRelease
        AlertDialog(
            onDismissRequest = { vm.dismissUpdate() },
            title = { Text(if (rel != null) "Version ${rel.version} is available" else "Check for update") },
            text = { Text(msg, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                if (rel != null) TextButton({ UpdateChecker.openDownload(ctx, rel); vm.dismissUpdate() }) { Text("Download") }
                else TextButton({ vm.dismissUpdate() }) { Text("OK") }
            },
            dismissButton = { if (rel != null) TextButton({ vm.dismissUpdate() }) { Text("Later") } },
        )
    }
    Scaffold(topBar = {
        TopAppBar(
            title = { Column { Text("EPUB Tools"); Text("Version ${UpdateChecker.currentVersion(ctx)}", style = MaterialTheme.typography.bodySmall) } },
            actions = { TextButton({ vm.checkForUpdate() }, enabled = !vm.checkingUpdate) { Text(if (vm.checkingUpdate) "Checking…" else "Update") } },
        )
    }) { pad ->
        var drag = 0f
        LazyColumn(
            Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp).pointerInput(Unit) {
                // swipe sideways anywhere to switch tabs: left goes to the next tab, right to the previous one
                detectHorizontalDragGestures(
                    onDragStart = { drag = 0f },
                    onHorizontalDrag = { _, dx -> drag += dx },
                    onDragEnd = {
                        val i = TABS.indexOf(vm.mode)
                        if (drag < -120f && i < TABS.lastIndex) vm.switchMode(TABS[i + 1])
                        else if (drag > 120f && i > 0) vm.switchMode(TABS[i - 1])
                    },
                )
            },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                TabRow(selectedTabIndex = TABS.indexOf(vm.mode)) {
                    Tab(vm.mode == Mode.NEG_PDF, { vm.switchMode(Mode.NEG_PDF) }, text = { Text("→ Negative PDF") })
                    Tab(vm.mode == Mode.TXT, { vm.switchMode(Mode.TXT) }, text = { Text("EPUB → TXT") })
                }
            }
            item {
                Text(
                    if (vm.mode == Mode.TXT) "Plain text with a page break at each chapter, named Title - Author.txt."
                    else "White-on-black PDFs for night reading, from EPUB, TXT or PDF. Text stays selectable.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            item {
                OutlinedButton(
                    onClick = { picker.launch(arrayOf("application/epub+zip", "application/pdf", "text/plain", "application/octet-stream")) },
                    enabled = !vm.running,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Choose books…") }
            }
            items(vm.files.toList(), key = { it.file.name }) { s ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(s.displayName, Modifier.weight(1f), maxLines = 2)
                    TextButton({ vm.remove(s) }, enabled = !vm.running) { Text("Remove") }
                }
            }
            item { HorizontalDivider() }
            item { SettingRow("Look up title and author online", vm.online) { vm.online = it } }
            if (vm.mode == Mode.NEG_PDF) {
                item { SettingRow("Negative (white text on black)", vm.negative) { vm.negative = it } }
                item {
                    Column {
                        Text("Page size (EPUB and TXT)", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Paper.entries.forEach { p ->
                                FilterChip(vm.paper == p, { vm.paper = p }, label = { Text(p.label) })
                            }
                        }
                    }
                }
                item {
                    Column {
                        Text("Font size: ${vm.fontSize.toInt()} pt", style = MaterialTheme.typography.labelLarge)
                        Slider(vm.fontSize, { vm.fontSize = it }, valueRange = 9f..20f, steps = 10)
                    }
                }
            }
            item {
                Button(
                    onClick = { vm.convertAll() },
                    enabled = vm.files.isNotEmpty() && !vm.running,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (vm.running) "Converting…" else "Convert ${vm.files.size} book(s)") }
            }
            if (vm.running || vm.status.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(progress = { vm.progress }, modifier = Modifier.fillMaxWidth())
                        Text(vm.status, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            items(vm.results.toList()) { r ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        if (r.error != null) {
                            Text(r.source, style = MaterialTheme.typography.titleSmall)
                            Text(r.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text(r.outName ?: "", style = MaterialTheme.typography.titleSmall)
                            Text("Saved in Downloads/${Converter.FOLDER}", style = MaterialTheme.typography.bodySmall)
                            Row {
                                TextButton({ onOpen(r) }) { Text("Open") }
                                TextButton({ onShare(r) }) { Text("Share") }
                            }
                        }
                    }
                }
            }
            item { Text("", Modifier.padding(24.dp)) }
        }
    }
}

@Composable
private fun SettingRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, onChange)
    }
}
