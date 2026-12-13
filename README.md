# OPTICA — Caméra Multi-Objectifs & Diagnostic HAL (`tucana`)

Application caméra Android (Kotlin + Jetpack Compose) optimisée pour le **Xiaomi Mi Note 10 / Mi CC9 Pro (`tucana`)** avec le package `org.codeaurora.snapcam` autorisé dans `vendor.camera.aux.packagelist`.

## Points clés
- **Double moteur** : `Camera2` direct par défaut (contrôle HAL précis) + bascule vers `CameraX` avec `Camera2CameraFilter` & `Camera2Interop`.
- **Résolution des blocages Téléobjectif (ID 2 `s5k2l7` & ID 5 `ov08a10`)** :
  - Sérialisation stricte de fermeture (`onClosed()`) pour respecter le `resourceCost = 98`.
  - Protection contre le piège RAW fantôme (`REQUEST_AVAILABLE_CAPABILITIES_RAW` absent malgré les entrées RAW dans `StreamConfigurationMap`).
  - ZSL désactivé (`camera.disable_zsl_mode=1`) et plage FPS validée (`[8, 30]` / `[30, 30]`).
  - Échelle de repli automatique à 4 paliers en cas de `onConfigureFailed`.
- **Journalisation causale unique** : `/sdcard/OPTICA/log/optica_diagnostic.txt` (avec capture crash `UncaughtExceptionHandler`, `logcat` et `su -c dumpsys media.camera` optionnel).
- **Analyseur IA HAL** : Raisonnement approfondi (`gemini-4-carbon`, `ThinkingLevel.HIGH`) via Firebase AI Logic.
- **GitHub Actions CI** : `.github/workflows/android-build.yml` compile les tests et génère l'APK debug téléchargeable en artifact.
