package com.jeridj1.remotedroid.device.capture

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Size
import java.nio.ByteBuffer

/**
 * Back camera, JPEG on request, using Camera2 exactly as the platform documents it.
 *
 * Runs as a `camera` foreground service with an ongoing notification, so Android shows the
 * camera indicator while it is open. That indicator is the point of the API and is left
 * alone. `START_NOT_STICKY`: the camera is never reopened automatically.
 */
class CameraCaptureService : Service() {

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var sessionReady = false

    @Volatile
    private var wantFrame = false

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("rd-camera-capture").apply { start() }
        handler = Handler(thread.looper)
        startForeground(
            NOTIFICATION_ID,
            CaptureNotification.build(
                this,
                NOTIFICATION_ID,
                "Camera capture",
                "Remote Droid is using the camera."
            )
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            CapturePaths.ACTION_START -> openCamera()
            CapturePaths.ACTION_FRAME -> captureFrame()
            CapturePaths.ACTION_STOP -> {
                closeCamera()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------ setup

    private fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            CaptureFiles.fail(
                this,
                CapturePaths.CAMERA,
                "Camera permission was never granted on ellis. Open Remote Droid on the phone " +
                    "and use \"Grant camera permission\" once."
            )
            return
        }
        if (camera != null) return

        val manager = getSystemService(CameraManager::class.java)
        if (manager == null) {
            CaptureFiles.fail(this, CapturePaths.CAMERA, "No camera service on this device.")
            return
        }

        handler.post {
            try {
                val id = backCameraId(manager) ?: run {
                    CaptureFiles.fail(this, CapturePaths.CAMERA, "No camera is available.")
                    return@post
                }
                val size = chooseSize(manager, id)
                val imageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
                imageReader.setOnImageAvailableListener({ onImageAvailable() }, handler)
                reader = imageReader

                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        camera = device
                        device.createCaptureSession(
                            listOf(imageReader.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(configured: CameraCaptureSession) {
                                    session = configured
                                    sessionReady = true
                                }

                                override fun onConfigureFailed(failed: CameraCaptureSession) {
                                    sessionReady = false
                                    CaptureFiles.fail(this@CameraCaptureService, CapturePaths.CAMERA, "The camera session could not be configured.")
                                }
                            },
                            handler
                        )
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        camera = null
                        sessionReady = false
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        camera = null
                        sessionReady = false
                        CaptureFiles.fail(this@CameraCaptureService, CapturePaths.CAMERA, "Camera error $error.")
                    }
                }, handler)
            } catch (error: Exception) {
                CaptureFiles.fail(this, CapturePaths.CAMERA, "Could not open the camera: ${error.message}")
            }
        }
    }

    private fun backCameraId(manager: CameraManager): String? {
        val ids = manager.cameraIdList
        return ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }

    private fun chooseSize(manager: CameraManager, id: String): Size {
        val characteristics = manager.getCameraCharacteristics(id)
        val sizes = characteristics
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            .orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)
        return sizes.filter { it.width <= MAX_DIMENSION && it.height <= MAX_DIMENSION }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }
            ?: Size(1280, 720)
    }

    // ----------------------------------------------------------------- capture

    private fun captureFrame() {
        if (reader == null) {
            openCamera()
        }
        wantFrame = true
        handler.post {
            val configured = session
            val surface = reader?.surface
            if (!sessionReady || configured == null || surface == null) {
                wantFrame = false
                CaptureFiles.fail(
                    this,
                    CapturePaths.CAMERA,
                    "The camera is still opening. Send camera.start again in a moment."
                )
                return@post
            }
            try {
                val request = configured.device
                    .createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    .apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.JPEG_QUALITY, JPEG_QUALITY.toByte())
                    }
                    .build()
                configured.capture(request, null, handler)
            } catch (error: Exception) {
                wantFrame = false
                CaptureFiles.fail(this, CapturePaths.CAMERA, "Capture failed: ${error.message}")
            }
        }
    }

    private fun onImageAvailable() {
        val image = try {
            reader?.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (!wantFrame) return
            wantFrame = false
            val buffer: ByteBuffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            CaptureFiles.write(this, CapturePaths.CAMERA, bytes)
        } catch (error: Exception) {
            CaptureFiles.fail(this, CapturePaths.CAMERA, "Could not store the frame: ${error.message}")
        } finally {
            image.close()
        }
    }

    private fun closeCamera() {
        runCatching { session?.close() }
        session = null
        sessionReady = false
        runCatching { camera?.close() }
        camera = null
        runCatching { reader?.close() }
        reader = null
        wantFrame = false
    }

    override fun onDestroy() {
        closeCamera()
        thread.quitSafely()
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATION_ID = 0x524432
        const val MAX_DIMENSION = 1280
        const val JPEG_QUALITY = 70
    }
}
