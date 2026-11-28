package com.jeridj1.remotedroid.device.capture

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import java.io.ByteArrayOutputStream

/**
 * Holds the screen-capture grant for the rest of the boot and writes a JPEG on request.
 *
 * Android requires this to be a `mediaProjection` foreground service with an ongoing
 * notification, and it shows the screen-cast indicator while the projection lives. Both are
 * expected and untouched. The service is `START_NOT_STICKY`: if it dies, it stays dead and a
 * new consent tap is needed — no automatic restart, ever.
 */
class ScreenCaptureService : Service() {

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null

    private var width = 0
    private var height = 0
    private var density = 0

    @Volatile
    private var wantFrame = false

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("rd-screen-capture").apply { start() }
        handler = Handler(thread.looper)
        startForeground(
            NOTIFICATION_ID,
            CaptureNotification.build(
                this,
                NOTIFICATION_ID,
                "Screen capture",
                "Remote Droid is sharing this screen."
            )
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            CapturePaths.ACTION_START -> startProjection(intent)
            CapturePaths.ACTION_FRAME -> requestFrame()
            CapturePaths.ACTION_STOP -> {
                stopProjection()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------ projection

    private fun startProjection(intent: Intent) {
        if (projection != null) return

        val resultCode = intent.getIntExtra(CapturePaths.EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data: Intent? = intent.getParcelableExtra(CapturePaths.EXTRA_RESULT_DATA)
        if (resultCode != Activity.RESULT_OK || data == null) {
            CaptureFiles.fail(this, CapturePaths.SCREEN, "Screen consent was not granted.")
            stopSelf()
            return
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        val granted = try {
            manager.getMediaProjection(resultCode, data)
        } catch (error: Exception) {
            null
        }
        if (granted == null) {
            CaptureFiles.fail(this, CapturePaths.SCREEN, "Android refused the screen-capture grant.")
            stopSelf()
            return
        }

        projection = granted
        granted.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    handler.post {
                        release()
                        CaptureFiles.fail(this@ScreenCaptureService, CapturePaths.SCREEN, "Screen sharing was stopped on the phone.")
                        stopSelf()
                    }
                }
            },
            handler
        )

        val metrics = resources.displayMetrics
        width = metrics.widthPixels
        height = metrics.heightPixels
        density = metrics.densityDpi

        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader.setOnImageAvailableListener({ onImageAvailable(it) }, handler)
        reader = imageReader

        display = granted.createVirtualDisplay(
            "remote-droid-screen",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.surface,
            null,
            handler
        )
    }

    private fun requestFrame() {
        if (projection == null || reader == null) {
            CaptureFiles.fail(
                this,
                CapturePaths.SCREEN,
                "Screen capture is not armed on ellis. Send screen.start and approve the system " +
                    "consent dialog on the phone once."
            )
            stopSelf()
            return
        }
        // The reader is fed continuously by the virtual display; ask for one more image.
        wantFrame = true
        handler.post { wantFrame = true }
    }

    private fun onImageAvailable(source: ImageReader) {
        val image = try {
            source.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (!wantFrame) return
            wantFrame = false
            encode(image)
        } catch (error: Exception) {
            CaptureFiles.fail(this, CapturePaths.SCREEN, "Could not read the screen frame: ${error.message}")
        } finally {
            image.close()
        }
    }

    private fun encode(image: android.media.Image) {
        val plane = image.planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width

        val padded = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride,
            image.height,
            Bitmap.Config.ARGB_8888
        )
        padded.copyPixelsFromBuffer(plane.buffer)
        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        if (cropped !== padded) padded.recycle()

        val scaled = scaleToWidth(cropped, MAX_WIDTH)
        val output = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
        if (scaled !== cropped) scaled.recycle()
        cropped.recycle()

        CaptureFiles.write(this, CapturePaths.SCREEN, output.toByteArray())
    }

    private fun scaleToWidth(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val ratio = maxWidth.toFloat() / bitmap.width
        return Bitmap.createScaledBitmap(bitmap, maxWidth, (bitmap.height * ratio).toInt(), true)
    }

    private fun release() {
        display?.release()
        display = null
        reader?.close()
        reader = null
        projection?.let { runCatching { it.stop() } }
        projection = null
    }

    private fun stopProjection() = release()

    override fun onDestroy() {
        release()
        thread.quitSafely()
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATION_ID = 0x524431
        const val MAX_WIDTH = 540
        const val JPEG_QUALITY = 60
    }
}
