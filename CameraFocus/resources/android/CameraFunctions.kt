package com.nativephp.camera

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.fragment.app.FragmentActivity
import com.nativephp.mobile.bridge.BridgeFunction

/**
 * Bridge functions for the CameraFocus plugin.
 * Namespace: "Camera.*"
 *
 * Camera.GetPhoto — requests the Android camera runtime permission so the
 * NativePHP WebView can call getUserMedia(). No CameraX activity is launched.
 * Fires Native\Mobile\Events\Camera\PermissionGranted (or PermissionDenied)
 * and the WebView then opens the live feed + CSS overlay entirely in JS/CSS.
 */
object CameraFunctions {

    class GetPhoto(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val id          = parameters["id"] as? String
            val regionShape = parameters["regionShape"] as? String ?: "circle"
            val regionSize  = (parameters["regionSize"] as? Number)
                                  ?.toInt()?.coerceIn(1, 100) ?: 60

            Log.d("CameraFunctions.GetPhoto",
                "📸 Requesting camera permission — id=$id, shape=$regionShape, size=$regionSize")

            Handler(Looper.getMainLooper()).post {
                try {
                    CameraCoordinator.install(activity)
                        .requestCameraPermission(id, regionShape, regionSize)
                } catch (e: Exception) {
                    Log.e("CameraFunctions.GetPhoto", "❌ Error: ${e.message}", e)
                }
            }

            return emptyMap()
        }
    }
}
