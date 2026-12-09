package dev.tasty.android.remote.files

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20

/**
 * The longest side of a texture the device's GPU takes (`GL_MAX_TEXTURE_SIZE`). A bitmap from the
 * platform decoder can be a hardware bitmap, which is a texture: one with a side longer than this
 * may not be drawn. The decode target bounds the bytes only, so a long thin image within it can
 * still be wider than this; the viewer decodes such an image again, smaller ([textureTarget]).
 */
object TextureLimit {
    /** The side, read once from a small off-screen GL context; null when it cannot be read. */
    val maxSide: Int? by lazy { query() }

    private fun query(): Int? {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return null
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null
        try {
            val attributes =
                intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE,
                    EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE,
                    EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE,
                )
            val configs = arrayOfNulls<EGLConfig>(1)
            val found = IntArray(1)
            if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, found, 0) || found[0] == 0) return null
            val config = configs[0] ?: return null
            val contextAttributes = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttributes, 0)
            if (context == EGL14.EGL_NO_CONTEXT) return null
            val surfaceAttributes = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            val surface = EGL14.eglCreatePbufferSurface(display, config, surfaceAttributes, 0)
            try {
                if (surface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, surface, surface, context)) {
                    return null
                }
                val size = IntArray(1)
                GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, size, 0)
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                return size[0].takeIf { it > 0 }
            } finally {
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
            }
        } finally {
            EGL14.eglTerminate(display)
        }
    }
}

/**
 * The target that decodes an image of [width] × [height] with no side longer than [side], or null
 * when the decode at [DecodeTarget.DRAWABLE] already has none: the most bytes whose scaled size
 * ([DecodeTarget.sizeFor]) fits.
 */
fun textureTarget(
    width: Int,
    height: Int,
    side: Int,
): DecodeTarget? {
    require(side > 0)
    val (drawnWidth, drawnHeight) = DecodeTarget.DRAWABLE.sizeFor(width, height)
    val longest = maxOf(drawnWidth, drawnHeight)
    if (longest <= side) return null
    val ratio = side.toDouble() / longest
    var pixels = maxOf(1L, (drawnWidth.toLong() * drawnHeight * ratio * ratio).toLong())
    while (true) {
        val target = DecodeTarget(pixels * DecodeTarget.BYTES_PER_PIXEL)
        val (outWidth, outHeight) = target.sizeFor(width, height)
        if (maxOf(outWidth, outHeight) <= side || pixels == 1L) return target
        pixels = maxOf(1L, pixels - maxOf(1L, pixels / 100))
    }
}
