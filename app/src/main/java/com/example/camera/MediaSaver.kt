package com.example.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.media.Image
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.SingleLogFileWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object MediaSaver {

    private val fileTimeFormat = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    fun saveJpegBytes(
        context: Context,
        bytes: ByteArray,
        lensId: String,
        lensShort: String
    ): Uri? {
        val filename = "OPTICA_${lensShort}_ID${lensId}_${fileTimeFormat.format(Date())}.jpg"
        return runCatching {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/OPTICA")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore.insert a retourné null pour $filename")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: throw IllegalStateException("Impossible d'ouvrir OutputStream pour $uri")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.INFO,
                title = "Photo JPEG enregistrée",
                symptom = "$filename (${bytes.size / 1024} Ko) sauvegardé dans Pictures/OPTICA",
                directCause = "Capture réussie sur ID=$lensId ($lensShort)",
                cameraId = lensId
            )
            uri
        }.onFailure { err ->
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Échec sauvegarde JPEG",
                symptom = err.message ?: err.javaClass.simpleName,
                directCause = "Erreur MediaStore lors de l'écriture de $filename",
                cameraId = lensId,
                technicalDetails = err.stackTraceToString().take(1200)
            )
        }.getOrNull()
    }

    fun saveRawDng(
        context: Context,
        image: Image,
        characteristics: CameraCharacteristics,
        captureResult: CaptureResult,
        lensId: String,
        lensShort: String
    ): Uri? {
        val filename = "OPTICA_${lensShort}_ID${lensId}_${fileTimeFormat.format(Date())}.dng"
        return runCatching {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/OPTICA/RAW")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore.insert null pour DNG $filename")
            resolver.openOutputStream(uri)?.use { out ->
                DngCreator(characteristics, captureResult).use { dng ->
                    dng.writeImage(out, image)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.INFO,
                title = "Photo RAW DNG enregistrée",
                symptom = "$filename sauvegardé dans Pictures/OPTICA/RAW",
                directCause = "Capture RAW_SENSOR réussie sur ID=$lensId ($lensShort)",
                cameraId = lensId
            )
            uri
        }.onFailure { err ->
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Échec sauvegarde RAW DNG",
                symptom = err.message ?: err.javaClass.simpleName,
                directCause = "DngCreator ou MediaStore a rejeté le flux RAW sur ID=$lensId",
                nestedCauses = listOf("Vérifier si le capteur supporte pleinement RAW_SENSOR + metadata DNG."),
                cameraId = lensId,
                technicalDetails = err.stackTraceToString().take(1200)
            )
        }.getOrNull()
    }

    fun createTempVideoFile(context: Context, lensId: String, lensShort: String): File {
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "OPTICA").apply {
            mkdirs()
        }
        return File(dir, "OPTICA_${lensShort}_ID${lensId}_${fileTimeFormat.format(Date())}.mp4")
    }

    fun publishVideoToMediaStore(context: Context, tempFile: File, lensId: String): Uri? {
        if (!tempFile.exists() || tempFile.length() == 0L) return null
        return runCatching {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, tempFile.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/OPTICA")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore.insert null pour vidéo ${tempFile.name}")
            resolver.openOutputStream(uri)?.use { out ->
                tempFile.inputStream().use { input -> input.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            tempFile.delete()
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.INFO,
                title = "Vidéo MP4 enregistrée",
                symptom = "${tempFile.name} publiée dans Movies/OPTICA",
                directCause = "Enregistrement vidéo terminé sur ID=$lensId",
                cameraId = lensId
            )
            uri
        }.onFailure { err ->
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Échec publication vidéo",
                symptom = err.message ?: err.javaClass.simpleName,
                directCause = "Erreur MediaStore lors du déplacement de ${tempFile.absolutePath}",
                cameraId = lensId
            )
        }.getOrNull()
    }
}
