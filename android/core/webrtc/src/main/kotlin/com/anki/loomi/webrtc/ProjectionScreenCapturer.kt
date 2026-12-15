package com.anki.loomi.webrtc

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer

/**
 * 使用外部已获取的单一 MediaProjection 进行屏幕采集（兼容 Android 14+ 禁止重复 getMediaProjection 的限制）。
 */
internal class ProjectionScreenCapturer(
    private val projection: MediaProjection,
    private val onProjectionStopped: () -> Unit,
) : VideoCapturer {
    private var textureHelper: SurfaceTextureHelper? = null
    private var observer: CapturerObserver? = null
    private var surface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var disposed = false
    private var width = 720
    private var height = 1280
    private var dpi = 320

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            onProjectionStopped()
        }
    }

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper?,
        applicationContext: Context?,
        capturerObserver: CapturerObserver?,
    ) {
        textureHelper = surfaceTextureHelper
        observer = capturerObserver
        dpi = applicationContext?.resources?.displayMetrics?.densityDpi ?: 320
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        if (disposed) return
        this.width = width.coerceIn(360, 1080)
        this.height = height.coerceIn(640, 1920)
        val helper = textureHelper ?: return
        val obs = observer ?: return
        helper.setTextureSize(this.width, this.height)
        val s = Surface(helper.surfaceTexture)
        surface = s
        projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        virtualDisplay = projection.createVirtualDisplay(
            "LoomiScreenShare",
            this.width,
            this.height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            s,
            null,
            null,
        )
        obs.onCapturerStarted(true)
        helper.startListening { frame -> obs.onFrameCaptured(frame) }
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        this.width = width.coerceIn(360, 1080)
        this.height = height.coerceIn(640, 1920)
        textureHelper?.setTextureSize(this.width, this.height)
        virtualDisplay?.resize(this.width, this.height, dpi)
    }

    override fun stopCapture() {
        textureHelper?.stopListening()
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { surface?.release() }
        surface = null
        runCatching { projection.unregisterCallback(callback) }
        observer?.onCapturerStopped()
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        stopCapture()
    }

    override fun isScreencast(): Boolean = true
}
