package org.jellyfin.mobile.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import org.jellyfin.mobile.R
import org.jellyfin.mobile.data.entity.DownloadFiles
import org.jellyfin.mobile.downloads.DownloadStatus
import timber.log.Timber

class StorageManager(
    private val context: Context,
    private val appPreferences: AppPreferences
) {
    val defaultStorageLocation
        get() = Environment.getExternalStorageDirectory().resolve(context.getString(R.string.app_name_short)).toUri()

    fun getStorageLocation() = appPreferences.storageLocation?.toUri()?.let {
        DocumentFile.fromTreeUri(context, it)
    }

    fun isStorageLocationAccessible(): Boolean {
        val documentFile = getStorageLocation()
        return documentFile != null && documentFile.exists() && documentFile.canWrite()
    }

    fun changeStorageLocation(location: Uri): Boolean {
        if (appPreferences.storageLocation?.toUri() == location) return true

        return runCatching {
            context.contentResolver.takePersistableUriPermission(
                location,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )

            appPreferences.storageLocation = location.toString()
            getStorageLocation()?.let(::ensureNoMedia)
        }.onFailure { err ->
            Timber.e(err, "Failed to change storage location to $location")
        }.isFailure
    }

    fun verify(download: DownloadFiles): Boolean {
        if (download.files.isEmpty()) return false

        for (file in download.files) {
            if (file.status != DownloadStatus.DOWNLOADED) return false
            if (file.uri.scheme == "file") {
                val localPath = file.uri.path ?: return false
                val localFile = java.io.File(localPath)
                if (!localFile.exists() || localFile.length() <= 0L) return false
            } else {
                val documentFile = DocumentFile.fromSingleUri(context, file.uri)
                if (documentFile == null || !documentFile.exists()) {
                    return false
                }
                // For comic manifests (pages.json), file.size holds total bytes across all pages + manifest.
                val isComicManifest = file.fileName.equals("pages.json", ignoreCase = true)
                val sizeOk = if (isComicManifest) documentFile.length() > 0L else documentFile.length() == file.size
                if (!sizeOk) {
                    return false
                }
            }
        }

        return true
    }

    fun ensureNoMedia(documentFile: DocumentFile) {
        if (documentFile.findFile(NOMEDIA_FILE) == null) {
            runCatching { documentFile.createFile("", NOMEDIA_FILE) }
        }
    }

    companion object {
        const val NOMEDIA_FILE = ".nomedia"
    }
}
