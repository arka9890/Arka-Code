package com.arkacode.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.io.File

/**
 * Penjelajah berkas rootfs distro (lingkungan desktop/proot): daftar folder & file
 * di bawah [root], ketuk folder untuk masuk, ketuk file untuk pratinjau universal.
 */
@Composable
fun DesktopFilesScreen(root: File, onBack: () -> Unit) {
    var current by remember { mutableStateOf(root) }
    var openedFile by remember { mutableStateOf<File?>(null) }
    var openedBytes by remember { mutableStateOf<ByteArray?>(null) }
    var loading by remember { mutableStateOf(false) }

    fun listDir(dir: File): List<File> {
        val files = dir.listFiles() ?: emptyArray()
        return files.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Kembali")
                }
                Text(
                    if (openedFile != null) openedFile!!.name else "Desktop",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                if (openedFile != null) {
                    TextButton(onClick = { openedFile = null; openedBytes = null }) {
                        Text("Daftar")
                    }
                } else {
                    IconButton(onClick = { /* force recompose by reassigning */ current = current }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Muat ulang")
                    }
                }
            }
            val opened = openedFile
            if (opened != null) {
                val bytes = openedBytes
                LaunchedLoad(opened) { openedBytes = it }
                UniversalFilePreview(name = opened.name, file = opened, bytes = bytes)
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    // Breadcrumb sederhana
                    if (current != root) {
                        item {
                            TextButton(onClick = { current = current.parentFile ?: root }) {
                                Text(".. (naik)")
                            }
                        }
                    }
                    items(listDir(current), key = { it.absolutePath }) { f ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (f.isDirectory) current = f
                                    else {
                                        openedFile = f
                                        openedBytes = null
                                    }
                                },
                            colors = CardDefaults.cardColors(),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(if (f.isDirectory) "📁" else "📄")
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    f.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f),
                                )
                                if (!f.isDirectory) {
                                    Text(
                                        formatBytes(f.length()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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

@Composable
private fun LaunchedLoad(file: File, onLoaded: (ByteArray?) -> Unit) {
    androidx.compose.runtime.LaunchedEffect(file.absolutePath) {
        val b = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { file.readBytes() }.getOrNull()
        }
        onLoaded(b)
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024 -> "${bytes / 1024} KB"
    else -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
PY