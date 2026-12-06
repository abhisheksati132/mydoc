package com.abhisheksati.mydoc.data.local

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.database.Cursor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import com.abhisheksati.mydoc.util.DocumentIdentity
import com.abhisheksati.mydoc.util.copyBounded

data class ResolvedDocument(
    val file: File,
    val newResolvedUri: Uri? = null,
    val source: String,
    val isFromOfflineCache: Boolean = (source == "saved_docs_key")
)

object DocumentStreamResolver {

    /**
     * Resolves and copies any document URI into a target cache file using resilient multi-tier fallback:
     * 1. Direct ContentResolver or File stream
     * 2. Persistent internal offline cache (`filesDir/saved_docs`)
     * 3. MediaStore ID resolution from MediaDocumentsProvider URIs
     * 4. Primary storage relative path resolution
     *
     * Note: Arbitrary filename fallback in MediaStore/Downloads is strictly prohibited to prevent serving wrong documents.
     */
    fun resolveToCacheFile(
        context: Context,
        uri: Uri?,
        displayName: String?,
        targetCacheFile: File
    ): Result<ResolvedDocument> {
        if (uri == null) {
            return Result.failure(java.io.FileNotFoundException("Unable to access or locate file stream for null Uri"))
        }
        val streamResult = openStreamWithFallback(context, uri)
            ?: return Result.failure(
                // The bytes were never opened, so nothing here says anything about the file's
                // health. Calling this "damaged" sends people to a converter for a permission
                // problem; the audit's own principle is that a failure names its real cause.
                com.abhisheksati.mydoc.domain.model.DocumentLoadException(
                    com.abhisheksati.mydoc.domain.model.LoadFailure.PERMISSION_EXPIRED,
                    "MyDoc could not open this file. It was never read, so it is not known to be damaged."
                )
            )

        return runCatching {
            streamResult.stream.use { input ->
                targetCacheFile.outputStream().use { output ->
                    input.copyBounded(output)
                }
            }

            if (targetCacheFile.length() == 0L) {
                targetCacheFile.delete()
                throw java.io.IOException("File could not be loaded or is empty (0 bytes)")
            }

            // Immediately cache into saved_docs as permanent backup if not already present,
            // and overwrite cached copy when a fresh live stream is obtained from the original external source
            try {
                val savedDocsDir = File(context.filesDir, "saved_docs").apply { mkdirs() }
                val cacheName = DocumentIdentity.savedDocsName(uri.toString(), displayName)
                val backupFile = File(savedDocsDir, cacheName)
                val metaFile = File(savedDocsDir, "$cacheName.meta")
                val stamp = if (streamResult.source != "saved_docs_key") sourceStamp(context, uri) else null
                synchronized(savedDocsLock) {
                    if (streamResult.source != "saved_docs_key") {
                        val tmpBackup = File(savedDocsDir, "$cacheName.${java.util.UUID.randomUUID()}.tmp")
                        try {
                            targetCacheFile.copyTo(tmpBackup, overwrite = true)
                            if (tmpBackup.exists() && tmpBackup.length() > 0L) {
                                if (!tmpBackup.renameTo(backupFile)) {
                                    tmpBackup.copyTo(backupFile, overwrite = true)
                                    tmpBackup.delete()
                                }
                                val now = System.currentTimeMillis()
                                backupFile.setLastModified(now)
                                val metaTmp = File(savedDocsDir, "${metaFile.name}.${java.util.UUID.randomUUID()}.tmp")
                                try {
                                    metaTmp.writeText(OfflineCopyPolicy.format(
                                        OfflineCopyStamp(stamp!!.first, stamp.second)
                                    ))
                                    if (!metaTmp.renameTo(metaFile)) {
                                        metaTmp.copyTo(metaFile, overwrite = true)
                                        metaTmp.delete()
                                    }
                                } finally {
                                    if (metaTmp.exists()) metaTmp.delete()
                                }
                            }
                        } finally {
                            if (tmpBackup.exists()) tmpBackup.delete()
                        }
                    } else if (backupFile.isFile) {
                        touchSavedCopyLocked(backupFile)
                    }
                    trimSavedDocsCacheLocked(savedDocsDir)
                }
            } catch (_: Exception) {}

            ResolvedDocument(
                file = targetCacheFile,
                newResolvedUri = streamResult.newUri,
                source = streamResult.source
            )
        }
    }

    /**
     * Size and modification time of the document behind [uri]. Conversion caches key on this so a
     * replaced or edited file can never be served the previous file's conversion.
     */
    fun sourceStamp(context: Context, uri: Uri?): Pair<Long, Long> {
        if (uri == null) return 0L to 0L
        if (uri.scheme == "file") {
            val file = uri.path?.let(::File)
            if (file != null && file.isFile) return file.length() to file.lastModified()
        }
        return runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@runCatching 0L to 0L
                readLongColumn(cursor, OpenableColumns.SIZE) to
                    readLongColumn(cursor, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            } ?: (0L to 0L)
        }.getOrDefault(0L to 0L)
    }

    private fun readLongColumn(cursor: Cursor, column: String): Long {
        val index = cursor.getColumnIndex(column)
        return if (index < 0 || cursor.isNull(index)) 0L else cursor.getLong(index)
    }

    fun openStream(
        context: Context,
        uri: Uri?
    ): InputStream? {
        if (uri == null) return null
        return openStreamWithFallback(context, uri)?.stream
    }

    private data class StreamResult(
        val stream: InputStream,
        val newUri: Uri?,
        val source: String
    )

    private fun openStreamWithFallback(
        context: Context,
        uri: Uri
    ): StreamResult? {
        val uriString = uri.toString()

        // Tier 1: Direct File or ContentResolver
        try {
            if (uri.scheme == "file" || uri.scheme.isNullOrEmpty()) {
                val filePath = uri.path ?: uriString
                val file = File(filePath)
                if (file.exists() && file.canRead() && file.length() > 0L) {
                    return StreamResult(FileInputStream(file), null, "direct_file")
                }
            } else if (uri.scheme == "content") {
                val cr = runCatching { context.contentResolver }.getOrNull()
                val stream = runCatching { cr?.openInputStream(uri) }.getOrNull()
                if (stream != null) {
                    return StreamResult(stream, null, "content_resolver")
                }
                val pfd = runCatching { cr?.openFileDescriptor(uri, "r") }.getOrNull()
                if (pfd != null) {
                    return StreamResult(ParcelFileDescriptor.AutoCloseInputStream(pfd), null, "pfd")
                }
            }
        } catch (e: Throwable) {
            // Permission denial, revoked grant, or missing file
        }

        // Tier 2: Internal persistent cache in saved_docs, matched on the URI digest only
        try {
            val savedDocsDir = File(context.filesDir, "saved_docs")
            if (savedDocsDir.exists() && savedDocsDir.isDirectory) {
                val stream = synchronized(savedDocsLock) {
                    val files = savedDocsDir.listFiles() ?: emptyArray()
                    val byKey = files.firstOrNull {
                        !OfflineCopyPolicy.isMetaFile(it.name) &&
                        !it.name.endsWith(".tmp") &&
                        !it.name.contains(".tmp") &&
                        !it.name.endsWith(".part") &&
                        DocumentIdentity.isSavedCopyOf(it, uriString)
                    }
                    byKey?.let {
                        touchSavedCopyLocked(it)
                        FileInputStream(it)
                    }
                }
                if (stream != null) {
                    return StreamResult(stream, null, "saved_docs_key")
                }
            }
        } catch (_: Throwable) {}

        // Tier 3: Parse MediaStore ID from MediaDocumentsProvider
        try {
            val authority = runCatching { uri.authority }.getOrNull().orEmpty()
            val isPlatformMediaProvider =
                authority == MediaStore.AUTHORITY ||
                    authority == "com.android.providers.media.documents" ||
                    authority == "com.android.providers.downloads.documents"
            val docId = if (isPlatformMediaProvider) {
                runCatching { android.provider.DocumentsContract.getDocumentId(uri) }.getOrNull()
                    ?: uri.encodedPath?.let { Uri.decode(it) }?.substringAfterLast('/')
            } else null
            if (isPlatformMediaProvider && docId != null && docId.contains("document:")) {
                val id = docId.substringAfterLast("document:").toLongOrNull()
                if (id != null) {
                    val cr = runCatching { context.contentResolver }.getOrNull()
                    if (cr != null) {
                        // Try MediaStore.Files
                        val mediaUri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id)
                        try {
                            val stream = cr.openInputStream(mediaUri)
                            if (stream != null) {
                                return StreamResult(stream, mediaUri, "mediastore_files_id")
                            }
                        } catch (e: Throwable) {}

                        // Try MediaStore.Downloads (API 29+)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            try {
                                val dlUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                                val stream = cr.openInputStream(dlUri)
                                if (stream != null) {
                                    return StreamResult(stream, dlUri, "mediastore_downloads_id")
                                }
                            } catch (e: Throwable) {}
                        }

                        // Query MediaStore for direct file path column _data
                        try {
                            val projection = arrayOf(MediaStore.Files.FileColumns.DATA)
                            cr.query(
                                MediaStore.Files.getContentUri("external"),
                                projection,
                                "${MediaStore.Files.FileColumns._ID} = ?",
                                arrayOf(id.toString()),
                                null
                            )?.use { cursor ->
                                if (cursor.moveToFirst()) {
                                    val dataIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                                    if (dataIdx != -1) {
                                        val dataPath = cursor.getString(dataIdx)
                                        if (!dataPath.isNullOrBlank()) {
                                            val f = File(dataPath)
                                            if (f.exists() && f.canRead() && f.length() > 0L) {
                                                return StreamResult(FileInputStream(f), Uri.fromFile(f), "mediastore_data_path")
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (e: Throwable) {}
                    }
                }
            }
        } catch (e: Throwable) {}

        // Tier 4: Parse primary external storage relative path
        // e.g. content://com.android.externalstorage.documents/document/primary%3ADownload%2Freport-1.pdf
        try {
            val relPath = primaryExternalStoragePath(uri.toString())
            if (relPath != null) {
                val roots = listOfNotNull(
                    Environment.getExternalStorageDirectory()?.takeIf { it.isDirectory },
                    File("/storage/emulated/0").takeIf { it.isDirectory }
                )
                for (root in roots) {
                    // The relative part arrives from an untrusted content URI, so it is resolved and
                    // checked for containment instead of being appended: a document id of
                    // "primary:../../..<path>" used to reach any readable file on the device.
                    val resolved = externalStorageChild(root, relPath) ?: continue
                    if (resolved.exists() && resolved.canRead() && resolved.length() > 0L) {
                        return StreamResult(FileInputStream(resolved), Uri.fromFile(resolved), "external_storage_path")
                    }
                }
            }
        } catch (e: Throwable) {}

        return null
    }

    /** Accept only the external-storage provider's document id, never query/fragment text. */
    internal fun primaryExternalStoragePath(value: String): String? = runCatching {
        val uri = java.net.URI(value)
        if (uri.scheme != "content" || uri.rawAuthority != "com.android.externalstorage.documents") return null
        val path = uri.rawPath ?: return null
        val encodedId = when {
            path.startsWith("/document/") -> path.removePrefix("/document/")
            path.startsWith("/tree/") && "/document/" in path -> path.substringAfter("/document/")
            else -> return null
        }
        // URI path segments use percent encoding, not application/x-www-form-urlencoded '+'.
        val id = java.net.URLDecoder.decode(encodedId.replace("+", "%2B"), "UTF-8")
        id.takeIf { it.startsWith("primary:") }?.removePrefix("primary:")
    }.getOrNull()

    /**
     * [relativePath] resolved inside [root], or null when it is absolute, empty, or escapes the root
     * through `..` or a symlink. Canonicalising before the comparison is what makes `a/../b` safe.
     */
    internal fun externalStorageChild(root: File, relativePath: String): File? {
        if (relativePath.isBlank() || relativePath.startsWith("/") || relativePath.startsWith("\\")) {
            return null
        }
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return null
        val candidate = runCatching { File(canonicalRoot, relativePath).canonicalFile }.getOrNull()
            ?: return null
        if (candidate == canonicalRoot) return null
        // Canonical paths carry no trailing separator except for a filesystem root, so the boundary
        // character has to be added before the comparison — otherwise `/a` would contain `/ab/x`.
        val rootPath = canonicalRoot.path
        val prefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
        return candidate.takeIf { it.path.startsWith(prefix) }
    }

    const val MAX_SAVED_DOCS_COUNT = 50
    const val MAX_SAVED_DOCS_BYTES = 100L * 1024 * 1024 // 100 MB

    private val savedDocsLock = Any()

    /**
     * Mark [copy] as just used for cache trimming. The stamp lives on the meta sidecar: the copy's
     * own modification time is its content identity, and moving it on every read made the text
     * indexer treat an unchanged document as edited and re-extract it on every open.
     */
    fun touchSavedCopy(copy: File) = synchronized(savedDocsLock) { touchSavedCopyLocked(copy) }

    private fun touchSavedCopyLocked(copy: File) {
        val meta = java.io.File(copy.parentFile, OfflineCopyPolicy.metaFileFor(copy.name))
        if (meta.exists()) meta.setLastModified(System.currentTimeMillis())
        else copy.setLastModified(System.currentTimeMillis())
    }

    private fun savedCopyLastUsed(copy: File): Long {
        val meta = java.io.File(copy.parentFile, OfflineCopyPolicy.metaFileFor(copy.name))
        return if (meta.exists()) meta.lastModified() else copy.lastModified()
    }

    fun trimSavedDocsCache(savedDocsDir: File) = synchronized(savedDocsLock) {
        trimSavedDocsCacheLocked(savedDocsDir)
    }

    private fun trimSavedDocsCacheLocked(savedDocsDir: File) {
        // The sidecars are bookkeeping, not cached documents: they must not occupy a slot in the
        // count or the byte budget, and they go away with the copy they describe.
        val all = savedDocsDir.listFiles()?.filter { it.isFile } ?: return
        val files = all.filterNot { OfflineCopyPolicy.isMetaFile(it.name) }
        var totalBytes = files.sumOf { it.length() }
        var count = files.size
        if (count <= MAX_SAVED_DOCS_COUNT && totalBytes <= MAX_SAVED_DOCS_BYTES) return

        val sorted = files.sortedBy { savedCopyLastUsed(it) }
        for (f in sorted) {
            if (count > MAX_SAVED_DOCS_COUNT || totalBytes > MAX_SAVED_DOCS_BYTES) {
                val len = f.length()
                if (f.delete()) {
                    java.io.File(f.parentFile, OfflineCopyPolicy.metaFileFor(f.name)).delete()
                    totalBytes -= len
                    count--
                }
            } else {
                break
            }
        }
    }
}
