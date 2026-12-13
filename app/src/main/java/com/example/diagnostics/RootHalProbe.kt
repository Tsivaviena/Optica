package com.example.diagnostics

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object RootHalProbe {

    fun collectSystemHalAudit(context: Context): SystemHalAudit {
        val pkg = context.packageName
        val auxList = getProp("vendor.camera.aux.packagelist")
        val privList = getProp("persist.vendor.camera.privapp.list")
        val disableZsl = getProp("camera.disable_zsl_mode")
        val mistCam = getProp("ro.mist.camera")
        val productDevice = getProp("ro.product.device").ifBlank { Build.DEVICE }
        val deviceModel = getProp("ro.product.model").ifBlank { Build.MODEL }
        val fingerprint = getProp("ro.build.fingerprint").ifBlank { Build.FINGERPRINT }

        val auxTokens = auxList.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val whitelisted = auxTokens.contains(pkg) || auxList.isBlank()
        val rooted = checkRootQuick()

        return SystemHalAudit(
            deviceModel = deviceModel,
            productDevice = productDevice,
            buildFingerprint = fingerprint,
            packageName = pkg,
            auxPackageList = auxList.ifBlank { "(non défini ou masqué par SELinux)" },
            privAppList = privList.ifBlank { "(non défini)" },
            isPackageWhitelisted = whitelisted,
            disableZslProp = disableZsl.ifBlank { "(non défini)" },
            mistCameraProp = mistCam.ifBlank { "(non défini)" },
            isRootAvailable = rooted
        )
    }

    suspend fun captureFullHalDiagnostics(context: Context): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        sb.appendLine("=== SYSTEM & CAMERA PROPS ===")
        val propKeys = listOf(
            "ro.product.device",
            "ro.product.model",
            "ro.mist.camera",
            "vendor.camera.aux.packagelist",
            "persist.vendor.camera.privapp.list",
            "camera.disable_zsl_mode",
            "persist.vendor.camera.expose.aux",
            "persist.camera.HAL3.enabled",
            "persist.vendor.camera.ois.mode",
            "vendor.camera.hal.debug"
        )
        propKeys.forEach { key ->
            val v = getProp(key)
            if (v.isNotBlank()) {
                sb.appendLine("$key = $v")
            }
        }

        sb.appendLine()
        sb.appendLine("=== APP LOGCAT CAMERA FILTERED (NON-ROOT) ===")
        sb.appendLine(captureQuickLogcatSync(lines = 260))

        if (checkRootQuick()) {
            sb.appendLine()
            sb.appendLine("=== ROOT SU: CAMX / CHI / CAMERASERVICE LOGCAT ===")
            val rootLogcat = runCommandWithTimeout(
                listOf(
                    "su", "-c",
                    "logcat -d -t 300 -v threadtime -s CamX:V CHI:V CameraService:V QCamera3HWI:V mm-camera:V Camera2Client:V AndroidRuntime:E"
                ),
                timeoutMs = 3500
            )
            sb.appendLine(rootLogcat.ifBlank { "(aucune trace récente sur les tags HAL)" })

            sb.appendLine()
            sb.appendLine("=== ROOT SU: CAMX OVERRIDE SETTINGS ===")
            val camxOverrides = runCommandWithTimeout(
                listOf("su", "-c", "cat /vendor/etc/camera/camxoverridesettings.txt 2>/dev/null || echo '(absent)'"),
                timeoutMs = 2000
            )
            sb.appendLine(camxOverrides.take(4000))

            sb.appendLine()
            sb.appendLine("=== ROOT SU: DUMPSYS MEDIA.CAMERA (CLIENTS & ERREURS) ===")
            val dumpsys = runCommandWithTimeout(
                listOf(
                    "su", "-c",
                    "dumpsys media.camera | grep -E 'Number of camera devices|Device [0-9]+|Camera ID:|Active Camera|Client|Resource cost|Error|status|recent|Prior|Logical' -A 2 | head -n 180"
                ),
                timeoutMs = 4000
            )
            sb.appendLine(dumpsys.ifBlank { "(dumpsys media.camera vide ou timeout)" })
        } else {
            sb.appendLine()
            sb.appendLine("=== ROOT SU ===")
            sb.appendLine("Accès root 'su' non disponible ou refusé. Seules les traces applicatives + CameraCharacteristics sont capturées.")
        }

        val result = sb.toString()
        SingleLogFileWriter.appendRawSection("HAL_PROPS_LOGCAT_DUMPSYS", result)
        result
    }

    fun captureQuickLogcatSync(lines: Int = 150): String {
        return runCommandWithTimeout(
            listOf(
                "logcat", "-d", "-t", lines.toString(), "-v", "time",
                "OpticaLogger:V", "OpticaCam2:V", "OpticaCamX:V",
                "CameraManagerGlobal:V", "CameraDevice:V", "CameraCaptureSession:V",
                "CameraX:V", "Camera2CameraImpl:V", "UseCase:V",
                "CamX:W", "CameraService:W", "AndroidRuntime:E", "*:S"
            ),
            timeoutMs = 900
        ).ifBlank {
            runCommandWithTimeout(listOf("logcat", "-d", "-t", "80"), timeoutMs = 800)
        }
    }

    fun captureCrashBufferSync(lines: Int = 80): String {
        return runCommandWithTimeout(
            listOf("logcat", "-b", "crash", "-d", "-t", lines.toString(), "-v", "time"),
            timeoutMs = 1000
        )
    }

    fun getProp(key: String): String {
        val viaReflection = runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val getMethod = clazz.getMethod("get", String::class.java, String::class.java)
            getMethod.invoke(null, key, "") as? String ?: ""
        }.getOrDefault("")
        if (viaReflection.isNotBlank()) return viaReflection.trim()
        return runCommandWithTimeout(listOf("getprop", key), timeoutMs = 800).trim()
    }

    private fun checkRootQuick(): Boolean {
        val out = runCommandWithTimeout(listOf("su", "-c", "id"), timeoutMs = 1500)
        return out.contains("uid=0")
    }

    private fun runCommandWithTimeout(command: List<String>, timeoutMs: Long): String {
        return runCatching {
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            val output = BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                reader.readText()
            }
            if (!finished) {
                process.destroyForcibly()
            }
            output.trim()
        }.getOrDefault("")
    }
}
