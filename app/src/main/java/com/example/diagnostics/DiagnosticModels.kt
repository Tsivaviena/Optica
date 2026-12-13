package com.example.diagnostics

import android.util.Range
import android.util.Size

enum class EngineMode(val shortLabel: String) {
    CAMERA2("CAM2"),
    CAMERAX("CAMX")
}

enum class DiagnosticSeverity {
    INFO,
    WARN,
    ERROR,
    FATAL
}

enum class LensTestBadge {
    UNTESTED,
    PROBING,
    WORKING,
    FALLBACK_ACTIVE,
    FAILED
}

data class CameraLensProfile(
    val id: String,
    val displayShort: String,
    val displayName: String,
    val sensorName: String,
    val facing: Int,
    val facingLabel: String,
    val focalLengthMm: Float?,
    val aperture: Float?,
    val hardwareLevel: Int,
    val hardwareLevelLabel: String,
    val roleId: Int?,
    val logicalType: Int?,
    val isPhysical: Boolean,
    val physicalSubIds: Set<String>,
    val resourceCost: Int,
    val hasRawCapability: Boolean,
    val declaresRawStreamFormats: Boolean,
    val hasGhostRawTrap: Boolean,
    val supportsOis: Boolean,
    val teleOisSupported: Boolean,
    val supportsFlash: Boolean,
    val afModes: List<Int>,
    val isFixedFocus: Boolean,
    val minFocusDistance: Float,
    val maxDigitalZoom: Float,
    val availableFpsRanges: List<Range<Int>>,
    val preferredSafeFpsRange: Range<Int>?,
    val jpegSizes: List<Size>,
    val yuvSizes: List<Size>,
    val previewSizes: List<Size>,
    val rawSizes: List<Size>,
    val sensitivityRange: Range<Int>?,
    val exposureTimeRangeNs: Range<Long>?,
    val quirks: List<String>
)

data class DiagnosticEvent(
    val id: Long,
    val timestamp: String,
    val severity: DiagnosticSeverity,
    val engine: EngineMode?,
    val cameraId: String?,
    val title: String,
    val symptom: String,
    val directCause: String,
    val nestedCauses: List<String>,
    val remediation: String,
    val technicalDetails: String = ""
)

data class SystemHalAudit(
    val deviceModel: String,
    val productDevice: String,
    val buildFingerprint: String,
    val packageName: String,
    val auxPackageList: String,
    val privAppList: String,
    val isPackageWhitelisted: Boolean,
    val disableZslProp: String,
    val mistCameraProp: String,
    val isRootAvailable: Boolean
)

data class LogStorageStatus(
    val activePath: String,
    val targetSdCardPath: String,
    val isUsingSdCardTarget: Boolean,
    val hasAllFilesAccess: Boolean,
    val bytesWritten: Long,
    val eventCount: Int,
    val lastWriteError: String? = null
)
