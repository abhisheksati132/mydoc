package com.abhisheksati.mydoc.util

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private fun authority(context: Context) = "${context.packageName}.fileprovider"

/**
 * Returns a URI another app can read. Content URIs pass through; file URIs are exposed
 * through FileProvider, falling back to a copy in cache/shared when the file sits outside
 * the configured provider paths. Disk cleanup and copy run off the main thread.
 */
suspend fun Uri.toShareableUri(context: Context): Uri? = withContext(Dispatchers.IO) {
    if (scheme == "content") return@withContext this@toShareableUri
    if (scheme != null && scheme != "file") return@withContext null
    val path = path ?: return@withContext null
    val file = File(path)
    if (!file.isFile) return@withContext null

    runCatching { FileProvider.getUriForFile(context, authority(context), file) }
        .getOrNull()
        ?.let { return@withContext it }

    runCatching {
        // Opportunistic cleanup of stale shared directories. A recipient may open a handoff days
        // later, so keep staged copies for a week before reclaiming them; 24h deleted live shares.
        val rootShared = File(context.cacheDir, "shared")
        if (rootShared.isDirectory) {
            val cutoff = System.currentTimeMillis() - 7L * 86_400_000L
            rootShared.listFiles()?.forEach { dir ->
                // Guard dedicated subdirectories like archive-previews or installers from opportunistic wipe
                if (dir.name == "archive-previews" || dir.name == "installers") return@forEach
                if (dir.isDirectory && dir.lastModified() < cutoff) {
                    dir.deleteRecursively()
                }
            }
        }
        // One directory per handoff: a basename-only staging path made two same-named files share a
        // URI, so the recipient got the last copy twice and an earlier grant could read it.
        val sharedDir = File(rootShared, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
        val copy = File(sharedDir, file.name)
        file.copyTo(copy, overwrite = false)
        FileProvider.getUriForFile(context, authority(context), copy)
    }.getOrNull()
}

suspend fun shareFile(context: Context, uri: Uri, mimeType: String, title: String): Boolean {
    val safeUri = uri.toShareableUri(context) ?: return false
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, safeUri)
        clipData = ClipData.newRawUri(null, safeUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return withContext(Dispatchers.Main.immediate) {
        runCatching { context.startActivity(Intent.createChooser(intent, title)) }.isSuccess
    }
}

/**
 * Multiple attachments need ACTION_SEND_MULTIPLE, but receivers only get read grants for the
 * URIs the chooser can see, so every URI goes into the clip data as well as the extra.
 */
suspend fun shareUris(context: Context, uris: List<Uri>, title: String): Boolean {
    val safeUris = uris.mapNotNull { it.toShareableUri(context) }
    if (safeUris.isEmpty()) return false
    val intent = if (safeUris.size == 1) {
        Intent(Intent.ACTION_SEND).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_STREAM, safeUris[0])
            clipData = ClipData.newRawUri(null, safeUris[0])
        }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(safeUris))
            clipData = ClipData("Shared documents", arrayOf("*/*"), ClipData.Item(safeUris[0])).apply {
                safeUris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
        }
    }
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return withContext(Dispatchers.Main.immediate) {
        runCatching { context.startActivity(Intent.createChooser(intent, title)) }.isSuccess
    }
}

suspend fun openFile(context: Context, uri: Uri, mimeType: String, title: String = "Open with"): Boolean {
    val safeUri = uri.toShareableUri(context) ?: return false
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(safeUri, mimeType)
        clipData = ClipData.newRawUri(null, safeUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return withContext(Dispatchers.Main.immediate) {
        runCatching { context.startActivity(Intent.createChooser(intent, title)) }.isSuccess
    }
}
