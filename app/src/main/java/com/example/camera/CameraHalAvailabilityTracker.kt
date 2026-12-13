package com.example.camera

import android.content.Context
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

class CameraHalAvailabilityTracker(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val availabilityMap = ConcurrentHashMap<String, Boolean>()
    private val waiters = ConcurrentHashMap<String, MutableList<CompletableDeferred<Unit>>>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val callback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            availabilityMap[cameraId] = true
            val list = waiters.remove(cameraId) ?: return
            synchronized(list) {
                list.forEach { it.complete(Unit) }
                list.clear()
            }
        }

        override fun onCameraUnavailable(cameraId: String) {
            availabilityMap[cameraId] = false
        }
    }

    init {
        runCatching {
            cameraManager.registerAvailabilityCallback(callback, mainHandler)
        }
    }

    fun isAvailable(cameraId: String): Boolean = availabilityMap[cameraId] ?: true

    suspend fun awaitAvailable(cameraId: String, timeoutMs: Long = 2000L): Boolean {
        if (availabilityMap[cameraId] == true) return true
        val deferred = CompletableDeferred<Unit>()
        val list = waiters.getOrPut(cameraId) { mutableListOf() }
        synchronized(list) {
            if (availabilityMap[cameraId] == true) {
                deferred.complete(Unit)
            } else {
                list.add(deferred)
            }
        }
        return withTimeoutOrNull(timeoutMs) { deferred.await() } != null
    }

    fun unregister() {
        runCatching {
            cameraManager.unregisterAvailabilityCallback(callback)
        }
    }
}
