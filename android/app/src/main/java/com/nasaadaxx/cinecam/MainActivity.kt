package com.nasaadaxx.cinecam

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private val aiExecutor = Executors.newSingleThreadExecutor()
    private var interpreter: Interpreter? = null
    private var pendingCameraRequest: PermissionRequest? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var latestPhotoRequestId: String? = null
    private var pendingSaveRequestId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/results/", WebViewAssetLoader.PathHandler { path ->
                val requestId = path.removeSuffix(".jpg")
                if (!requestId.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
                    null
                } else {
                    val enhanced = File(cacheDir, "cinecam-$requestId.jpg")
                    val file = if (enhanced.isFile) {
                        enhanced
                    } else {
                        File(cacheDir, "cinecam-$requestId-original.jpg")
                    }
                    if (file.isFile) {
                        WebResourceResponse("image/jpeg", "binary", FileInputStream(file))
                    } else {
                        null
                    }
                }
            })
            .build()

        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            addJavascriptInterface(AiBridge(), "CineCamAI")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ) = assetLoader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean = request.url.host != ASSET_HOST
            }
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread {
                        if (request.resources.size == 1 &&
                            request.resources[0] == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                        ) {
                            if (checkSelfPermission(Manifest.permission.CAMERA) ==
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                            } else {
                                pendingCameraRequest?.deny()
                                pendingCameraRequest = request
                                requestPermissions(
                                    arrayOf(Manifest.permission.CAMERA),
                                    CAMERA_PERMISSION_REQUEST
                                )
                            }
                        } else {
                            request.deny()
                        }
                    }
                }

                override fun onShowFileChooser(
                    view: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: WebChromeClient.FileChooserParams
                ): Boolean {
                    fileChooserCallback?.onReceiveValue(null)
                    fileChooserCallback = callback
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "image/*"
                        addCategory(Intent.CATEGORY_OPENABLE)
                    }
                    startActivityForResult(
                        Intent.createChooser(intent, "Choisir une photo"),
                        IMAGE_PICKER_REQUEST
                    )
                    return true
                }
            }
        }

        setContentView(webView)
        webView.loadUrl("https://$ASSET_HOST/assets/index.html")
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == STORAGE_PERMISSION_REQUEST) {
            val requestId = pendingSaveRequestId ?: return
            pendingSaveRequestId = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                saveToGalleryAsync(requestId)
            } else {
                notifySaved(requestId, false, "Autorisez l’accès au stockage pour enregistrer la photo.")
            }
            return
        }
        if (requestCode == CAMERA_PERMISSION_REQUEST) {
            val request = pendingCameraRequest ?: return
            pendingCameraRequest = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
            } else {
                request.deny()
            }
        }
    }

    @Deprecated("Handled for the WebView image picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == IMAGE_PICKER_REQUEST) {
            val result = if (resultCode == RESULT_OK) {
                data?.data?.let { arrayOf(it) }
            } else {
                null
            }
            fileChooserCallback?.onReceiveValue(result)
            fileChooserCallback = null
        }
    }

    override fun onDestroy() {
        pendingCameraRequest?.deny()
        fileChooserCallback?.onReceiveValue(null)
        aiExecutor.shutdown()
        interpreter?.close()
        webView.destroy()
        super.onDestroy()
    }

    private inner class AiBridge {
        @JavascriptInterface
        fun enhanceImage(requestId: String, dataUrl: String) {
            if (!requestId.matches(Regex("[A-Za-z0-9_-]{1,64}")) ||
                !dataUrl.startsWith(JPEG_DATA_PREFIX) ||
                dataUrl.length > MAX_DATA_URL_LENGTH
            ) {
                notifyError(requestId, "La photo ne peut pas être traitée.")
                return
            }

            aiExecutor.execute {
                try {
                    val encoded = dataUrl.substring(JPEG_DATA_PREFIX.length)
                    val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                    val previousRequestId = latestPhotoRequestId
                    val originalFile = File(cacheDir, "cinecam-$requestId-original.jpg")
                    val resultFile = File(cacheDir, "cinecam-$requestId.jpg")
                    originalFile.writeBytes(bytes)
                    latestPhotoRequestId = requestId
                    previousRequestId?.takeIf { it != requestId }?.let {
                        File(cacheDir, "cinecam-$it.jpg").delete()
                        File(cacheDir, "cinecam-$it-original.jpg").delete()
                    }
                    val enhanced = enhance(bytes)
                    val temporaryFile = File(cacheDir, "cinecam-$requestId.processing")
                    try {
                        FileOutputStream(temporaryFile).use { output ->
                            if (!enhanced.compress(Bitmap.CompressFormat.JPEG, 92, output)) {
                                throw IllegalStateException("Impossible d’enregistrer l’image améliorée.")
                            }
                        }
                        temporaryFile.copyTo(resultFile, overwrite = true)
                    } finally {
                        enhanced.recycle()
                        temporaryFile.delete()
                    }
                    originalFile.delete()
                    val result = "https://$ASSET_HOST/results/$requestId.jpg"
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "window.onCineCamAIResult(${JSONObject.quote(requestId)},${JSONObject.quote(result)})",
                            null
                        )
                    }
                } catch (error: OutOfMemoryError) {
                    notifyError(requestId, "Mémoire insuffisante. Réessayez avec une photo plus petite.")
                } catch (error: Exception) {
                    notifyError(
                        requestId,
                        error.message ?: "L’amélioration IA a échoué."
                    )
                }
            }
        }

        @JavascriptInterface
        fun saveImage(requestId: String) {
            if (!requestId.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
                return
            }
            val enhanced = File(cacheDir, "cinecam-$requestId.jpg")
            val image = if (enhanced.isFile) {
                enhanced
            } else {
                File(cacheDir, "cinecam-$requestId-original.jpg")
            }
            if (!image.isFile) {
                notifySaved(requestId, false, "La photo améliorée est introuvable.")
                return
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                runOnUiThread {
                    pendingSaveRequestId = requestId
                    requestPermissions(
                        arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                        STORAGE_PERMISSION_REQUEST
                    )
                }
                return
            }
            saveToGalleryAsync(requestId)
        }

        private fun notifyError(requestId: String, message: String) {
            if (!requestId.matches(Regex("[A-Za-z0-9_-]{1,64}"))) return
            runOnUiThread {
                webView.evaluateJavascript(
                    "window.onCineCamAIError(${JSONObject.quote(requestId)},${JSONObject.quote(message)})",
                    null
                )
            }
        }

    }

    private fun notifySaved(requestId: String, succeeded: Boolean, message: String) {
        runOnUiThread {
            webView.evaluateJavascript(
                "window.onCineCamAISaved(${JSONObject.quote(requestId)},$succeeded,${JSONObject.quote(message)})",
                null
            )
        }
    }

    private fun saveToGalleryAsync(requestId: String) {
        aiExecutor.execute {
            try {
                val enhanced = File(cacheDir, "cinecam-$requestId.jpg")
                val image = if (enhanced.isFile) {
                    enhanced
                } else {
                    File(cacheDir, "cinecam-$requestId-original.jpg")
                }
                check(image.isFile) { "La photo améliorée est introuvable." }
                saveToGallery(image)
                notifySaved(requestId, true, "Photo enregistrée dans Images/CinéCam.")
            } catch (error: Exception) {
                notifySaved(
                    requestId,
                    false,
                    error.message ?: "Impossible d’enregistrer la photo."
                )
            }
        }
    }

    private fun saveToGallery(image: File) {
        val name = "CineCam_${System.currentTimeMillis()}.jpg"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/CinéCam"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Impossible de créer le fichier dans la galerie.")
            try {
                val destination = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Impossible d’écrire dans la galerie.")
                FileInputStream(image).use { input ->
                    destination.use { input.copyTo(it) }
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } catch (error: Exception) {
                contentResolver.delete(uri, null, null)
                throw error
            }
        } else {
            val directory = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "CinéCam"
            )
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Impossible de créer le dossier de photos.")
            }
            val destination = File(directory, name)
            FileInputStream(image).use { input ->
                FileOutputStream(destination).use { input.copyTo(it) }
            }
            sendBroadcast(
                Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(destination))
            )
        }
    }

    private fun enhance(encodedImage: ByteArray): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encodedImage, 0, encodedImage.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Fichier image invalide." }

        var sampleSize = 1
        while (max(bounds.outWidth, bounds.outHeight) / sampleSize > MAX_INPUT_EDGE * 2) {
            sampleSize *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            encodedImage,
            0,
            encodedImage.size,
            BitmapFactory.Options().apply { inSampleSize = sampleSize }
        ) ?: throw IllegalArgumentException("La photo ne peut pas être décodée.")

        val scale = min(1f, MAX_INPUT_EDGE.toFloat() / max(decoded.width, decoded.height))
        val input = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * scale).toInt().coerceAtLeast(1),
                (decoded.height * scale).toInt().coerceAtLeast(1),
                true
            ).also { decoded.recycle() }
        } else {
            decoded
        }

        val outputWidth = input.width * SCALE_FACTOR
        val outputHeight = input.height * SCALE_FACTOR
        val output = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
        val tileColumns = tileStarts(input.width, TILE_WIDTH, TILE_WIDTH - TILE_OVERLAP)
        val tileRows = tileStarts(input.height, TILE_HEIGHT, TILE_HEIGHT - TILE_OVERLAP)
        val paddedWidth = tileColumns.last() + TILE_WIDTH
        val paddedHeight = tileRows.last() + TILE_HEIGHT
        val padded = Bitmap.createBitmap(paddedWidth, paddedHeight, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(input, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        Canvas(padded).drawRect(0f, 0f, paddedWidth.toFloat(), paddedHeight.toFloat(), paint)
        input.recycle()

        var completed = false
        try {
            val model = getInterpreter()
            val inputBuffer = ByteBuffer.allocateDirect(
                TILE_WIDTH * TILE_HEIGHT * CHANNELS * FLOAT_BYTES
            ).order(ByteOrder.nativeOrder())
            val outputBuffer = ByteBuffer.allocateDirect(
                MODEL_OUTPUT_WIDTH * MODEL_OUTPUT_HEIGHT * CHANNELS * FLOAT_BYTES
            ).order(ByteOrder.nativeOrder())
            val outputFloats: FloatBuffer = outputBuffer.asFloatBuffer()
            val sourcePixels = IntArray(TILE_WIDTH * TILE_HEIGHT)
            val enhancedPixels = IntArray(MODEL_OUTPUT_WIDTH * MODEL_OUTPUT_HEIGHT)

            for ((row, tileY) in tileRows.withIndex()) {
                for ((column, tileX) in tileColumns.withIndex()) {
                    padded.getPixels(
                        sourcePixels,
                        0,
                        TILE_WIDTH,
                        tileX,
                        tileY,
                        TILE_WIDTH,
                        TILE_HEIGHT
                    )
                    inputBuffer.clear()
                    for (pixel in sourcePixels) {
                        inputBuffer.putFloat(((pixel shr 16) and 0xff).toFloat())
                        inputBuffer.putFloat(((pixel shr 8) and 0xff).toFloat())
                        inputBuffer.putFloat((pixel and 0xff).toFloat())
                    }
                    inputBuffer.rewind()
                    outputBuffer.clear()
                    model.run(inputBuffer, outputBuffer)
                    outputFloats.rewind()
                    for (i in enhancedPixels.indices) {
                        val red = outputFloats.get().coerceIn(0f, 255f).toInt()
                        val green = outputFloats.get().coerceIn(0f, 255f).toInt()
                        val blue = outputFloats.get().coerceIn(0f, 255f).toInt()
                        enhancedPixels[i] = Color.rgb(red, green, blue)
                    }

                    val cropLeft = if (column == 0) 0 else TILE_OVERLAP / 2
                    val cropRight = if (column == tileColumns.lastIndex) 0 else TILE_OVERLAP / 2
                    val cropTop = if (row == 0) 0 else TILE_OVERLAP / 2
                    val cropBottom = if (row == tileRows.lastIndex) 0 else TILE_OVERLAP / 2
                    val destinationX = (tileX + cropLeft) * SCALE_FACTOR
                    val destinationY = (tileY + cropTop) * SCALE_FACTOR
                    val visibleWidth = min(
                        (TILE_WIDTH - cropLeft - cropRight) * SCALE_FACTOR,
                        outputWidth - destinationX
                    )
                    val visibleHeight = min(
                        (TILE_HEIGHT - cropTop - cropBottom) * SCALE_FACTOR,
                        outputHeight - destinationY
                    )
                    if (visibleWidth > 0 && visibleHeight > 0) {
                        output.setPixels(
                            enhancedPixels,
                            cropTop * SCALE_FACTOR * MODEL_OUTPUT_WIDTH + cropLeft * SCALE_FACTOR,
                            MODEL_OUTPUT_WIDTH,
                            destinationX,
                            destinationY,
                            visibleWidth,
                            visibleHeight
                        )
                    }
                }
            }

            completed = true
            return output
        } finally {
            padded.recycle()
            if (!completed) output.recycle()
        }
    }

    private fun tileStarts(length: Int, tileSize: Int, step: Int): List<Int> {
        val starts = mutableListOf(0)
        while (starts.last() + tileSize < length) {
            starts.add(starts.last() + step)
        }
        return starts
    }

    private fun getInterpreter(): Interpreter {
        interpreter?.let { return it }
        val descriptor = assets.openFd(MODEL_FILE)
        val mappedModel = FileInputStream(descriptor.fileDescriptor).channel.use { channel ->
            channel.map(
                FileChannel.MapMode.READ_ONLY,
                descriptor.startOffset,
                descriptor.declaredLength
            )
        }
        descriptor.close()
        return Interpreter(
            mappedModel,
            Interpreter.Options().setNumThreads(4)
        ).also {
            val inputShape = it.getInputTensor(0).shape()
            val outputShape = it.getOutputTensor(0).shape()
            check(inputShape.contentEquals(intArrayOf(1, TILE_HEIGHT, TILE_WIDTH, CHANNELS))) {
                "La forme d’entrée du modèle IA est invalide."
            }
            check(outputShape.contentEquals(intArrayOf(1, MODEL_OUTPUT_HEIGHT, MODEL_OUTPUT_WIDTH, CHANNELS))) {
                "La forme de sortie du modèle IA est invalide."
            }
            interpreter = it
        }
    }

    companion object {
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private const val MODEL_FILE = "compressed_esrgan.tflite"
        private const val CAMERA_PERMISSION_REQUEST = 1001
        private const val IMAGE_PICKER_REQUEST = 1002
        private const val STORAGE_PERMISSION_REQUEST = 1003
        private const val MAX_DATA_URL_LENGTH = 32_000_000
        private const val MAX_INPUT_EDGE = 960
        private const val TILE_WIDTH = 320
        private const val TILE_HEIGHT = 180
        private const val TILE_OVERLAP = 32
        private const val MODEL_OUTPUT_WIDTH = 1280
        private const val MODEL_OUTPUT_HEIGHT = 720
        private const val SCALE_FACTOR = 4
        private const val CHANNELS = 3
        private const val FLOAT_BYTES = 4
        private const val JPEG_DATA_PREFIX = "data:image/jpeg;base64,"
    }
}
