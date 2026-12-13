package com.example.ai

import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout

sealed interface AiAnalysisUiState {
    data object Idle : AiAnalysisUiState
    data object Loading : AiAnalysisUiState
    data class Streaming(val text: String) : AiAnalysisUiState
    data class Success(val text: String, val modelUsed: String) : AiAnalysisUiState
    data class Error(val message: String) : AiAnalysisUiState
}

class HalAiAnalyzerRepository {

    companion object {
        private const val TAG = "HalAiAnalyzer"
        private const val PRIMARY_MODEL = "gemini-4-carbon"
        private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
        private const val PRIMARY_TIMEOUT_MS = 50_000L
        private const val FALLBACK_TIMEOUT_MS = 30_000L

        private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
        private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
        private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
            "unavailable",
            "overloaded",
            "high demand",
            "resource exhausted",
            "resource_exhausted",
            "quota",
            "rate limit",
            "too many requests",
            "deadline exceeded"
        )
    }

    private val systemPrompt = content {
        text(
            """
            Tu es un ingénieur expert Android Camera2, CameraX et Qualcomm CamX/CHI HAL spécialisé sur Xiaomi Mi Note 10 / Mi CC9 Pro (tucana).
            L'utilisateur rencontre des échecs sur les téléobjectifs (notamment ID 2 s5k2l7 et ID 5 ov08a10) ou les IDs logiques (6..14).
            À partir du log complet fourni (propriétés système, matrice des capteurs, événements causals, logcat et dumpsys media.camera), tu dois :
            1. Identifier la CAUSE RACINE exacte de chaque erreur observée.
            2. Expliquer les SOUS-CAUSES IMBRIQUÉES ("problème dans le problème", ex: piège RAW fantôme, resourceCost=98 non libéré, plage FPS [10,10] absente, camera.disable_zsl_mode=1, collision CameraX unbindAll).
            3. Proposer des actions concrètes et vérifiables (réglages OPTICA, moteur Camera2 vs CameraX, ou props/permissions).
            Réponds en français technique clair, structuré et concis.
            """.trimIndent()
        )
    }

    private val primaryModel: GenerativeModel by lazy {
        // Use gemini-4-carbon with ThinkingLevel.HIGH and omit maxOutputTokens for complex HAL root-cause reasoning
        Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.HIGH
                }
            },
            systemInstruction = systemPrompt
        )
    }

    private val fallbackModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.LOW
                }
            },
            systemInstruction = systemPrompt
        )
    }

    fun analyzeHalLogsStream(
        logExcerpt: String,
        userQuestion: String?
    ): Flow<AiAnalysisUiState> = flow {
        emit(AiAnalysisUiState.Loading)

        val promptText = buildString {
            if (!userQuestion.isNullOrBlank()) {
                appendLine("QUESTION SPÉCIFIQUE DE L'UTILISATEUR :")
                appendLine(userQuestion.trim())
                appendLine()
            } else {
                appendLine("ANALYSE DEMANDÉE : Diagnostique en profondeur les échecs et avertissements HAL/Camera2/CameraX sur Tucana, en particulier sur les téléobjectifs et les causes imbriquées.")
                appendLine()
            }
            appendLine("=== JOURNAL OPTICA / HAL ===")
            appendLine(logExcerpt.takeLast(32_000))
        }

        try {
            val result = streamWithFallback(promptText) { partial ->
                emit(AiAnalysisUiState.Streaming(partial))
            }
            if (result.first.isNotBlank()) {
                emit(AiAnalysisUiState.Success(result.first, result.second))
            } else {
                emit(AiAnalysisUiState.Error("Le modèle a retourné une réponse vide."))
            }
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "AI analysis timed out after fallback", e)
            emit(AiAnalysisUiState.Error("Délai dépassé lors de l'analyse IA. Réessayez avec un extrait de log plus ciblé."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Firebase AI analysis failed", e)
            emit(AiAnalysisUiState.Error(e.localizedMessage ?: "Échec de l'analyse IA Firebase."))
        }
    }

    private suspend fun streamWithFallback(
        prompt: String,
        onPartial: suspend (String) -> Unit
    ): Pair<String, String> {
        try {
            val fullText = withTimeout(PRIMARY_TIMEOUT_MS) {
                val sb = StringBuilder()
                primaryModel.generateContentStream(prompt).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        sb.append(delta)
                        onPartial(sb.toString())
                    }
                }
                sb.toString()
            }
            return fullText to PRIMARY_MODEL
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model ($PRIMARY_MODEL) timed out; falling back to $FALLBACK_MODEL", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model ($PRIMARY_MODEL) hit transient error; falling back to $FALLBACK_MODEL", e)
        }

        val fallbackText = withTimeout(FALLBACK_TIMEOUT_MS) {
            val sb = StringBuilder()
            fallbackModel.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    sb.append(delta)
                    onPartial(sb.toString())
                }
            }
            sb.toString()
        }
        return fallbackText to FALLBACK_MODEL
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }
}
