package com.nativephp.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import com.nativephp.mobile.utils.NativeActionCoordinator
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Headless fragment for the CameraFocus plugin.
 *
 * Responsibilities:
 *   1. Camera permission — request the Android runtime CAMERA permission so the
 *      NativePHP WebView can use getUserMedia(). Fires PermissionGranted /
 *      PermissionDenied. No CameraX is used.
 *
 *   2. Gallery picker — launch the system photo/video picker and return the
 *      selected file(s) via the Gallery.MediaSelected event.
 */
class CameraCoordinator : Fragment() {

    companion object {
        private const val TAG          = "CameraCoordinator"
        private const val FRAGMENT_TAG = "CameraCoordinator"

        fun install(activity: FragmentActivity): CameraCoordinator {
            val fm = activity.supportFragmentManager
            var c  = fm.findFragmentByTag(FRAGMENT_TAG) as? CameraCoordinator
            if (c == null) {
                c = CameraCoordinator()
                fm.beginTransaction().add(c, FRAGMENT_TAG).commitNow()
                // One-time setup: hook the WebView's WebChromeClient so that
                // navigator.mediaDevices.getUserMedia() can succeed.
                //
                // Android WebView has a two-layer permission model:
                //   1. OS runtime permission (CAMERA) — handled by cameraPermissionLauncher.
                //   2. WebView resource permission — WebChromeClient.onPermissionRequest()
                //      must call request.grant() or getUserMedia throws NotAllowedError.
                //
                // NativePHP's default WebChromeClient does not grant camera resource
                // requests, so we wrap it and forward the grant for video capture.
                hookWebViewCameraPermission(activity)
            }
            return c
        }

        /**
         * Wraps the WebView's existing WebChromeClient to grant RESOURCE_VIDEO_CAPTURE
         * (required for getUserMedia). All other callbacks are delegated to the
         * original client so NativePHP's file-chooser, JS dialogs, and logging work.
         */
        private fun hookWebViewCameraPermission(activity: FragmentActivity) {
            val webView = findWebView(activity.window.decorView) ?: run {
                Log.w(TAG, "⚠️ WebView not found in view hierarchy — getUserMedia camera grant not installed")
                return
            }
            val prev = webView.webChromeClient
            webView.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    Log.d(TAG, "📸 WebView onPermissionRequest: ${request.resources.toList()}")
                    // Grant everything that was requested. getUserMedia only asks for
                    // RESOURCE_VIDEO_CAPTURE; granting all keeps other future requests working.
                    request.grant(request.resources)
                }

                // ── Delegate everything else to the original client ───────────────

                override fun onShowFileChooser(
                    view: WebView,
                    cb: ValueCallback<Array<Uri>>,
                    params: FileChooserParams
                ): Boolean = prev?.onShowFileChooser(view, cb, params) ?: false

                override fun onConsoleMessage(msg: ConsoleMessage): Boolean =
                    prev?.onConsoleMessage(msg) ?: super.onConsoleMessage(msg)

                override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean =
                    prev?.onJsAlert(view, url, message, result) ?: super.onJsAlert(view, url, message, result)

                override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean =
                    prev?.onJsConfirm(view, url, message, result) ?: super.onJsConfirm(view, url, message, result)

                override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String, result: JsPromptResult): Boolean =
                    prev?.onJsPrompt(view, url, message, defaultValue, result) ?: super.onJsPrompt(view, url, message, defaultValue, result)

                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    prev?.onProgressChanged(view, newProgress) ?: super.onProgressChanged(view, newProgress)
                }

                override fun onReceivedTitle(view: WebView, title: String) {
                    prev?.onReceivedTitle(view, title) ?: super.onReceivedTitle(view, title)
                }

                override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                    prev?.onGeolocationPermissionsShowPrompt(origin, callback)
                        ?: super.onGeolocationPermissionsShowPrompt(origin, callback)
                }

                override fun onGeolocationPermissionsHidePrompt() {
                    prev?.onGeolocationPermissionsHidePrompt() ?: super.onGeolocationPermissionsHidePrompt()
                }
            }
            Log.d(TAG, "✅ WebView camera permission handler installed (wrapped: ${prev?.javaClass?.simpleName})")
        }

        private fun findWebView(view: View): WebView? {
            if (view is WebView) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    findWebView(view.getChildAt(i))?.let { return it }
                }
            }
            return null
        }
    }

    // ── Permission-bridge state ───────────────────────────────────────────────
    private var pendingPermId:          String? = null
    private var pendingRegionShape:     String  = "circle"
    private var pendingRegionSize:      Int     = 60

    // ── Gallery state ─────────────────────────────────────────────────────────
    private var pendingGalleryId:            String?  = null
    private var pendingGalleryEvent:         String?  = null
    private var pendingIncludeBase64Gallery: Boolean  = false
    private var pendingGalleryQuality:       Int      = 90
    private var pendingGalleryMaxWidth:      Int?     = null
    private var pendingGalleryMaxHeight:     Int?     = null

    // ── Launchers ─────────────────────────────────────────────────────────────
    private lateinit var cameraPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var galleryPickerSingle:       ActivityResultLauncher<PickVisualMediaRequest>
    private lateinit var galleryPickerMultiple:     ActivityResultLauncher<PickVisualMediaRequest>

    // Background executor for file copying / base64 encoding
    private var fileProcessingExecutor: ExecutorService? = null

    // =========================================================================
    // Lifecycle
    // =========================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileProcessingExecutor = Executors.newSingleThreadExecutor()

        // ── Camera permission launcher ────────────────────────────────────────
        cameraPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            Log.d(TAG, "📸 Camera permission result: $granted")

            if (granted) {
                dispatchEvent(
                    "Native\\Mobile\\Events\\Camera\\PermissionGranted",
                    JSONObject().apply {
                        put("regionShape", pendingRegionShape)
                        put("regionSize",  pendingRegionSize)
                        pendingPermId?.let { put("id", it) }
                    }.toString()
                )
            } else {
                dispatchEvent(
                    "Native\\Mobile\\Events\\Camera\\PermissionDenied",
                    JSONObject().apply {
                        put("action", "photo")
                        pendingPermId?.let { put("id", it) }
                    }.toString()
                )
            }
            pendingPermId = null
        }

        // ── Single gallery picker ─────────────────────────────────────────────
        galleryPickerSingle = registerForActivityResult(
            ActivityResultContracts.PickVisualMedia()
        ) { uri ->
            if (!isAdded || context == null) return@registerForActivityResult
            val eventClass   = pendingGalleryEvent ?: "Native\\Mobile\\Events\\Gallery\\MediaSelected"
            val includeBase64 = pendingIncludeBase64Gallery

            if (uri != null) {
                fileProcessingExecutor?.execute {
                    try {
                        val dst = copyUriToCache(uri)
                        val mimeType = context?.contentResolver?.getType(uri) ?: "application/octet-stream"
                        if (mimeType.startsWith("image/")) {
                            resizeAndCompress(dst, pendingGalleryQuality, pendingGalleryMaxWidth, pendingGalleryMaxHeight)
                        }
                        val meta = buildFileMeta(uri, dst, mimeType, includeBase64)
                        val payload = JSONObject().apply {
                            put("success", true)
                            put("files",   JSONArray().put(meta))
                            put("count",   1)
                            pendingGalleryId?.let { put("id", it) }
                        }
                        activity?.runOnUiThread { dispatchEvent(eventClass, payload.toString()) }
                    } catch (e: Exception) {
                        Log.e(TAG, "❌ Gallery single error: ${e.message}", e)
                        activity?.runOnUiThread {
                            dispatchEvent(eventClass, JSONObject().apply {
                                put("success", false)
                                pendingGalleryId?.let { put("id", it) }
                            }.toString())
                        }
                    }
                    cleanupGalleryState()
                }
            } else {
                dispatchEvent(eventClass, JSONObject().apply {
                    put("success", false); put("cancelled", true)
                    pendingGalleryId?.let { put("id", it) }
                }.toString())
                cleanupGalleryState()
            }
        }

        // ── Multiple gallery picker ───────────────────────────────────────────
        galleryPickerMultiple = registerForActivityResult(
            ActivityResultContracts.PickMultipleVisualMedia()
        ) { uris ->
            if (!isAdded || context == null) return@registerForActivityResult
            val eventClass    = pendingGalleryEvent ?: "Native\\Mobile\\Events\\Gallery\\MediaSelected"
            val includeBase64 = pendingIncludeBase64Gallery

            if (uris.isNotEmpty()) {
                fileProcessingExecutor?.execute {
                    try {
                        val filesArray = JSONArray()
                        uris.forEach { uri ->
                            val dst = copyUriToCache(uri)
                            val mimeType = context?.contentResolver?.getType(uri) ?: "application/octet-stream"
                            if (mimeType.startsWith("image/")) {
                                resizeAndCompress(dst, pendingGalleryQuality, pendingGalleryMaxWidth, pendingGalleryMaxHeight)
                            }
                            filesArray.put(buildFileMeta(uri, dst, mimeType, includeBase64))
                        }
                        val payload = JSONObject().apply {
                            put("success", true)
                            put("files",   filesArray)
                            put("count",   uris.size)
                            pendingGalleryId?.let { put("id", it) }
                        }
                        activity?.runOnUiThread { dispatchEvent(eventClass, payload.toString()) }
                    } catch (e: Exception) {
                        Log.e(TAG, "❌ Gallery multiple error: ${e.message}", e)
                        activity?.runOnUiThread {
                            dispatchEvent(eventClass, JSONObject().apply {
                                put("success", false)
                                pendingGalleryId?.let { put("id", it) }
                            }.toString())
                        }
                    }
                    cleanupGalleryState()
                }
            } else {
                dispatchEvent(eventClass, JSONObject().apply {
                    put("success", false); put("cancelled", true)
                    pendingGalleryId?.let { put("id", it) }
                }.toString())
                cleanupGalleryState()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        fileProcessingExecutor?.shutdown()
    }

    // =========================================================================
    // Public API
    // =========================================================================

    /**
     * Request the Android runtime CAMERA permission.
     * Fires PermissionGranted or PermissionDenied when the OS dialog is resolved.
     * If permission is already granted the event fires immediately (no dialog).
     */
    fun requestCameraPermission(id: String?, shape: String, size: Int) {
        pendingPermId      = id
        pendingRegionShape = shape
        pendingRegionSize  = size

        val already = ContextCompat.checkSelfPermission(
            requireContext(), Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (already) {
            Log.d(TAG, "✅ Camera permission already granted — firing PermissionGranted")
            dispatchEvent(
                "Native\\Mobile\\Events\\Camera\\PermissionGranted",
                JSONObject().apply {
                    put("regionShape", shape)
                    put("regionSize",  size)
                    id?.let { put("id", it) }
                }.toString()
            )
            pendingPermId = null
        } else {
            Log.d(TAG, "📸 Requesting camera permission from OS")
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    /**
     * Launch the system photo/video picker.
     */
    fun launchGallery(
        mediaType: String, multiple: Boolean, maxItems: Int,
        id: String? = null, event: String? = null,
        includeBase64: Boolean = false,
        quality: Int = 90, maxWidth: Int? = null, maxHeight: Int? = null
    ) {
        Log.d(TAG, "🖼️ launchGallery: mediaType=$mediaType, multiple=$multiple, maxItems=$maxItems")

        pendingGalleryId             = id
        pendingGalleryEvent          = event
        pendingIncludeBase64Gallery  = includeBase64
        pendingGalleryQuality        = quality
        pendingGalleryMaxWidth       = maxWidth
        pendingGalleryMaxHeight      = maxHeight

        val visualMediaType = when (mediaType.lowercase()) {
            "image", "images" -> ActivityResultContracts.PickVisualMedia.ImageOnly
            "video", "videos" -> ActivityResultContracts.PickVisualMedia.VideoOnly
            else              -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
        }

        val request = PickVisualMediaRequest.Builder().setMediaType(visualMediaType).build()
        if (multiple) galleryPickerMultiple.launch(request)
        else          galleryPickerSingle.launch(request)
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun copyUriToCache(uri: Uri): File {
        val ctx       = requireContext()
        val mimeType  = ctx.contentResolver.getType(uri) ?: "application/octet-stream"
        val ext       = mimeTypeToExt(mimeType)
        val dir       = File(ctx.filesDir, "Gallery").also { it.mkdirs() }
        val dst       = File(dir, "gallery_${System.currentTimeMillis()}.$ext")

        ctx.contentResolver.openInputStream(uri)?.use { input ->
            dst.outputStream().buffered(65_536).use { input.copyTo(it) }
        }
        return dst
    }

    private fun buildFileMeta(uri: Uri, dst: File, mimeType: String, includeBase64: Boolean): JSONObject {
        val ext  = mimeTypeToExt(mimeType)
        val type = when { mimeType.startsWith("image/") -> "image"; mimeType.startsWith("video/") -> "video"; else -> "other" }
        return JSONObject().apply {
            put("path",    dst.absolutePath)
            put("fileUri", "file://${dst.absolutePath}")
            put("mimeType", mimeType)
            put("extension", ext)
            put("type", type)
            if (includeBase64) fileToBase64(dst, mimeType)?.let { put("base64", it) }
        }
    }

    private fun mimeTypeToExt(mimeType: String): String = when {
        mimeType.startsWith("image/jpeg")    -> "jpg"
        mimeType.startsWith("image/png")     -> "png"
        mimeType.startsWith("image/gif")     -> "gif"
        mimeType.startsWith("image/webp")    -> "webp"
        mimeType.startsWith("video/mp4")     -> "mp4"
        mimeType.startsWith("video/quicktime")-> "mov"
        mimeType.startsWith("video/webm")    -> "webm"
        else -> mimeType.substringAfter("/").take(6).ifEmpty { "bin" }
    }

    private fun resizeAndCompress(file: File, quality: Int, maxWidth: Int?, maxHeight: Int?) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        val origW = opts.outWidth; val origH = opts.outHeight
        val needsResize = (maxWidth != null && origW > maxWidth) || (maxHeight != null && origH > maxHeight)
        if (!needsResize && quality == 90) return

        val original = BitmapFactory.decodeFile(file.absolutePath) ?: return
        val bitmap = if (needsResize) {
            val scale = minOf(
                maxWidth?.let  { it.toFloat() / origW } ?: Float.MAX_VALUE,
                maxHeight?.let { it.toFloat() / origH } ?: Float.MAX_VALUE
            )
            Bitmap.createScaledBitmap(original, (origW * scale).toInt(), (origH * scale).toInt(), true)
                .also { original.recycle() }
        } else original
        try { file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) } }
        finally { bitmap.recycle() }
    }

    private fun fileToBase64(file: File, mimeType: String): String? = try {
        "data:$mimeType;base64,${Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)}"
    } catch (e: Exception) { null }

    private fun cleanupGalleryState() {
        pendingGalleryId            = null
        pendingGalleryEvent         = null
        pendingIncludeBase64Gallery = false
        pendingGalleryQuality       = 90
        pendingGalleryMaxWidth      = null
        pendingGalleryMaxHeight     = null
    }

    private fun dispatchEvent(event: String, payloadJson: String) {
        NativeActionCoordinator.dispatchEvent(requireActivity(), event, payloadJson)
    }
}
