package lu.andreasbraun.objectscan

import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import lu.andreasbraun.lensprobe.Px
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class SavedScan(val name: String, val pictures: Int, val bytes: Long)

/** Scans live in the app's own folder until they are exported as one ZIP into Downloads/ObjectScan. */
class ScanStore(private val context: Context) {

    private val root = File(context.filesDir, "scans").apply { mkdirs() }

    fun list(): List<SavedScan> = root.listFiles { f -> f.isDirectory }.orEmpty()
        .sortedByDescending { it.name }
        .map { info(it.name) }

    fun info(name: String): SavedScan {
        val dir = File(root, name)
        return SavedScan(name, File(dir, DETAIL).list()?.size ?: 0, dir.walkTopDown().filter { it.isFile }.sumOf { it.length() })
    }

    fun create(): String {
        val name = "scan-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        File(root, "$name/$DETAIL").mkdirs()
        File(root, "$name/$WIDE").mkdirs()
        return name
    }

    fun delete(name: String) = File(root, name).deleteRecursively()

    fun savePictures(name: String, file: String, frames: FramePair, detail: Px, wide: Px) {
        jpeg(frames.detail, detail, File(root, "$name/$DETAIL/$file"), 92)
        jpeg(frames.wide, wide, File(root, "$name/$WIDE/$file"), 85)
    }

    private fun jpeg(nv21: ByteArray, size: Px, file: File, quality: Int) {
        file.outputStream().buffered(1 shl 16).use {
            check(YuvImage(nv21, ImageFormat.NV21, size.w, size.h, null).compressToJpeg(Rect(0, 0, size.w, size.h), quality, it)) { "The picture could not be saved." }
        }
    }

    /** Replaces the description in one step, so that a crash never leaves half a file. */
    fun saveDescription(name: String, json: String) {
        val tmp = File(root, "$name/scan.json.tmp")
        tmp.writeText(json)
        check(tmp.renameTo(File(root, "$name/scan.json"))) { "The description could not be saved." }
    }

    fun export(name: String, progress: (Float) -> Unit): Uri {
        val dir = File(root, name)
        val files = dir.walkTopDown().filter { it.isFile && it.extension != "tmp" }.toList()
        val total = files.sumOf { it.length() }.coerceAtLeast(1)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "$name.zip")
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ObjectScan")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)) { "Downloads is not available." }
        try {
            checkNotNull(resolver.openOutputStream(uri)) { "Downloads is not available." }.buffered(1 shl 16).use { out ->
                ZipOutputStream(out).use { zip ->
                    // JPEGs don't get smaller, so only pack them together.
                    zip.setLevel(Deflater.NO_COMPRESSION)
                    var done = 0L
                    for (f in files) {
                        zip.putNextEntry(ZipEntry("$name/" + f.relativeTo(dir).invariantSeparatorsPath))
                        f.inputStream().use { it.copyTo(zip, 1 shl 16) }
                        zip.closeEntry()
                        done += f.length()
                        progress(done.toFloat() / total)
                    }
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private companion object {
        const val DETAIL = "images/detail"
        const val WIDE = "images/wide"
    }
}
