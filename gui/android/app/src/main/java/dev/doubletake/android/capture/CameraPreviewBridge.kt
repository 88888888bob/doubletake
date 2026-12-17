package dev.doubletake.android.capture

import android.view.Surface

object CameraPreviewBridge {
    interface Listener {
        fun onPreviewSurfaceAvailable(surface: Surface, width: Int, height: Int)
        fun onPreviewSurfaceDestroyed()
    }

    private val lock = Any()
    private var currentSurface: Surface? = null
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var activeListener: Listener? = null

    fun setListener(listener: Listener?) {
        val surface: Surface?
        val w: Int
        val h: Int
        synchronized(lock) {
            activeListener = listener
            surface = currentSurface
            w = currentWidth
            h = currentHeight
        }
        if (listener != null && surface != null && surface.isValid && w > 0 && h > 0) {
            listener.onPreviewSurfaceAvailable(surface, w, h)
        }
    }

    fun attachSurface(surface: Surface, width: Int, height: Int) {
        val listener: Listener?
        synchronized(lock) {
            currentSurface = surface
            currentWidth = width
            currentHeight = height
            listener = activeListener
        }
        if (width > 0 && height > 0 && surface.isValid) {
            listener?.onPreviewSurfaceAvailable(surface, width, height)
        }
    }

    fun detachSurface(surface: Surface) {
        val listener: Listener?
        synchronized(lock) {
            if (currentSurface !== surface) return
            currentSurface = null
            currentWidth = 0
            currentHeight = 0
            listener = activeListener
        }
        listener?.onPreviewSurfaceDestroyed()
    }
}
