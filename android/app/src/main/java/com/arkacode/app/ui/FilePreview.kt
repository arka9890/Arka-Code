package com.arkacode.app.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Ekstensi yang dianggap gambar. */
private val IMAGE_EXT = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

/** Ekstensi markdown. */
private val MARKDOWN_EXT = setOf("md", "markdown")

/** Ekstensi kode/teks. */
private val TEXT_EXT = setOf(
    "txt", "log", "json", "xml", "yaml", "yml", "toml", "ini", "cfg", "conf",
    "properties", "csv", "tsv", "kt", "java", "py", "js", "ts", "tsx", "jsx",
    "c", "cpp", "h", "hpp", "rs", "go", "sh", "bash", "zsh", "sql", "html",
    "css", "scss", "less", "gradle", "kts", "xml", "svg", "md",
)

/** Ekstensi video. */
private val VIDEO_EXT = setOf("mp4", "webm", "mkv", "avi", "mov", "m4v", "3gp")

/** Ekstensi PDF. */
private val PDF_EXT = setOf("pdf")

private fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

/**
 * Pratinjau universal berkas: gambar, teks/kode, markdown, PDF, video.
 *
 * [file] dipakai bila berkas ada di perangkat (tab Desktop). [bytes] dipakai
 * bila berkas dibaca dari server (tab Files). Salah satu boleh null; bila
 * keduanya null, tampil pesan gagal.
 */
@Composable
fun UniversalFilePreview(
    name: String,
    file: File? = null,
    bytes: ByteArray? = null,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val ext = extOf(name)
    when {
        ext in IMAGE_EXT -> ImagePreviewBlock(name, file, bytes, modifier)
        ext in MARKDOWN_EXT -> {
            val text = readText(file, bytes)
            if (text != null) MarkdownText(markdown = text) else FailText()
        }
        ext in TEXT_EXT -> {
            val text = readText(file, bytes)
            if (text != null) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = modifier,
                )
            } else FailText()
        }
        ext in PDF_EXT -> PdfPreviewBlock(name, file, bytes, modifier)
        ext in VIDEO_EXT -> VideoPreviewBlock(name, file, bytes, modifier)
        else -> {
            val text = readText(file, bytes)
            if (text != null) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = modifier,
                )
            } else {
                Text(
                    "Pratinjau tidak tersedia untuk .$ext",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = modifier,
                )
            }
        }
    }
}

@Composable
private fun ImagePreviewBlock(name: String, file: File?, bytes: ByteArray?, modifier: Modifier) {
    var bitmap by remember(name, file?.path, bytes?.size) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(name, file?.path, bytes?.size) { mutableStateOf(false) }
    LaunchedEffect(name, file?.path, bytes?.size) {
        val decoded = withContext(Dispatchers.IO) {
            if (file != null) decodePreviewFile(file, 2048)
            else if (bytes != null) decodePreview(bytes, 2048)
            else null
        }
        bitmap = decoded
        failed = decoded == null
    }
    when {
        bitmap != null -> Image(
            bitmap = bitmap as ImageBitmap,
            contentDescription = name,
            modifier = modifier.fillMaxWidth(),
        )
        failed -> FailText()
        else -> Box(Modifier.height(48.dp), contentAlignment = Alignment.Center) { /* loading */ }
    }
}

@Composable
private fun PdfPreviewBlock(name: String, file: File?, bytes: ByteArray?, modifier: Modifier) {
    val ctx = LocalContext.current
    var bitmap by remember(name, file?.path, bytes?.size) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(name, file?.path, bytes?.size) { mutableStateOf(false) }
    LaunchedEffect(name, file?.path, bytes?.size) {
        val decoded = withContext(Dispatchers.IO) {
            renderPdfFirstPage(ctx, file, bytes)
        }
        bitmap = decoded
        failed = decoded == null
    }
    when {
        bitmap != null -> Image(
            bitmap = bitmap as ImageBitmap,
            contentDescription = name,
            modifier = modifier.fillMaxWidth(),
        )
        failed -> Text(
            "Gagal menampilkan PDF",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier,
        )
        else -> Box(Modifier.height(48.dp), contentAlignment = Alignment.Center) { /* loading */ }
    }
}

@Composable
private fun VideoPreviewBlock(name: String, file: File?, bytes: ByteArray?, modifier: Modifier) {
    val ctx = LocalContext.current
    val holder = remember(name, file?.path, bytes?.size) { arrayOfNulls<VideoView>(1) }
    val targetFile = remember(name, file?.path, bytes?.size) {
        if (file != null) file
        else if (bytes != null) {
            // tulis ke cache supaya VideoView bisa membaca via URI
            val tmp = File(ctx.cacheDir, "preview_${name.hashCode()}.tmp")
            runCatching { tmp.writeBytes(bytes) }.getOrNull()
            tmp
        } else null
    }
    if (targetFile == null) {
        FailText()
        return
    }
    DisposableEffect(targetFile.path) {
        onDispose { runCatching { holder[0]?.stopPlayback() } }
    }
    Box(
        modifier
            .fillMaxWidth()
            .height(200.dp)
            .background(androidx.compose.ui.graphics.Color.Black),
    ) {
        AndroidView(
            factory = { c ->
                VideoView(c).apply {
                    setMediaController(MediaController(c).also { it.setAnchorView(this) })
                    runCatching {
                        setVideoURI(FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", targetFile))
                    }
                    holder[0] = this
                }
            },
            modifier = Modifier.fillMaxWidth().height(200.dp),
        )
    }
}

@Composable
private fun FailText() {
    Text(
        "Gagal menampilkan pratinjau",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun readText(file: File?, bytes: ByteArray?): String? {
    if (file != null) return runCatching { file.readText() }.getOrNull()
    if (bytes != null) return runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull()
    return null
}

private fun renderPdfFirstPage(ctx: Context, file: File?, bytes: ByteArray?): ImageBitmap? {
    val target = if (file != null) file else {
        if (bytes == null) return null
        val tmp = File(ctx.cacheDir, "preview_pdf_${bytes.size}.tmp")
        runCatching { tmp.writeBytes(bytes) }.getOrNull() ?: return null
        tmp
    }
    return runCatching {
        val pfd = ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        if (renderer.pageCount == 0) {
            renderer.close(); pfd.close(); return@runCatching null
        }
        val page = renderer.openPage(0)
        val bitmap = android.graphics.Bitmap.createBitmap(page.width, page.height, android.graphics.Bitmap.Config.ARGB_8888)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        page.close()
        renderer.close()
        pfd.close()
        bitmap.asImageBitmap()
    }.getOrNull()
}
