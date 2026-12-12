package com.example.domain

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

data class ExtractedBuildResult(
    val fileName: String,
    val localFile: File,
    val downloadsUri: String?,
    val sizeBytes: Long,
    val wasExtractedFromZip: Boolean,
    val artifactType: String,
    val mimeType: String
)

object ApkStorageHelper {

    private val primaryDeliverableExtensions = listOf(
        ".apk", ".exe", ".msi", ".aab", ".dmg", ".appimage", ".deb", ".rpm", ".jar"
    )

    private val auxiliaryExtensions = setOf(
        ".pdb", ".txt", ".md", ".log", ".sha256", ".sha1", ".asc", ".sig", ".yml", ".yaml", ".blockmap"
    )

    private val runtimeLibraryExtensions = setOf(
        ".dll", ".so", ".dylib", ".pak", ".dat", ".node", ".ocx"
    )

    suspend fun processDownloadedPayloadAndSave(
        context: Context,
        rawBytes: ByteArray,
        preferredBaseName: String,
        directAssetName: String? = null,
        onLog: (String) -> Unit
    ): ExtractedBuildResult = withContext(Dispatchers.IO) {
        val safeBase = preferredBaseName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
            .ifBlank { "build_output" }

        val buildsDir = File(context.filesDir, "apks").apply { mkdirs() }
        var wasZip = false

        val (finalName, finalBytes) = if (isZipHeader(rawBytes)) {
            val extracted = extractBestArtifactFromZipBytes(
                zipBytes = rawBytes,
                fallbackBase = safeBase,
                onLog = onLog
            )
            if (extracted != null) {
                wasZip = true
                extracted
            } else {
                // Multi-file archive (e.g., Windows portable bundle with DLLs or web dist/)
                val archiveName = directAssetName?.takeIf { it.endsWith(".zip", true) }
                    ?: "${safeBase}-build.zip"
                onLog("Arxiv ichida ko'p faylli paket aniqlandi — '$archiveName' sifatida saqlanmoqda.")
                archiveName to rawBytes
            }
        } else {
            val name = directAssetName?.takeIf { it.isNotBlank() } ?: "${safeBase}-build.bin"
            name to rawBytes
        }

        val artifactType = detectArtifactType(finalName)
        val mimeType = mimeTypeForFileName(finalName)

        val uniqueDiskName = "${System.currentTimeMillis()}_$finalName"
        val localFile = File(buildsDir, uniqueDiskName)
        localFile.writeBytes(finalBytes)

        val downloadsUri = saveToPublicDownloads(context, finalName, finalBytes, mimeType)

        ExtractedBuildResult(
            fileName = finalName,
            localFile = localFile,
            downloadsUri = downloadsUri,
            sizeBytes = localFile.length(),
            wasExtractedFromZip = wasZip,
            artifactType = artifactType,
            mimeType = mimeType
        )
    }

    suspend fun saveIconBytes(
        context: Context,
        iconBytes: ByteArray?,
        prefix: String
    ): String? = withContext(Dispatchers.IO) {
        if (iconBytes == null || iconBytes.isEmpty()) return@withContext null
        val iconsDir = File(context.filesDir, "icons").apply { mkdirs() }
        val safePrefix = prefix.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "icon" }
        val iconFile = File(iconsDir, "${safePrefix}_${System.currentTimeMillis()}.png")
        iconFile.writeBytes(iconBytes)
        iconFile.absolutePath
    }

    suspend fun saveToPublicDownloads(
        context: Context,
        fileName: String,
        bytes: ByteArray,
        mimeType: String = mimeTypeForFileName(fileName)
    ): String? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/APKForge")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching null
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri.toString()
            }.getOrNull()
        } else {
            null
        }
    }

    suspend fun copyLocalFileToUri(
        context: Context,
        localFilePath: String,
        targetUri: Uri
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(localFilePath)
            if (!file.exists()) return@runCatching false
            context.contentResolver.openOutputStream(targetUri)?.use { out ->
                file.inputStream().use { input ->
                    input.copyTo(out)
                }
            } != null
        }.getOrDefault(false)
    }

    fun buildShareFileIntent(context: Context, localFilePath: String, displayName: String): Intent? {
        val file = File(localFilePath)
        if (!file.exists()) return null
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeTypeForFileName(displayName)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, displayName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun detectArtifactType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            "apk" -> "APK"
            "aab" -> "AAB"
            "exe" -> "EXE"
            "msi" -> "MSI"
            "jar" -> "JAR"
            "dmg" -> "DMG"
            "deb" -> "DEB"
            "appimage" -> "APPIMAGE"
            "zip" -> "ZIP"
            else -> ext.uppercase(Locale.US).ifBlank { "FILE" }
        }
    }

    fun mimeTypeForFileName(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "apk" -> "application/vnd.android.package-archive"
            "exe" -> "application/vnd.microsoft.portable-executable"
            "msi" -> "application/x-msi"
            "jar" -> "application/java-archive"
            "zip" -> "application/zip"
            "pdf" -> "application/pdf"
            "deb" -> "application/vnd.debian.binary-package"
            else -> "application/octet-stream"
        }
    }

    private fun isZipHeader(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte()
    }

    internal fun extractBestArtifactFromZipBytes(
        zipBytes: ByteArray,
        fallbackBase: String,
        depth: Int = 0,
        onLog: (String) -> Unit = {}
    ): Pair<String, ByteArray>? {
        if (depth > 3) return null

        val files = mutableListOf<Pair<String, ByteArray>>()
        val nestedZips = mutableListOf<Pair<String, ByteArray>>()

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryName = entry.name.replace('\\', '/').substringAfterLast('/')
                if (!entry.isDirectory && entryName.isNotBlank()) {
                    val data = readAllBytes(zis)
                    if (entryName.endsWith(".zip", ignoreCase = true) ||
                        (isZipHeader(data) && !entryName.endsWith(".apk", true) &&
                            !entryName.endsWith(".aab", true) &&
                            !entryName.endsWith(".jar", true))
                    ) {
                        nestedZips.add(entryName to data)
                    } else {
                        files.add(entryName to data)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        // Check if there are runtime libraries (.dll/.so) alongside executables (e.g. Flutter Windows bundle)
        val hasRuntimeLibs = files.any { (name, _) ->
            runtimeLibraryExtensions.any { name.endsWith(it, ignoreCase = true) }
        }

        val apkCandidates = files.filter { (name, _) -> name.endsWith(".apk", ignoreCase = true) }
        if (apkCandidates.isNotEmpty()) {
            val chosen = apkCandidates.firstOrNull { it.first.contains("debug", true) }
                ?: apkCandidates.first()
            val cleanName = if (chosen.first.equals("app-debug.apk", ignoreCase = true)) {
                "${fallbackBase}-debug.apk"
            } else {
                chosen.first
            }
            onLog("Arxiv ichidan APK topildi va ajratib olindi: $cleanName")
            return cleanName to chosen.second
        }

        // Look for standalone EXE/MSI/AAB/JAR/etc.
        val deliverableCandidates = files.filter { (name, _) ->
            primaryDeliverableExtensions.any { ext -> name.endsWith(ext, ignoreCase = true) }
        }

        if (deliverableCandidates.isNotEmpty()) {
            val installerExe = deliverableCandidates.firstOrNull { (name, _) ->
                name.endsWith(".exe", true) &&
                    (name.contains("setup", true) || name.contains("installer", true) || name.contains("portable", true))
            }
            if (installerExe != null) {
                onLog("Arxiv ichidan o'rnatuvchi fayl ajratib olindi: ${installerExe.first}")
                return installerExe
            }

            if (!hasRuntimeLibs) {
                val chosen = deliverableCandidates
                    .filterNot { (name, _) ->
                        name.startsWith("unins", true) || name.startsWith("elevate", true)
                    }
                    .maxByOrNull { (_, bytes) -> bytes.size }
                    ?: deliverableCandidates.first()
                onLog("Arxiv ichidan tayyor fayl ajratib olindi: ${chosen.first}")
                return chosen
            } else {
                // Has DLLs alongside EXE (e.g. Flutter desktop bundle) -> keep full ZIP unless we shouldn't unwrap
                return null
            }
        }

        // If the ZIP has only 1 meaningful file (ignoring auxiliary metadata), unwrap it directly!
        val meaningfulFiles = files.filterNot { (name, _) ->
            auxiliaryExtensions.any { ext -> name.endsWith(ext, ignoreCase = true) }
        }
        if (meaningfulFiles.size == 1 && nestedZips.isEmpty()) {
            val single = meaningfulFiles.first()
            onLog("Arxiv ichidan tayyor fayl olindi: ${single.first}")
            return single
        }

        // Check nested ZIPs recursively
        for ((_, nestedBytes) in nestedZips) {
            val found = extractBestArtifactFromZipBytes(nestedBytes, fallbackBase, depth + 1, onLog)
            if (found != null) return found
        }

        return null
    }

    private fun readAllBytes(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var read = input.read(buf)
        while (read != -1) {
            out.write(buf, 0, read)
            read = input.read(buf)
        }
        return out.toByteArray()
    }
}
