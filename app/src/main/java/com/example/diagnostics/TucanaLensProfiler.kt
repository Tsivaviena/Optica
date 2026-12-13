package com.example.diagnostics

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Range
import android.util.Size
import android.view.SurfaceHolder

object TucanaLensProfiler {

    fun discoverAllLenses(context: Context): List<CameraLensProfile> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val discoveredIds = LinkedHashSet<String>()
        runCatching {
            discoveredIds.addAll(manager.cameraIdList)
        }.onFailure { err ->
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Échec énumération cameraIdList",
                symptom = "CameraManager.cameraIdList a levé ${err.javaClass.simpleName}",
                directCause = err.message ?: "Erreur d'accès au service caméra",
                nestedCauses = listOf("Vérifier que la permission CAMERA est accordée et que le service cameraserver répond."),
                engine = null,
                cameraId = null
            )
        }

        // Also probe hidden aux IDs 0..15 directly (some HALs hide aux lenses from cameraIdList unless probed)
        for (probeId in 0..15) {
            val idStr = probeId.toString()
            if (idStr !in discoveredIds) {
                val exists = runCatching {
                    manager.getCameraCharacteristics(idStr)
                    true
                }.getOrDefault(false)
                if (exists) {
                    discoveredIds.add(idStr)
                }
            }
        }

        val concurrentSets: List<Set<String>> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { manager.concurrentCameraIds }.getOrDefault(emptySet()).toList()
        } else {
            emptyList()
        }

        val profiles = discoveredIds.mapNotNull { id ->
            runCatching {
                val chars = manager.getCameraCharacteristics(id)
                buildProfile(id, chars, concurrentSets)
            }.onFailure { err ->
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "Capteur ID $id inaccessible lors du profilage",
                    symptom = "getCameraCharacteristics($id) a échoué: ${err.message}",
                    directCause = "Accès refusé par le HAL ou identifiant réservé à un package système.",
                    nestedCauses = listOf("Package courant: ${context.packageName} vs vendor.camera.aux.packagelist"),
                    engine = null,
                    cameraId = id
                )
            }.getOrNull()
        }.sortedWith(compareBy({ it.id.toIntOrNull() ?: 999 }, { it.id }))

        logFullLensMatrix(profiles)
        return profiles
    }

    private fun buildProfile(
        id: String,
        chars: CameraCharacteristics,
        concurrentSets: List<Set<String>>
    ): CameraLensProfile {
        val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        val facingLabel = when (facing) {
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            CameraCharacteristics.LENS_FACING_BACK -> "BACK"
            else -> "EXT"
        }

        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focalMm = focalLengths?.firstOrNull()
        val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        val aperture = apertures?.firstOrNull()

        val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
        val hwLevelLabel = when (hwLevel) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN($hwLevel)"
        }

        val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
        val hasRawCapability = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities
        val isLogicalCapability = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in capabilities
        } else false

        val physicalSubIds: Set<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { chars.physicalCameraIds }.getOrDefault(emptySet())
        } else emptySet()

        val roleId = readVendorIntKey(chars, "com.xiaomi.cameraid.role.cameraId")
        val logicalType = readVendorByteOrIntKey(chars, "org.codeaurora.qcamera3.logicalCameraType.logical_camera_type")
        val teleOisSupported = (readVendorByteOrIntKey(chars, "com.xiaomi.camera.supportedfeatures.TeleOisSupported") ?: 0) == 1

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList() ?: emptyList()
        val supportsOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList() ?: emptyList()
        val minFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val isFixedFocus = minFocusDistance == 0f || (afModes.size == 1 && afModes.first() == CameraMetadata.CONTROL_AF_MODE_OFF)

        val supportsFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()
        val safeFps = selectSafeFpsRange(fpsRanges)

        val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val outputFormats = streamMap?.outputFormats?.toSet() ?: emptySet()
        val rawFormats = setOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW_PRIVATE, ImageFormat.RAW10, ImageFormat.RAW12)
        val declaresRawStreamFormats = outputFormats.any { it in rawFormats }
        val hasGhostRawTrap = declaresRawStreamFormats && !hasRawCapability

        val jpegSizes = streamMap?.getOutputSizes(ImageFormat.JPEG)?.sortedByDescending { it.width * it.height } ?: emptyList()
        val yuvSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)?.sortedByDescending { it.width * it.height } ?: emptyList()
        val previewSizes = (streamMap?.getOutputSizes(SurfaceHolder::class.java)
            ?: streamMap?.getOutputSizes(SurfaceTexture::class.java))
            ?.sortedByDescending { it.width * it.height }
            ?: emptyList()
        val rawSizes = if (hasRawCapability) {
            streamMap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.sortedByDescending { it.width * it.height } ?: emptyList()
        } else emptyList()

        val sensitivityRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

        val idInt = id.toIntOrNull()
        val isPhysical = !isLogicalCapability && physicalSubIds.isEmpty() && (logicalType == null || logicalType == 0)

        // Cost heuristic grounded in Tucana HAL dump: IDs 0..11 = 98, IDs 12..14 = 1
        val canRunConcurrentlyWithOthers = concurrentSets.any { set -> id in set && set.size > 1 }
        val resourceCost = when {
            logicalType == 6 || idInt in 12..14 -> 1
            canRunConcurrentlyWithOthers -> 50
            else -> 98
        }

        val (shortLabel, fullName, sensorModel) = classifyTucanaLens(id, facing, focalMm, roleId, logicalType, jpegSizes.firstOrNull())

        val quirks = buildList {
            if (resourceCost >= 98) add("COUT_RESSOURCE_98: Impossible d'ouvrir simultanément avec un autre capteur physique.")
            if (hasGhostRawTrap) add("PIEGE_RAW_FANTOME: StreamMap liste des formats RAW mais CAPABILITIES_RAW est ABSENT (provoque onConfigureFailed si surface RAW ajoutée).")
            if (idInt == 2 || idInt == 5 || roleId == 20 || roleId == 23) {
                if (fpsRanges.none { it.lower == 10 && it.upper == 10 }) {
                    add("FPS_TELEOBJECTIF: Plages limitées (${fpsRanges.joinToString { "[${it.lower},${it.upper}]" }}); [10,10] absent.")
                }
                add("ZSL_DESACTIVE: Recommandé de forcer CONTROL_ENABLE_ZSL=false pour éviter blocage CamX.")
            }
            if (isFixedFocus) add("FOCUS_FIXE: AF matériel absent, éviter le trigger AF bloquant.")
            if (!isPhysical) add("CAPTEUR_LOGIQUE(type=$logicalType): Wrapper SAT/Bokeh/AlgoUp.")
        }

        return CameraLensProfile(
            id = id,
            displayShort = shortLabel,
            displayName = fullName,
            sensorName = sensorModel,
            facing = facing,
            facingLabel = facingLabel,
            focalLengthMm = focalMm,
            aperture = aperture,
            hardwareLevel = hwLevel,
            hardwareLevelLabel = hwLevelLabel,
            roleId = roleId,
            logicalType = logicalType,
            isPhysical = isPhysical,
            physicalSubIds = physicalSubIds,
            resourceCost = resourceCost,
            hasRawCapability = hasRawCapability,
            declaresRawStreamFormats = declaresRawStreamFormats,
            hasGhostRawTrap = hasGhostRawTrap,
            supportsOis = supportsOis,
            teleOisSupported = teleOisSupported,
            supportsFlash = supportsFlash,
            afModes = afModes,
            isFixedFocus = isFixedFocus,
            minFocusDistance = minFocusDistance,
            maxDigitalZoom = maxZoom,
            availableFpsRanges = fpsRanges,
            preferredSafeFpsRange = safeFps,
            jpegSizes = jpegSizes,
            yuvSizes = yuvSizes,
            previewSizes = previewSizes,
            rawSizes = rawSizes,
            sensitivityRange = sensitivityRange,
            exposureTimeRangeNs = exposureRange,
            quirks = quirks
        )
    }

    private fun classifyTucanaLens(
        id: String,
        facing: Int,
        focalMm: Float?,
        roleId: Int?,
        logicalType: Int?,
        maxJpeg: Size?
    ): Triple<String, String, String> {
        return when {
            id == "0" || roleId == 0 -> Triple("1x", "Principal 108MP (binné)", "s5khmx")
            id == "1" || (facing == CameraCharacteristics.LENS_FACING_FRONT && roleId != 101 && logicalType != 6) ->
                Triple("Front", "Selfie 32MP", "s5kgd1")
            id == "2" || roleId == 20 -> Triple("2x", "Téléobjectif Portrait 2x", "s5k2l7")
            id == "3" || roleId == 21 -> Triple("0.6x", "Ultra Grand-Angle 20MP", "imx350")
            id == "4" || roleId == 22 -> Triple("Macro", "Macro 2MP", "ov02a10")
            id == "5" || roleId == 23 -> Triple("5x", "Téléobjectif Périscope/OIS 5x", "ov08a10")
            id == "6" || roleId == 60 -> Triple("SAT-0", "Logique SAT Principal", "xiaomi_sat")
            id == "7" || roleId == 61 -> Triple("Dual-2x", "Logique Dual Tele 2x", "dual_s5k2l7")
            id == "8" || roleId == 62 -> Triple("SAT-2", "Logique SAT Secondaire", "xiaomi_sat")
            id == "9" || roleId == 63 -> Triple("Dual-2xB", "Logique Dual Tele B", "dual_s5k2l7")
            id == "10" || roleId == 120 -> Triple("SAT-120", "Logique SAT Étendu", "xiaomi_sat")
            id == "11" || roleId == 180 -> Triple("SAT-180", "Logique SAT Pro", "xiaomi_sat")
            id == "12" || roleId == 100 -> Triple("Algo-0", "AlgoUp Back", "algoup")
            id == "13" || roleId == 101 -> Triple("Algo-F", "AlgoUp Front", "algoup")
            id == "14" || roleId == 102 -> Triple("Algo-2", "AlgoUp Aux", "algoup")
            else -> {
                val fStr = focalMm?.let { String.format("%.1fmm", it) } ?: "ID $id"
                val resStr = maxJpeg?.let { "${it.width}x${it.height}" } ?: ""
                Triple("ID$id", "Capteur $fStr $resStr".trim(), "unknown")
            }
        }
    }

    private fun selectSafeFpsRange(ranges: List<Range<Int>>): Range<Int>? {
        if (ranges.isEmpty()) return null
        return ranges.firstOrNull { it.lower == 8 && it.upper == 30 }
            ?: ranges.firstOrNull { it.lower == 15 && it.upper == 30 }
            ?: ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: ranges.firstOrNull { it.upper == 30 }
            ?: ranges.firstOrNull { it.lower == 15 && it.upper == 15 }
            ?: ranges.maxByOrNull { it.upper }
    }

    private fun readVendorIntKey(chars: CameraCharacteristics, keyName: String): Int? {
        return runCatching {
            val key = CameraCharacteristics.Key(keyName, Int::class.java)
            chars.get(key)
        }.getOrNull() ?: runCatching {
            val key = CameraCharacteristics.Key(keyName, IntArray::class.java)
            chars.get(key)?.firstOrNull()
        }.getOrNull()
    }

    private fun readVendorByteOrIntKey(chars: CameraCharacteristics, keyName: String): Int? {
        return runCatching {
            val key = CameraCharacteristics.Key(keyName, Byte::class.java)
            chars.get(key)?.toInt()
        }.getOrNull() ?: runCatching {
            val key = CameraCharacteristics.Key(keyName, ByteArray::class.java)
            chars.get(key)?.firstOrNull()?.toInt()
        }.getOrNull() ?: readVendorIntKey(chars, keyName)
    }

    private fun logFullLensMatrix(profiles: List<CameraLensProfile>) {
        val summary = buildString {
            appendLine("Total capteurs découverts: ${profiles.size}")
            profiles.forEach { p ->
                val maxJpeg = p.jpegSizes.firstOrNull()?.let { "${it.width}x${it.height}" } ?: "-"
                val fps = p.availableFpsRanges.joinToString(",") { "[${it.lower}..${it.upper}]" }
                appendLine(
                    "ID=${p.id} (${p.displayShort} / ${p.sensorName}) | Facing=${p.facingLabel} | Role=${p.roleId} | LogType=${p.logicalType} | " +
                        "Cost=${p.resourceCost} | Focal=${p.focalLengthMm}mm f/${p.aperture} | MaxJPEG=$maxJpeg | " +
                        "RAW_CAP=${p.hasRawCapability} | RAW_STRM=${p.declaresRawStreamFormats} (GhostTrap=${p.hasGhostRawTrap}) | " +
                        "OIS=${p.supportsOis}(TeleOIS=${p.teleOisSupported}) | FPS=$fps | SafeFPS=${p.preferredSafeFpsRange}"
                )
                p.quirks.forEach { q ->
                    appendLine("    -> QUIRK: $q")
                }
            }
        }
        SingleLogFileWriter.appendRawSection("TUCANA_LENS_PROFILE_MATRIX", summary)
    }
}
