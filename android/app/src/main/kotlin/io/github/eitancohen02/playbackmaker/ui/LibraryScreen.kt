package io.github.eitancohen02.playbackmaker.ui

import android.Manifest
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.work.WorkInfo
import io.github.eitancohen02.playbackmaker.pipeline.Library
import io.github.eitancohen02.playbackmaker.pipeline.LibraryItem
import io.github.eitancohen02.playbackmaker.pipeline.OutputFormat
import io.github.eitancohen02.playbackmaker.pipeline.keySuffix
import io.github.eitancohen02.playbackmaker.pipeline.splitKeySuffix
import io.github.eitancohen02.playbackmaker.work.PlaybackWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private val readAudioPermission =
    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

/** Asked once per app launch, the first time the Library tab opens. */
private var askedForPermission = false

/** Everything in Music/Playback Maker: play, share, transpose, delete. */
@Composable
fun LibraryTab(work: WorkInfo?, running: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, readAudioPermission) == PackageManager.PERMISSION_GRANTED)
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasPermission = it
    }
    LaunchedEffect(Unit) {
        if (!hasPermission && !askedForPermission) {
            askedForPermission = true
            permissionLauncher.launch(readAudioPermission)
        }
    }

    // Re-list whenever MediaStore changes (new playback saved, file deleted, ...).
    var version by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                version++
            }
        }
        context.contentResolver.registerContentObserver(Library.collection, true, observer)
        onDispose { context.contentResolver.unregisterContentObserver(observer) }
    }
    val items by produceState<List<LibraryItem>?>(null, version, hasPermission) {
        value = withContext(Dispatchers.IO) { Library.list(context) }
    }

    var query by rememberSaveable { mutableStateOf("") }
    var transposing by remember { mutableStateOf<LibraryItem?>(null) }
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {}

    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                JobStatus(work, running)
            }
        }
        val all = items
        if (all == null) return@LazyColumn
        if (all.isEmpty()) {
            item { Text("No playbacks yet. Make one in the Make tab and it will show up here.") }
        } else {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            val shown = all.filter { query.isBlank() || it.displayName.contains(query.trim(), ignoreCase = true) }
            items(shown, key = { it.uri.toString() }) { item ->
                LibraryRow(
                    item,
                    transposeEnabled = !running,
                    onTranspose = { transposing = item },
                    onDelete = {
                        Library.delete(context, item)?.let { deleteLauncher.launch(IntentSenderRequest.Builder(it).build()) }
                    },
                )
                HorizontalDivider()
            }
        }
        if (!hasPermission) {
            item {
                Column {
                    Text(
                        "Playbacks made before the app was reinstalled are hidden until you allow access to audio files.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { permissionLauncher.launch(readAudioPermission) }) { Text("Allow") }
                }
            }
        }
    }

    transposing?.let { item ->
        TransposeDialog(item, items.orEmpty(), onDismiss = { transposing = null })
    }
}

@Composable
private fun LibraryRow(item: LibraryItem, transposeEnabled: Boolean, onTranspose: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val date = remember(item.dateAddedSec) {
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(item.dateAddedSec * 1000))
    }
    ListItem(
        headlineContent = { Text(item.name) },
        supportingContent = { Text("${formatDuration(item.durationMs)} · ${item.extension.uppercase()} · $date") },
        trailingContent = {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Play") }, onClick = { menu = false; playAudio(context, item.uri) })
                    DropdownMenuItem(
                        text = { Text("Change key…") },
                        enabled = transposeEnabled,
                        onClick = { menu = false; onTranspose() },
                    )
                    DropdownMenuItem(text = { Text("Share") }, onClick = { menu = false; shareAudio(context, item.uri, item.name) })
                    DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; onDelete() })
                }
            }
        },
        modifier = Modifier.clickable { playAudio(context, item.uri) },
    )
}

/**
 * Picks a key relative to the original song. For a file that is already transposed ("Song (Playback) (-2)"),
 * the new copy is made from the original-key file when it's in the library, so quality doesn't degrade
 * with each change.
 */
@Composable
private fun TransposeDialog(item: LibraryItem, all: List<LibraryItem>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val (base, current) = remember(item) { splitKeySuffix(item.name) }
    val original = remember(item, all) {
        if (current == 0) item
        else all.firstOrNull { it.name == base && it.extension == item.extension } ?: all.firstOrNull { it.name == base }
    }
    var target by remember { mutableIntStateOf(current) }
    val outputName = base + keySuffix(target)
    val exists = all.any { it.name == outputName }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(base)
                KeyPicker(target, { target = it })
                Text(
                    when {
                        exists -> "You already have this key: $outputName"
                        original == null -> "Shifted from the ${keyLabel(current).lowercase()} file (the original isn't in the library)."
                        else -> "Saved as \"$outputName\"."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = !exists,
                onClick = {
                    val source = original ?: item
                    val shift = if (original != null) target else target - current
                    val format = if (source.extension == "wav") OutputFormat.WAV else OutputFormat.MP3
                    PlaybackWorker.startTranspose(context, source.uri, outputName, format, shift)
                    onDismiss()
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
