package com.fanmaker.sdk

import android.Manifest
import android.app.AlertDialog
import android.content.*
import android.content.pm.PackageManager
import android.hardware.camera2.CameraDevice
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.webkit.*
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.core.view.updatePadding
import com.android.volley.Request
import com.android.volley.toolbox.JsonObjectRequest
import com.android.volley.toolbox.Volley
import com.fanmaker.sdk.databinding.FanmakerSdkWebviewBinding
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

import com.fanmaker.sdk.FanMakerSDKs

import android.graphics.Bitmap
import android.widget.FrameLayout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
class FanMakerSDKWebView : AppCompatActivity() {
    private lateinit var fanMakerSDK: FanMakerSDK
    private lateinit var fanMakerSharedPreferences: FanMakerSharedPreferences
    private lateinit var loadingFrame: FrameLayout

    // Temporary URI for camera photo
    private var cameraPhotoUri: Uri? = null

    private val permission = arrayOf(
        Manifest.permission.CAMERA
    )
    private val MEDIA_RESULTCODE = 1
    private val PERMISSION_RESULTCODE = 2
    private val REQUEST_SELECT_FILE = 100
    private val REQUEST_IMAGE_CAPTURE = 1
    private val FILENAME_FORMAT = "yyyyMMdd-HHmmssSSS"
    private var lensFacing = CameraSelector.LENS_FACING_FRONT

    private var mUploadMessage: ValueCallback<Uri>? = null
    private var uploadMessage: ValueCallback<Array<Uri>>? = null

    // Activity Result Launcher for file chooser
    private lateinit var fileChooserLauncher: androidx.activity.result.ActivityResultLauncher<Intent>
    private lateinit var authSession: FanMakerSDKAuthSession
    // Activity Result Launcher for image picker (gallery)
    private lateinit var imagePickerLauncher: androidx.activity.result.ActivityResultLauncher<androidx.activity.result.PickVisualMediaRequest>

    private lateinit var cameraExecutor: ExecutorService
    private var imageCapture: ImageCapture? = null

    private lateinit var backgroundHandlerThread: HandlerThread
    private lateinit var backgroundHandler: android.os.Handler

    private lateinit var fanMakerCameraProvider: ProcessCameraProvider
    private var camPermissionMethod: String? = null
    private var fanMakerFileChooserParams: WebChromeClient.FileChooserParams? = null

    private lateinit var viewBinding: FanmakerSdkWebviewBinding

    /** The key this screen was launched for; see [onNewIntent]. */
    private var boundKey: String? = null
    private fun startBackgroundThread() {
        backgroundHandlerThread = HandlerThread("CameraVideoThread")
        backgroundHandlerThread.start()
        backgroundHandler = android.os.Handler(
            backgroundHandlerThread.looper
        )
    }

    private fun stopBackgroundThread() {
        backgroundHandlerThread.quitSafely()
        backgroundHandlerThread.join()
    }

    private fun setupWindowInsets() {
        val rootView = viewBinding.root
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())

            // Apply padding for system bars to the main container, allowing WebView to extend behind them
            view.updatePadding(
                top = insets.top,
                left = insets.left,
                right = insets.right,
                bottom = insets.bottom
            )

            WindowInsetsCompat.CONSUMED
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Register this activity so legacy integrations can still finish it via the
        // deprecated ActivityTracker. The SDK itself no longer needs this — it closes
        // its own activity on the "close" action (see FanMakerSDK.onClose).
        @Suppress("DEPRECATION")
        ActivityTracker.register(this)

        // The activity declares a NoActionBar theme, so normally there is
        // nothing to hide. This covers a host that re-declares the activity in
        // their own manifest with a theme of their own: the SDK's screen must
        // not carry the host app's name above FanMaker content.
        supportActionBar?.hide()

        // Enable edge-to-edge display
        WindowCompat.setDecorFitsSystemWindows(window, false)

        authSession = FanMakerSDKAuthSession(this,
            context = { this },
            sdk = { boundKey?.let { FanMakerSDKs.getInstance(this, it) } },
            webView = { findViewById(R.id.fanmaker_sdk_webview) },
            loadDestination = { loadPendingDestination(it) }
        )

        // Register ActivityResultLauncher for file chooser
        fileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val data: Intent? = result.data
                val isCamera = data == null || data.data == null
                val results: Array<Uri>? = when {
                    isCamera && cameraPhotoUri != null -> arrayOf(cameraPhotoUri!!)
                    data != null && data.clipData != null -> Array(data.clipData!!.itemCount) { i -> data.clipData!!.getItemAt(i).uri }
                    data != null && data.data != null -> arrayOf(data.data!!)
                    else -> null
                }
                uploadMessage?.onReceiveValue(results)
            } else {
                uploadMessage?.onReceiveValue(null)
            }
            uploadMessage = null
            cameraPhotoUri = null
        }

        // Register ActivityResultLauncher for image picker (gallery)
        imagePickerLauncher = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            val results: Array<Uri>? = if (uri != null) arrayOf(uri) else null
            uploadMessage?.onReceiveValue(results)
            uploadMessage = null
        }

        setContentView(R.layout.fanmaker_sdk_webview)

        val fanMakerKey = intent.getStringExtra("fanMakerKey")
        boundKey = fanMakerKey
        if (fanMakerKey == null) {
            Log.e("FanMakerSDKWebView", "fanMakerKey is null. Cannot initialize FanMakerSDK.")
            finish() // Close the activity
            return
        }

        // Context-aware lookup, so a push tap that starts a cold process can
        // rebuild the instance from persisted state instead of dying here
        // because the host had not registered it yet.
        val fanMakerSDK = FanMakerSDKs.getInstance(this, fanMakerKey)
        if (fanMakerSDK == null) {
            Log.e(TAG, "Failed to get instance of FanMakerSDK.")
            finish() // Close the activity
            return
        }

        // A push tap can name its destination directly on the launch intent,
        // rather than requiring the host to reach into the SDK instance before
        // starting this activity - which a cold-start tap often cannot do,
        // because nothing has initialized the SDK yet.
        //
        // The extra is UNTRUSTED. Only the host app can start this activity -
        // it is not exported - but the destination usually comes from a push
        // payload. It is validated before use, and must never be handed to
        // loadUrl directly. It matters because the
        // webview sends the fan's identifiers as request headers and the page
        // can read the identifier lexicon and session token back through the
        // JS bridge - so honouring an arbitrary URL here would hand those to
        // whoever asked.
        intent.getStringExtra("fanMakerDeepLink")?.let { requested ->
            when {
                // A genuine path is safe: it can only ever be resolved against
                // our own base URL. openPath rejects anything that smuggles in a
                // host, so its result is what decides here.
                requested.startsWith("/") ->
                    if (fanMakerSDK.openPath(requested)) {
                        Log.i("FanMakerSDKWebView", "deep link from intent: $requested")
                    } else {
                        Log.e(
                            "FanMakerSDKWebView",
                            "ignoring fanMakerDeepLink extra, not a usable path: $requested"
                        )
                    }
                // A full URL is only honoured if the SDK claims it.
                fanMakerSDK.openUrl(requested) ->
                    Log.i("FanMakerSDKWebView", "deep link from intent: $requested")
                else ->
                    Log.e(
                        "FanMakerSDKWebView",
                        "ignoring fanMakerDeepLink extra, not a first-party destination: $requested"
                    )
            }
        }

        // One webview per key. A second launch for a key that already has one
        // on screen hands its destination to that webview and steps aside,
        // rather than stacking a duplicate the fan then has to back out of
        // twice. Runs after the deep link extra above, so the destination is
        // already on the instance and nothing is lost by finishing here.
        val existing = liveActivityFor(fanMakerKey)
        if (existing != null && existing !== this) {
            Log.i(TAG, "a webview is already open for key '$fanMakerKey'; handing over and closing this one")
            existing.loadPendingDestination(fanMakerSDK)
            finish()
            return
        }
        claimRunningKey(fanMakerKey, this)

        fanMakerSharedPreferences = FanMakerSharedPreferences(getApplicationContext(), fanMakerSDK!!.apiKey)

        viewBinding = FanmakerSdkWebviewBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)

        // Set up window insets handling
        setupWindowInsets()
    viewBinding.imageCaptureButton.setOnClickListener { takePhoto() }
    viewBinding.closeCameraButton.setOnClickListener { closeCamera() }
    viewBinding.switchCameraButton.setOnClickListener { flipCamera() }

    // Hide camera overlay by default
    viewBinding.viewFinder.visibility = View.GONE
    viewBinding.imageCaptureButton.visibility = View.GONE
    viewBinding.closeCameraButton.visibility = View.GONE
    viewBinding.switchCameraButton.visibility = View.GONE

        cameraExecutor = Executors.newSingleThreadExecutor()

        val webView = findViewById<WebView>(R.id.fanmaker_sdk_webview)
        FanMakerSDK.useOwnWebProfile(webView)

        // Enable WebView debugging for Chrome DevTools
        // if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
        //     WebView.setWebContentsDebuggingEnabled(true)
        // }

        loadingFrame = if (!fanMakerSDK.useDarkLoadingScreen) {
            findViewById(R.id.fanmaker_sdk_light_loading_frame)
        } else {
            findViewById(R.id.fanmaker_sdk_dark_loading_frame)
        }
        fanMakerSDK.loadingBackgroundColor?.let { loadingFrame.setBackgroundColor(it) }
        fanMakerSDK.loadingAnimationDrawable?.let { drawableResId ->
            loadingFrame.removeAllViews()
            val maxWidth = (resources.displayMetrics.widthPixels * 0.7).toInt()
            val imageView = android.widget.ImageView(this)
            imageView.setImageResource(drawableResId)
            imageView.adjustViewBounds = true
            imageView.layoutParams = FrameLayout.LayoutParams(
                maxWidth,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER
            )
            loadingFrame.addView(imageView)
            val drawable = imageView.drawable
            if (drawable is android.graphics.drawable.AnimationDrawable) {
                drawable.start()
            }
        }
        loadingFrame.visibility = FrameLayout.VISIBLE

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                loadingFrame.visibility = FrameLayout.GONE
                fanMakerSDK?.clearWebStorageIfPending(view, url)
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                Log.e("FANMAKER", "WebView error: ${error?.description} for URL: ${request?.url}")
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                Log.w("FANMAKER", "Loading URL: ${request?.url}")
                return super.shouldOverrideUrlLoading(view, request)
            }
        }

        webView.webChromeClient = WebChromeClient()

        webView.settings.javaScriptEnabled = true
        webView.settings.javaScriptCanOpenWindowsAutomatically = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowContentAccess = true
        webView.settings.mediaPlaybackRequiresUserGesture = false

        // Allow mixed content for Charles Proxy debugging
        webView.settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

        // New-window requests (target="_blank", window.open) come to
        // onCreateWindow, which sends a tap off first-party hosts to the
        // browser and loads anything else here, as 4.0 did.
        webView.settings.setSupportMultipleWindows(true)
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.grant(request?.resources)
            }

            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                val sdk = fanMakerSDK ?: return false
                return view != null && sdk.routeNewWindow(this@FanMakerSDKWebView, view, isUserGesture, resultMsg)
            }

            private fun openFileChooser(uploadMsg: ValueCallback<Uri>) {
                mUploadMessage = uploadMsg
                val intent = Intent(Intent.ACTION_GET_CONTENT)
                intent.addCategory(Intent.CATEGORY_OPENABLE)
                intent.type = "*/*"
                fileChooserLauncher.launch(Intent.createChooser(intent, "File Chooser"))
            }
            private val cameraStateCallback = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {}

                override fun onDisconnected(cameraDevice: CameraDevice) {
                    Log.w("CAMERA", "DISCONNECTED")
                }

                override fun onError(cameraDevice: CameraDevice, error: Int) {
                    val errorMsg = when(error) {
                        ERROR_CAMERA_DEVICE -> "Fatal (device)"
                        ERROR_CAMERA_DISABLED -> "Device policy"
                        ERROR_CAMERA_IN_USE -> "Camera in use"
                        ERROR_CAMERA_SERVICE -> "Fatal (service)"
                        ERROR_MAX_CAMERAS_IN_USE -> "Maximum cameras in use"
                        else -> "Unknown"
                    }
                    Log.w("CAMERA ERROR", "Error when trying to connect camera $errorMsg")
                }
            }

            private fun selectImage(fileChooserParams: FileChooserParams?) {
                val dialogBuilder = AlertDialog.Builder(this@FanMakerSDKWebView)

                dialogBuilder.setTitle("Choose Source")
                dialogBuilder.setCancelable(true)
                dialogBuilder.setItems(arrayOf("Camera", "Gallery")) { dialog, which ->
                    when (which) {
                        0 -> {
                            // Camera selected, check permission first
                            camPermissionMethod = "startCamera"
                            if (ActivityCompat.checkSelfPermission(this@FanMakerSDKWebView, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                startCamera()
                            } else {
                                askPermissions()
                            }
                        }
                        1 -> {
                            // Gallery selected, no permission required for PickVisualMedia
                            camPermissionMethod = null
                            openPicker()
                        }
                    }
                    dialog.dismiss()
                }
                val alert = dialogBuilder.create()
                alert.show()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                uploadMessage?.onReceiveValue(null)
                uploadMessage = null
                uploadMessage = filePathCallback

                fanMakerFileChooserParams = fileChooserParams

                // Show dialog to choose Camera or Gallery, then use custom CameraX overlay for Camera
                selectImage(fileChooserParams)
                return true
            }
        }

        val jsInterface = FanMakerSDKWebInterface(this,
            fanMakerSDK,
            { authorized ->
                var jsString: String = "FanMakerReceiveLocationAuthorization("
                if (authorized) jsString = "${jsString}true)"
                else jsString = "${jsString}false)"
                Log.w("FANMAKER", jsString)

                this@FanMakerSDKWebView.runOnUiThread {
                    webView.evaluateJavascript(jsString, null)
                }
            },
            { location ->
                val jsString: String =
                    "FanMakerReceiveLocation({ lat: ${location.latitude}, lng: ${location.longitude} })"
                Log.w("FANMAKER", jsString)

                this@FanMakerSDKWebView.runOnUiThread {
                    webView.evaluateJavascript(jsString, null)
                }
            },
            onCloseRequested = { if (!isFinishing && !isDestroyed) finish() }
        )

        webView.addJavascriptInterface(jsInterface, "fanmaker")
        authSession.attach(webView)

        val queue = Volley.newRequestQueue(this)
        val url = "${FanMakerSDKHttpRequest.URL}/site_details/sdk"

        val request = object: JsonObjectRequest(Request.Method.GET, url, null,
            { response ->
                val status = response.getInt("status")
                if (status == 200) {
                    val data = response.getJSONObject("data")
                    fanMakerSDK!!.applySiteDetails(data)

                    fanMakerSDK!!.formatUrl { formattedUrl ->
                        webView.loadUrl(formattedUrl, fanMakerSDK!!.webViewHeaders())
                    }
                } else {
                    webView.loadUrl("https://admin.fanmaker.com/500")
                }
            },
            { error ->
                Log.w("FANMAKER", "ERROR: $error")
                webView.loadUrl("https://admin.fanmaker.com/500")
            }
        ) {
            override fun getHeaders(): MutableMap<String, String> {
                return fanMakerSDK!!.webViewHeaders()
            }
        }

        queue.add(request)
    }

    fun genericAlert(message: String) {
        val dialogBuilder = AlertDialog.Builder(this@FanMakerSDKWebView)

        // dialogBuilder.setTitle("Unable to complete your request")
        dialogBuilder.setMessage(message)
        dialogBuilder.setCancelable(false)
        dialogBuilder.setNegativeButton("Close", DialogInterface.OnClickListener { dialog, id -> dialog.cancel() })
        var alert = dialogBuilder.create()
        alert.show()
    }


    private fun openPicker() {
        imagePickerLauncher.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun launchCamera() {
        // Show overlay
        viewBinding.viewFinder.visibility = View.VISIBLE
        viewBinding.imageCaptureButton.visibility = View.VISIBLE
        viewBinding.closeCameraButton.visibility = View.VISIBLE
        viewBinding.switchCameraButton.visibility = View.VISIBLE

        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build()
            val imageCapture = ImageCapture.Builder().build()
            this.imageCapture = imageCapture
            val cameraSelector = CameraSelector.Builder()
                .requireLensFacing(lensFacing)
                .build()

            preview.setSurfaceProvider(viewBinding.viewFinder.surfaceProvider)
            cameraProvider.unbindAll()
            try {
                val camera = cameraProvider.bindToLifecycle(
                    this,
                    cameraSelector,
                    preview,
                    imageCapture
                )
            } catch (e: Exception) {
                Log.e("CameraX", "Failed to bind camera: ${e.message}", e)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startCamera() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            // Permission is already granted
            launchCamera()
        } else {
            // Permission is not granted, request it
            askPermissions()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    // No longer needed; permission handling is done via permReqLauncher
    }

    private fun closeCamera() {
        viewBinding.viewFinder.visibility = View.GONE
        viewBinding.closeCameraButton.visibility = View.GONE
        viewBinding.imageCaptureButton.visibility = View.GONE
        viewBinding.switchCameraButton.visibility = View.GONE
        imageCapture = null
        uploadMessage?.onReceiveValue(null)
        uploadMessage = null
    }

    private fun flipCamera() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            CameraSelector.LENS_FACING_BACK
        } else {
            CameraSelector.LENS_FACING_FRONT
        }
        Log.d("CameraX", "flipCamera called, new lensFacing: $lensFacing")
        launchCamera()
    }

    private fun takePhoto() {
        val imageCapture = imageCapture ?: return
        val name = SimpleDateFormat(FILENAME_FORMAT, Locale.US)
            .format(System.currentTimeMillis())

        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if(Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FanMaker")
            }
        }

        val outputOptions = ImageCapture.OutputFileOptions
            .Builder(contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                contentValues
            ).build()

        imageCapture.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onError(exc: ImageCaptureException) {
                    Log.e("IMAGE CAPTURE FAILURE", "Photo capture failed: ${exc.message}", exc)
                }

                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    var results: Array<Uri>? = arrayOf(output.savedUri!!)

                    uploadMessage?.onReceiveValue(results)
                    uploadMessage = null
                    closeCamera()
                }
            }
        )
    }

    private val permReqLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
        val granted = permissions.entries.all { it.value == true }
        if (granted) {
            if(camPermissionMethod == "startCamera") { startCamera() }
            else if(camPermissionMethod == "openPicker") { openPicker() }
            camPermissionMethod = null
        } else {
            camPermissionMethod = null
            genericAlert("Please make sure the app has access to your Camera and Media Gallery to use this feature.")
            uploadMessage?.onReceiveValue(null)
            uploadMessage = null
        }
    }

    private fun askPermissions() {
//        ActivityCompat.requestPermissions(this, permission, PERMISSION_RESULTCODE)
        permReqLauncher.launch(permission)
    }

    private fun isPermissionGranted(): Boolean {
        permission.forEach {
            if(ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED)
                return false
        }
        return true
    }

    fun getImageUri(context: Context, bitmap: Bitmap): Uri {
        // Get the application's cache directory
        val filesDir = context.externalCacheDir
        val imageFile = File(filesDir, "share_image_" + System.currentTimeMillis() + ".png")

        // Write the bitmap to a file
        val bos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val bitmapData = bos.toByteArray()

        // Save bitmap to file
        val fos = FileOutputStream(imageFile)
        fos.write(bitmapData)
        fos.flush()
        fos.close()

        // Use FileProvider to get a content URI
        return Uri.fromFile(imageFile)
    }

    override fun onDestroy() {
        super.onDestroy()
        // Unregister this activity (kept for backward compat; see register()).
        @Suppress("DEPRECATION")
        ActivityTracker.unregister(this)
        releaseRunningKey(this)
        // Unset when onCreate finished early (a duplicate screen for this key, or
        // no SDK instance); shutting it down then threw and killed the app.
        if (::cameraExecutor.isInitialized) cameraExecutor.shutdown()
    }

    /**
     * Load whatever destination is currently queued on the SDK instance.
     *
     * Used when a second launch arrives for a key that already has a webview
     * open: rather than stacking a duplicate, the destination is handed to the
     * webview already on screen. Without this a push tap while the SDK was
     * open would be deduplicated into doing nothing at all.
     */
    /**
     * Handles a launch that Android routed to this already-running activity
     * rather than creating a second one.
     *
     * `present()` asks for that routing when a webview is already open for the
     * key, so a repeat open - a push tap arriving while the SDK is on screen,
     * say - reuses this screen and navigates it, instead of stacking a copy the
     * fan then has to back out of twice.
     */
    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)

        val incomingKey = newIntent.getStringExtra("fanMakerKey")
        if (incomingKey == null || incomingKey != boundKey) {
            // Android matched on the activity class, which is shared by every
            // instance, so a different key can land here. That one needs its
            // own screen rather than this one navigating away from the fan who
            // is looking at it.
            Log.i(TAG, "ignoring a re-launch for key '$incomingKey'; this screen belongs to '$boundKey'")
            return
        }

        val sdk = FanMakerSDKs.getInstance(this, incomingKey) ?: return

        // Same validation as a cold launch: the extra is untrusted.
        newIntent.getStringExtra("fanMakerDeepLink")?.let { requested ->
            when {
                requested.startsWith("/") ->
                    if (sdk.openPath(requested)) {
                        Log.i(TAG, "re-launch destination: $requested")
                    } else {
                        Log.e(TAG, "ignoring fanMakerDeepLink extra, not a usable path: $requested")
                    }
                sdk.openUrl(requested) -> Log.i(TAG, "re-launch destination: $requested")
                else -> Log.e(
                    TAG,
                    "ignoring fanMakerDeepLink extra, not a first-party destination: $requested"
                )
            }
        }

        Log.i(TAG, "reusing the open webview for key '$incomingKey'")
        loadPendingDestination(sdk)
    }

    internal fun loadPendingDestination(sdk: FanMakerSDK) {
        if (isFinishing || isDestroyed) return
        if (sdk.deepLinkUrl.isEmpty()) return
        sdk.formatUrl { formattedUrl ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val view = findViewById<WebView>(R.id.fanmaker_sdk_webview)
                if (view == null) {
                    Log.e(TAG, "no webview to hand the destination to")
                    return@runOnUiThread
                }
                Log.i(TAG, "loading pending destination: ${withoutSignInKey(formattedUrl)}")
                view.loadUrl(formattedUrl, sdk.webViewHeaders())
            }
        }
    }

    companion object {
        private const val TAG = "FanMakerSDKWebView"

        // Live webviews by fanMakerKey. Weak, so an activity that went away
        // without onDestroy running cannot hold a key hostage - a stale entry
        // is pruned on the next look rather than blocking relaunch forever.
        // Process-scoped by nature, so a killed process starts clean.
        private val runningByKey = mutableMapOf<String, java.lang.ref.WeakReference<FanMakerSDKWebView>>()

        private fun prune() {
            runningByKey.entries.removeAll { (_, ref) ->
                val activity = ref.get()
                activity == null || activity.isFinishing || activity.isDestroyed
            }
        }

        /** Keys that currently have a webview on screen. */
        @JvmStatic
        val runningKeys: Set<String>
            get() = synchronized(runningByKey) {
                prune()
                runningByKey.keys.toSet()
            }

        /** Whether [key] already has a webview on screen. */
        @JvmStatic
        fun isRunning(key: String): Boolean = synchronized(runningByKey) {
            prune()
            runningByKey.containsKey(key)
        }

        /** Finishes the webview open for [key], if there is one. */
        @JvmStatic
        fun finishRunning(key: String) {
            val activity = liveActivityFor(key) ?: return
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) activity.finish()
            }
        }

        private fun liveActivityFor(key: String): FanMakerSDKWebView? = synchronized(runningByKey) {
            prune()
            runningByKey[key]?.get()
        }

        private fun claimRunningKey(key: String, activity: FanMakerSDKWebView) {
            synchronized(runningByKey) {
                prune()
                runningByKey[key] = java.lang.ref.WeakReference(activity)
            }
        }

        private fun releaseRunningKey(activity: FanMakerSDKWebView) {
            synchronized(runningByKey) {
                runningByKey.entries.removeAll { (_, ref) ->
                    val held = ref.get()
                    held == null || held === activity
                }
            }
        }
    }
}
