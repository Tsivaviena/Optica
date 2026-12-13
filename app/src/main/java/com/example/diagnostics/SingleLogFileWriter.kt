package com.example.diagnostics

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

object SingleLogFileWriter {

    private const val TAG = "OpticaLogger"
    private const val RELATIVE_DIR = "OPTICA/log"
    private const val FILE_NAME = "optica_diagnostic.txt"

    private val writeLock = Any()
    private val eventCounter = AtomicLong(0L)
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private var appContext: Context? = null
    private var activeLogFile: File? = null
    private var lastWriteError: String? = null
    private var crashHandlerInstalled = false

    @Volatile
    var lastActiveCameraId: String? = null

    @Volatile
    var lastActiveEngine: EngineMode = EngineMode.CAMERA2

    @Volatile
    var lastSessionPhase: String = "APP_STARTUP"

    private val _events = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    val events: StateFlow<List<DiagnosticEvent>> = _events.asStateFlow()

    private val _storageStatus = MutableStateFlow(
        LogStorageStatus(
            activePath = "/sdcard/$RELATIVE_DIR/$FILE_NAME",
            targetSdCardPath = "/sdcard/$RELATIVE_DIR/$FILE_NAME",
            isUsingSdCardTarget = false,
            hasAllFilesAccess = false,
            bytesWritten = 0L,
            eventCount = 0
        )
    )
    val storageStatus: StateFlow<LogStorageStatus> = _storageStatus.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
        synchronized(writeLock) {
            resolveAndPrepareTargetLocked(context.applicationContext, migratePrevious = false)
            appendRawLocked(
                buildString {
                    appendLine()
                    appendLine("================================================================================")
                    appendLine("OPTICA DIAGNOSTIC SESSION STARTED @ ${now()}")
                    appendLine("PID=${Process.myPid()} | PKG=${context.packageName} | SDK=${Build.VERSION.SDK_INT} (${Build.MODEL}/${Build.DEVICE})")
                    appendLine("LOG_DESTINATION=${activeLogFile?.absolutePath} (SdCardTarget=${isPrimarySdTarget()})")
                    appendLine("================================================================================")
                },
                forceSync = true
            )
        }
    }

    fun refreshDestination(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        synchronized(writeLock) {
            val previousFile = activeLogFile
            resolveAndPrepareTargetLocked(appCtx, migratePrevious = true, previousFile = previousFile)
            emitStatusLocked()
        }
    }

    fun hasAllFilesPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun resolveAndPrepareTargetLocked(
        context: Context,
        migratePrevious: Boolean,
        previousFile: File? = null
    ) {
        val sdCardRoot = Environment.getExternalStorageDirectory()
        val sdTargetDir = File(sdCardRoot, RELATIVE_DIR)
        val sdTargetFile = File(sdTargetDir, FILE_NAME)

        val chosenFile: File = try {
            if (!sdTargetDir.exists()) {
                sdTargetDir.mkdirs()
            }
            if (sdTargetDir.exists() && sdTargetDir.canWrite()) {
                if (!sdTargetFile.exists()) {
                    sdTargetFile.createNewFile()
                }
                if (sdTargetFile.canWrite()) {
                    lastWriteError = null
                    sdTargetFile
                } else {
                    throw SecurityException("Fichier non accessible en écriture: ${sdTargetFile.absolutePath}")
                }
            } else {
                throw SecurityException(
                    "Accès refusé sur ${sdTargetDir.absolutePath} (MANAGE_EXTERNAL_STORAGE=${hasAllFilesPermission(context)})"
                )
            }
        } catch (e: Exception) {
            lastWriteError = e.message ?: e.javaClass.simpleName
            val fallbackBase = context.getExternalFilesDir(null) ?: context.filesDir
            val fallbackDir = File(fallbackBase, RELATIVE_DIR)
            if (!fallbackDir.exists()) fallbackDir.mkdirs()
            File(fallbackDir, FILE_NAME)
        }

        if (migratePrevious && previousFile != null && previousFile.exists() &&
            previousFile.absolutePath != chosenFile.absolutePath &&
            chosenFile.absolutePath == sdTargetFile.absolutePath
        ) {
            runCatching {
                val existingContent = previousFile.readText()
                if (existingContent.isNotBlank()) {
                    FileOutputStream(chosenFile, true).use { fos ->
                        fos.write(
                            "\n--- MIGRATION DEPUIS STOCKAGE DE REPLI (${previousFile.absolutePath}) ---\n"
                                .toByteArray()
                        )
                        fos.write(existingContent.toByteArray())
                        fos.flush()
                        fos.fd.sync()
                    }
                    previousFile.delete()
                }
            }.onFailure {
                lastWriteError = "Migration partielle: ${it.message}"
            }
        }

        activeLogFile = chosenFile
        emitStatusLocked()
    }

    fun logEvent(
        severity: DiagnosticSeverity,
        title: String,
        symptom: String,
        directCause: String,
        nestedCauses: List<String> = emptyList(),
        remediation: String = "",
        engine: EngineMode? = lastActiveEngine,
        cameraId: String? = lastActiveCameraId,
        technicalDetails: String = ""
    ): DiagnosticEvent {
        val eventId = eventCounter.incrementAndGet()
        val ts = now()
        val event = DiagnosticEvent(
            id = eventId,
            timestamp = ts,
            severity = severity,
            engine = engine,
            cameraId = cameraId,
            title = title,
            symptom = symptom,
            directCause = directCause,
            nestedCauses = nestedCauses,
            remediation = remediation,
            technicalDetails = technicalDetails
        )

        val formattedBlock = buildString {
            appendLine()
            appendLine("--------------------------------------------------------------------------------")
            appendLine("[#$eventId][$ts][${severity.name}][Engine=${engine?.shortLabel ?: "SYS"}][CamID=${cameraId ?: "-"}][Phase=$lastSessionPhase]")
            appendLine("TITRE         : $title")
            appendLine("SYMPTOME      : $symptom")
            appendLine("CAUSE DIRECTE : $directCause")
            if (nestedCauses.isNotEmpty()) {
                appendLine("SOUS-CAUSES (PROBLEME DANS LE PROBLEME) :")
                nestedCauses.forEachIndexed { idx, sub ->
                    appendLine("  ${idx + 1}. $sub")
                }
            }
            if (remediation.isNotBlank()) {
                appendLine("REMEDIATION   : $remediation")
            }
            if (technicalDetails.isNotBlank()) {
                appendLine("DETAILS HAL / STACK :")
                technicalDetails.lines().forEach { line ->
                    appendLine("  | $line")
                }
            }
            appendLine("--------------------------------------------------------------------------------")
        }

        synchronized(writeLock) {
            appendRawLocked(formattedBlock, forceSync = severity >= DiagnosticSeverity.ERROR)
            val updated = (_events.value + event).takeLast(250)
            _events.value = updated
            emitStatusLocked()
        }

        when (severity) {
            DiagnosticSeverity.INFO -> Log.i(TAG, "[$cameraId] $title: $symptom")
            DiagnosticSeverity.WARN -> Log.w(TAG, "[$cameraId] $title: $symptom -> $directCause")
            DiagnosticSeverity.ERROR, DiagnosticSeverity.FATAL ->
                Log.e(TAG, "[$cameraId] $title: $symptom -> $directCause")
        }
        return event
    }

    fun appendRawSection(sectionHeader: String, body: String) {
        synchronized(writeLock) {
            appendRawLocked(
                buildString {
                    appendLine()
                    appendLine("==================== $sectionHeader @ ${now()} ====================")
                    appendLine(body.trimEnd())
                    appendLine("==================== END $sectionHeader ====================")
                },
                forceSync = false
            )
            emitStatusLocked()
        }
    }

    fun readFullLogTail(maxChars: Int = 60_000): String {
        synchronized(writeLock) {
            val file = activeLogFile ?: return ""
            if (!file.exists()) return ""
            return runCatching {
                val content = file.readText()
                if (content.length <= maxChars) content
                else "...[TRONQUÉ POUR AFFICHAGE, FICHIER COMPLET SUR DISQUE]...\n" + content.takeLast(maxChars)
            }.getOrElse { "Erreur de lecture du log: ${it.message}" }
        }
    }

    fun getActiveLogFile(): File? = activeLogFile

    fun clearLogs(context: Context) {
        synchronized(writeLock) {
            activeLogFile?.let { file ->
                runCatching { file.writeText("") }
            }
            _events.value = emptyList()
            eventCounter.set(0L)
            init(context)
        }
    }

    fun logBreadcrumb(
        phase: String,
        detail: String,
        engine: EngineMode? = lastActiveEngine,
        cameraId: String? = lastActiveCameraId
    ) {
        lastSessionPhase = phase
        val line = "[${now()}][BREADCRUMB][Engine=${engine?.shortLabel ?: "SYS"}][CamID=${cameraId ?: "-"}][Phase=$phase] $detail\n"
        synchronized(writeLock) {
            appendRawLocked(line, forceSync = false)
        }
        Log.d(TAG, "[$cameraId][$phase] $detail")
    }

    fun recordPreviousProcessExitIfNeeded(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            recordPreviousExitApi30(context.applicationContext)
        }.getOrDefault(false)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun recordPreviousExitApi30(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
        if (exits.isEmpty()) return false

        val prefs = context.getSharedPreferences("optica_exit_prefs", Context.MODE_PRIVATE)
        val lastRecordedTs = prefs.getLong("last_recorded_exit_ts", 0L)
        val latest = exits.firstOrNull() ?: return false
        if (latest.timestamp <= lastRecordedTs) return false

        prefs.edit().putLong("last_recorded_exit_ts", latest.timestamp).apply()

        val abnormalReasons = setOf(
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_UNKNOWN
        )
        val isAbnormal = latest.reason in abnormalReasons ||
            (latest.reason == ApplicationExitInfo.REASON_LOW_MEMORY) ||
            (latest.reason == ApplicationExitInfo.REASON_OTHER && latest.status != 0)
        if (!isAbnormal) return false

        val reasonLabel = when (latest.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE (SIGSEGV/SIGABRT/tombstone)"
            ApplicationExitInfo.REASON_CRASH -> "CRASH_JVM"
            ApplicationExitInfo.REASON_ANR -> "ANR (Main Thread bloqué)"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED (tué par signal OS)"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY / LMK"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_OTHER -> "OTHER (status=${latest.status})"
            else -> "REASON_${latest.reason}"
        }
        val signalName = decodePosixSignal(latest.status)
        val exitDate = dateFormat.format(Date(latest.timestamp))
        val traceExcerpt = runCatching {
            latest.traceInputStream?.bufferedReader()?.use { reader ->
                reader.readText().take(8_000)
            }
        }.getOrNull().orEmpty()

        val severity = if (latest.reason == ApplicationExitInfo.REASON_LOW_MEMORY) {
            DiagnosticSeverity.WARN
        } else {
            DiagnosticSeverity.FATAL
        }

        logEvent(
            severity = severity,
            title = "Arrêt anormal session précédente détecté ($reasonLabel)",
            symptom = "Exit @$exitDate | PID=${latest.pid} | Status=${latest.status}$signalName | Desc=${latest.description ?: "(aucune)"}",
            directCause = when (latest.reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE ->
                    "Crash natif C/C++ (contournant Java UncaughtExceptionHandler) — souvent lié à Surface/TextureView/HWUI ou au HAL CamX/MediaRecorder."
                ApplicationExitInfo.REASON_ANR ->
                    "Le thread UI a été bloqué trop longtemps (attente Surface/Camera2/IPC HAL)."
                ApplicationExitInfo.REASON_CRASH ->
                    "Exception JVM fatale lors de l'exécution précédente."
                else ->
                    "Processus terminé anormalement par le système ($reasonLabel)."
            },
            nestedCauses = listOfNotNull(
                "Importance processus=${latest.importance}, PSS=${latest.pss}KB, RSS=${latest.rss}KB",
                latest.description?.takeIf { it.isNotBlank() }?.let { "Description système: $it" }
            ),
            remediation = "Comparer avec le dernier [BREADCRUMB] ci-dessus dans le journal pour identifier l'action exacte qui a déclenché l'arrêt.",
            engine = null,
            cameraId = null,
            technicalDetails = if (traceExcerpt.isNotBlank()) {
                "=== APPLICATION_EXIT_TRACE ===\n$traceExcerpt"
            } else {
                "(aucune trace tombstone attachée par Android pour ce exitInfo)"
            }
        )
        return true
    }

    private fun decodePosixSignal(status: Int): String {
        val sig = if (status > 128) status - 128 else status
        val name = when (sig) {
            4 -> "SIGILL"
            6 -> "SIGABRT"
            7 -> "SIGBUS"
            9 -> "SIGKILL"
            11 -> "SIGSEGV"
            15 -> "SIGTERM"
            else -> return ""
        }
        return " [$name]"
    }

    fun installUncaughtCrashHandler(context: Context) {
        if (crashHandlerInstalled) return
        crashHandlerInstalled = true
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        appContext = context.applicationContext

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stackText = sw.toString()
                val causeChain = buildCauseChain(throwable)
                val crashedPhase = lastSessionPhase

                lastSessionPhase = "UNCAUGHT_CRASH"
                // Write and fsync the JVM crash IMMEDIATELY before spawning logcat so nothing is lost
                // if the OS kills the process mid-logcat.
                logEvent(
                    severity = DiagnosticSeverity.FATAL,
                    title = "CRASH FATAL NON CAPTURE (${throwable.javaClass.simpleName})",
                    symptom = "Arrêt brutal sur le thread '${thread.name}' : ${throwable.message ?: "aucun message"}",
                    directCause = causeChain.firstOrNull() ?: throwable.javaClass.name,
                    nestedCauses = causeChain.drop(1) + listOf(
                        "Caméra active lors du crash: ID=${lastActiveCameraId ?: "aucune"}, Moteur=${lastActiveEngine.shortLabel}",
                        "Dernière phase avant crash: $crashedPhase"
                    ),
                    remediation = "Consulter la trace complète ci-dessous pour identifier le composant responsable.",
                    engine = lastActiveEngine,
                    cameraId = lastActiveCameraId,
                    technicalDetails = "=== STACKTRACE ===\n$stackText"
                )

                val logcatExcerpt = runCatching { RootHalProbe.captureQuickLogcatSync(lines = 120) }.getOrDefault("")
                if (logcatExcerpt.isNotBlank()) {
                    synchronized(writeLock) {
                        appendRawLocked(
                            "\n==================== PRE_CRASH_LOGCAT @ ${now()} ====================\n$logcatExcerpt\n==================== END PRE_CRASH_LOGCAT ====================\n",
                            forceSync = true
                        )
                    }
                }
            } catch (_: Throwable) {
                // Never mask original crash handler
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun buildCauseChain(throwable: Throwable): List<String> {
        val list = mutableListOf<String>()
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 8) {
            list.add("Niveau $depth: ${current.javaClass.name}: ${current.message ?: "(null)"}")
            current = current.cause
            depth++
        }
        return list
    }

    private fun appendRawLocked(text: String, forceSync: Boolean) {
        val ctx = appContext
        if (activeLogFile == null && ctx != null) {
            resolveAndPrepareTargetLocked(ctx, migratePrevious = false)
        }
        val target = activeLogFile ?: return
        try {
            target.parentFile?.mkdirs()
            FileOutputStream(target, true).use { fos ->
                val writer = BufferedWriter(OutputStreamWriter(fos, Charsets.UTF_8))
                writer.write(text)
                writer.flush()
                if (forceSync) {
                    runCatching { fos.fd.sync() }
                }
            }
            lastWriteError = null
        } catch (e: Exception) {
            lastWriteError = "${e.javaClass.simpleName}: ${e.message}"
            if (ctx != null) {
                val emergencyDir = File(ctx.filesDir, RELATIVE_DIR).apply { mkdirs() }
                val emergencyFile = File(emergencyDir, FILE_NAME)
                if (emergencyFile.absolutePath != target.absolutePath) {
                    activeLogFile = emergencyFile
                    runCatching {
                        FileOutputStream(emergencyFile, true).use { fos ->
                            fos.write(text.toByteArray())
                            fos.flush()
                        }
                    }
                }
            }
        }
    }

    private fun isPrimarySdTarget(): Boolean {
        val expected = File(Environment.getExternalStorageDirectory(), "$RELATIVE_DIR/$FILE_NAME").absolutePath
        return activeLogFile?.absolutePath == expected
    }

    private fun emitStatusLocked() {
        val ctx = appContext
        val file = activeLogFile
        val expectedSd = File(Environment.getExternalStorageDirectory(), "$RELATIVE_DIR/$FILE_NAME").absolutePath
        _storageStatus.value = LogStorageStatus(
            activePath = file?.absolutePath ?: expectedSd,
            targetSdCardPath = expectedSd,
            isUsingSdCardTarget = file?.absolutePath == expectedSd,
            hasAllFilesAccess = ctx?.let { hasAllFilesPermission(it) } ?: false,
            bytesWritten = file?.length() ?: 0L,
            eventCount = eventCounter.get().toInt(),
            lastWriteError = lastWriteError
        )
    }

    private fun now(): String = dateFormat.format(Date())
}
