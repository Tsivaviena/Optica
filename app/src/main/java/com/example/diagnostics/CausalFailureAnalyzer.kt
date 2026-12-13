package com.example.diagnostics

import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureFailure

object CausalFailureAnalyzer {

    fun analyzeCamera2DeviceError(
        errorCode: Int,
        profile: CameraLensProfile?,
        audit: SystemHalAudit?,
        previousLensId: String?,
        previousClosedCleanly: Boolean
    ): DiagnosticEvent {
        val id = profile?.id ?: "?"
        val name = profile?.displayName ?: "Capteur $id"
        val errorLabel = when (errorCode) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE (1)"
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "ERROR_MAX_CAMERAS_IN_USE (2)"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED (3)"
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE (4)"
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE (5)"
            else -> "UNKNOWN_ERROR($errorCode)"
        }

        val nested = mutableListOf<String>()
        val directCause = when (errorCode) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE,
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> {
                if (!previousClosedCleanly && previousLensId != null) {
                    nested.add("Sous-cause 1: Le capteur précédent (ID $previousLensId) n'avait pas encore terminé StateCallback.onClosed().")
                }
                nested.add("Sous-cause 2: Sur Tucana, chaque capteur physique a un resourceCost=${profile?.resourceCost ?: 98}/100. 98 + 98 > 100 interdit tout chevauchement même de quelques millisecondes.")
                if (audit != null && !audit.isPackageWhitelisted) {
                    nested.add("Sous-cause 3: Le package ${audit.packageName} n'est pas listé dans vendor.camera.aux.packagelist.")
                }
                "Saturation du budget ressource HAL (${profile?.resourceCost ?: 98}/100) ou verrou encore détenu par l'ancien flux."
            }
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> {
                nested.add("Sous-cause 1: Politique administrateur ou restriction HAL aux_packagelist.")
                if (audit != null) {
                    nested.add("Sous-cause 2: vendor.camera.aux.packagelist = ${audit.auxPackageList}")
                }
                "Ouverture du capteur $id bloquée par le service caméra ou la liste blanche aux."
            }
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> {
                nested.add("Sous-cause 1: Le pipeline CamX/CHI du capteur ${profile?.sensorName ?: id} a rencontré une erreur fatale matérielle ou de synchronisation capteur (sensorsync).")
                if (profile?.hasGhostRawTrap == true) {
                    nested.add("Sous-cause 2: Ce capteur expose des formats RAW dans StreamConfigurationMap sans capacité RAW active; une requête/surface incompatible peut faire planter le nœud CHI.")
                }
                "Défaillance interne du nœud HAL CamX pour $name."
            }
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> {
                nested.add("Sous-cause 1: Le démon cameraserver / provider HAL Qualcomm a redémarré suite à un timeout ou une session corrompue.")
                "Perte de connexion avec le service système media.camera."
            }
            else -> "Erreur HAL non standard ($errorCode) lors de l'utilisation de $name."
        }

        return SingleLogFileWriter.logEvent(
            severity = DiagnosticSeverity.ERROR,
            title = "Échec CameraDevice sur $name ($errorLabel)",
            symptom = "CameraDevice.StateCallback.onError($errorLabel) déclenché sur ID=$id (${profile?.sensorName ?: "?"})",
            directCause = directCause,
            nestedCauses = nested,
            remediation = "Fermeture forcée + attente du verrou de libération HAL avant réinitialisation ou passage au palier de repli.",
            engine = EngineMode.CAMERA2,
            cameraId = id
        )
    }

    fun analyzeSessionConfigureFailed(
        profile: CameraLensProfile?,
        tierIndex: Int,
        surfaceSummary: String,
        fpsRange: String,
        zslEnabled: Boolean,
        rawRequested: Boolean,
        audit: SystemHalAudit?
    ): DiagnosticEvent {
        val id = profile?.id ?: "?"
        val nested = mutableListOf<String>()

        if (rawRequested && profile?.hasRawCapability == false) {
            nested.add("Sous-cause RAW: Une surface RAW a été demandée alors que REQUEST_AVAILABLE_CAPABILITIES_RAW est ABSENT sur ID=$id (Piège RAW fantôme Tucana).")
        }
        if (zslEnabled || audit?.disableZslProp == "1") {
            nested.add("Sous-cause ZSL: camera.disable_zsl_mode=${audit?.disableZslProp ?: "?"} sur cette ROM; activer ZSL provoque un rejet CHI sur les flux auxiliaires.")
        }
        if (profile?.id == "5" || profile?.id == "2") {
            nested.add("Sous-cause pipeline Téléobjectif (${profile.sensorName}): Les flux combinés Preview+ImageAnalysis+JPEG à haute résolution dépassent parfois le nombre de ports RDI/IFE alloués par CamX sur les téléobjectifs.")
        }
        nested.add("Sous-cause configuration soumise: Palier=$tierIndex | Surfaces=[$surfaceSummary] | FPS=$fpsRange | ZSL=$zslEnabled")

        return SingleLogFileWriter.logEvent(
            severity = DiagnosticSeverity.WARN,
            title = "Rejet de session HAL (Palier $tierIndex) sur ID $id",
            symptom = "CameraCaptureSession.onConfigureFailed() pour ${profile?.displayName ?: "ID $id"}",
            directCause = "Le HAL CamX a refusé la combinaison de surfaces/paramètres du palier $tierIndex.",
            nestedCauses = nested,
            remediation = "Bascule automatique vers le palier de repli suivant (réduction du nombre de flux simultanés et/ou résolution 4:3 native).",
            engine = EngineMode.CAMERA2,
            cameraId = id
        )
    }

    fun analyzeCameraAccessException(
        e: CameraAccessException,
        action: String,
        profile: CameraLensProfile?,
        audit: SystemHalAudit?
    ): DiagnosticEvent {
        val id = profile?.id ?: "?"
        val reasonStr = when (e.reason) {
            CameraAccessException.CAMERA_DISABLED -> "CAMERA_DISABLED"
            CameraAccessException.CAMERA_DISCONNECTED -> "CAMERA_DISCONNECTED"
            CameraAccessException.CAMERA_ERROR -> "CAMERA_ERROR"
            CameraAccessException.CAMERA_IN_USE -> "CAMERA_IN_USE"
            CameraAccessException.MAX_CAMERAS_IN_USE -> "MAX_CAMERAS_IN_USE"
            else -> "REASON(${e.reason})"
        }
        val nested = mutableListOf<String>()
        nested.add("Action échouée: $action")
        if (e.reason == CameraAccessException.CAMERA_IN_USE || e.reason == CameraAccessException.MAX_CAMERAS_IN_USE) {
            nested.add("Sous-cause: Coût ressource=${profile?.resourceCost ?: 98}/100; une autre caméra (ou session non fermée) consomme le budget HAL.")
        }
        if (audit != null && !audit.isPackageWhitelisted) {
            nested.add("Sous-cause critique: ${audit.packageName} absent de vendor.camera.aux.packagelist (${audit.auxPackageList}).")
        }
        return SingleLogFileWriter.logEvent(
            severity = DiagnosticSeverity.ERROR,
            title = "CameraAccessException ($reasonStr) sur ID $id",
            symptom = "${e.javaClass.simpleName} lors de '$action': ${e.message}",
            directCause = "Le framework Camera2 a refusé l'opération ($reasonStr).",
            nestedCauses = nested,
            remediation = "Libération complète des ressources et nouvelle tentative après barrière onClosed.",
            engine = EngineMode.CAMERA2,
            cameraId = id
        )
    }

    fun analyzeCaptureFailure(
        failure: CaptureFailure,
        profile: CameraLensProfile?
    ): DiagnosticEvent {
        val reason = if (failure.reason == CaptureFailure.REASON_FLUSHED) "FLUSHED" else "ERROR(${failure.reason})"
        return SingleLogFileWriter.logEvent(
            severity = DiagnosticSeverity.WARN,
            title = "Échec CaptureFrame ($reason) sur ID ${profile?.id ?: "?"}",
            symptom = "onCaptureFailed frame=${failure.frameNumber} reason=$reason wasImageCaptured=${failure.wasImageCaptured()}",
            directCause = if (failure.reason == CaptureFailure.REASON_FLUSHED) {
                "Requête vidée lors d'une reconfiguration ou changement d'objectif."
            } else {
                "Erreur pipeline ISP/IFE durant le traitement de la trame sur ${profile?.sensorName ?: "?"}."
            },
            nestedCauses = listOf(
                "Si récurrent sur téléobjectif: vérifier les bornes ISO (${profile?.sensitivityRange}) et temps d'exposition (${profile?.exposureTimeRangeNs})."
            ),
            remediation = "Poursuite de la session ou capture sur flux JPEG standard sans retraitement ZSL.",
            engine = EngineMode.CAMERA2,
            cameraId = profile?.id
        )
    }

    fun analyzeCameraXFailure(
        throwable: Throwable?,
        stateErrorCode: Int?,
        profile: CameraLensProfile?,
        tierIndex: Int
    ): DiagnosticEvent {
        val id = profile?.id ?: "?"
        val nested = mutableListOf<String>()
        if (throwable is IllegalArgumentException) {
            nested.add("Sous-cause CameraX UseCase: CameraX a refusé la combinaison de UseCases sur un capteur de niveau ${profile?.hardwareLevelLabel ?: "?"}.")
        }
        if (stateErrorCode != null) {
            nested.add("Sous-cause CameraState errorCode=$stateErrorCode (CameraX interop).")
        }
        if (profile?.resourceCost == 98) {
            nested.add("Sous-cause ressource: unbindAll() sur CameraX relâche CameraDevice de manière asynchrone; une réouverture trop rapide provoque ERROR_MAX_CAMERAS_IN_USE.")
        }
        if (profile?.id in setOf("6", "7", "8", "9", "10", "11", "12", "13", "14")) {
            nested.add("Sous-cause ID logique: Les IDs logiques Xiaomi SAT/AlgoUp peuvent refuser les flux CameraX standard (préférer Camera2 direct ou palier Preview-only).")
        }
        return SingleLogFileWriter.logEvent(
            severity = DiagnosticSeverity.ERROR,
            title = "Échec CameraX (Palier $tierIndex) sur ID $id",
            symptom = throwable?.message ?: "Erreur d'état CameraX code=$stateErrorCode",
            directCause = "Échec de liaison ou d'ouverture via ProcessCameraProvider + Camera2CameraFilter.",
            nestedCauses = nested,
            remediation = "Repli vers palier CameraX allégé ou bascule recommandée vers Camera2 Direct.",
            engine = EngineMode.CAMERAX,
            cameraId = id,
            technicalDetails = throwable?.stackTraceToString()?.take(1500).orEmpty()
        )
    }
}
