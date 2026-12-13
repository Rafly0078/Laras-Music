// ShareGlEffects.kt

package com.mochyy.mochymusic.ui.player.share.song.export

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val Tag = "SongShare"

// every pass draws one quad over the whole frame; the texture position comes straight from the corner, bottom left at 0, 0
private const val VertexShader = """
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

// shared by both blur passes: symmetric tap pairing halves exp() calls while producing identical Gaussian weights
private const val CardShape = """
precision highp float;
uniform vec2 uSize;
uniform vec4 uRect;
uniform float uCorner;
uniform float uSigma;
varying vec2 vTexSamplingCoord;
float cardDistance(vec2 p) {
  vec2 centre = vec2(uRect.x + uRect.z, uRect.y + uRect.w) * 0.5;
  vec2 extent = vec2(uRect.z - uRect.x, uRect.w - uRect.y) * 0.5;
  vec2 q = abs(p - centre) - extent + vec2(uCorner);
  return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uCorner;
}
vec4 blurAlong(sampler2D source, vec2 p, vec2 direction) {
  float stepPx = max(uSigma * 2.5 / 16.0, 0.5);
  float invTwoSigma2 = -0.5 / (uSigma * uSigma);
  vec2 uvStep = (direction * stepPx) / uSize;
  vec2 baseUv = p / uSize;
  vec4 sum = texture2D(source, baseUv);
  float total = 1.0;
  for (int i = 1; i <= 16; i++) {
    float fi = float(i);
    float x = fi * stepPx;
    float w = exp(x * x * invTwoSigma2);
    vec2 delta = uvStep * fi;
    sum += (texture2D(source, baseUv + delta) + texture2D(source, baseUv - delta)) * w;
    total += 2.0 * w;
  }
  return sum / total;
}
"""

// first pass: blur across, on the card and a band round it that the second pass reads from
private const val AcrossShader = CardShape + """
uniform sampler2D uTexSampler;
void main() {
  vec2 p = vTexSamplingCoord * uSize;
  if (cardDistance(p) > uSigma * 3.0 + 2.0) {
    gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord);
  } else {
    gl_FragColor = blurAlong(uTexSampler, p, vec2(1.0, 0.0));
  }
}
"""

// second pass: blur down from the first, inside the card only, with a soft one pixel edge; everything else stays the sharp frame
private const val DownShader = CardShape + """
uniform sampler2D uTexSampler;
uniform sampler2D uAcross;
void main() {
  vec2 p = vTexSamplingCoord * uSize;
  vec4 sharp = texture2D(uTexSampler, vTexSamplingCoord);
  float d = cardDistance(p);
  if (d > 1.0) {
    gl_FragColor = sharp;
  } else {
    gl_FragColor = mix(sharp, blurAlong(uAcross, p, vec2(0.0, 1.0)), clamp(0.5 - d, 0.0, 1.0));
  }
}
"""

// bitmap fallback: the card's frame laid over the video; premultiplied, rows top down
private const val ForegroundShader = """
precision highp float;
uniform sampler2D uTexSampler;
uniform sampler2D uForeground;
uniform float uForegroundScaleX;
uniform float uHasForeground;
varying vec2 vTexSamplingCoord;
void main() {
  vec4 back = texture2D(uTexSampler, vTexSamplingCoord);
  vec4 front = texture2D(uForeground, vec2(vTexSamplingCoord.x * uForegroundScaleX, 1.0 - vTexSamplingCoord.y)) * uHasForeground;
  gl_FragColor = vec4(front.rgb + back.rgb * (1.0 - front.a), 1.0);
}
"""

// zero-copy GPU SurfaceTexture path (opaque Compose frame — skips sampling the unused carrier texture)
private const val ExternalOpaqueShader = """
#extension GL_OES_EGL_image_external : require
precision highp float;
uniform samplerExternalOES uForeground;
uniform mat4 uTexTransform;
varying vec2 vTexSamplingCoord;
void main() {
  vec2 fgCoord = (uTexTransform * vec4(vTexSamplingCoord, 0.0, 1.0)).xy;
  vec4 front = texture2D(uForeground, fgCoord);
  gl_FragColor = vec4(front.rgb, 1.0);
}
"""

// zero-copy GPU SurfaceTexture path (transparent premultiplied Compose card composited over a video backdrop)
private const val ExternalOverlayShader = """
#extension GL_OES_EGL_image_external : require
precision highp float;
uniform sampler2D uTexSampler;
uniform samplerExternalOES uForeground;
uniform mat4 uTexTransform;
varying vec2 vTexSamplingCoord;
void main() {
  vec4 back = texture2D(uTexSampler, vTexSamplingCoord);
  vec2 fgCoord = (uTexTransform * vec4(vTexSamplingCoord, 0.0, 1.0)).xy;
  vec4 front = texture2D(uForeground, fgCoord);
  gl_FragColor = vec4(front.rgb + back.rgb * (1.0 - front.a), 1.0);
}
"""

// where the frosted card is on the frame, in pixels from the top left, and its blur radius the way android counts it
internal class CardFrost(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val cornerPx: Float,
    val radiusPx: Float,
) {
    // android's blur radius to a gaussian's spread, the same sum the card's glass uses on screen
    val sigma: Float get() = 0.57735f * radiusPx + 0.5f
}

internal class CardFrostEffect(private val frost: CardFrost) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = CardFrostProgram(frost)

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = frost.radiusPx < 0.5f
}

// lays each frame of the card, drawn by compose for that exact moment, over the video (direct GPU SurfaceTexture on API 29+, bitmap fallback otherwise)
internal class ForegroundEffect(private val source: ExportFrames) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = ForegroundProgram(source)
}

private fun quadProgram(fragmentShader: String): GlProgram =
    try {
        GlProgram(VertexShader, fragmentShader).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

private class CardFrostProgram(private val frost: CardFrost) : BaseGlShaderProgram(false, 1) {
    private val across = quadProgram(AcrossShader)
    private val down = quadProgram(DownShader)
    private val outputFboBuf = IntArray(1)
    private val sizeUniform = FloatArray(2)
    private val rectUniform = FloatArray(4)
    private var width = 0
    private var height = 0
    private var middleTexture = -1
    private var middleFbo = -1

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        if (inputWidth != width || inputHeight != height) {
            freeMiddle()
            middleTexture = GlUtil.createTexture(inputWidth, inputHeight, false)
            middleFbo = GlUtil.createFboForTexture(middleTexture)
            width = inputWidth
            height = inputHeight
            sizeUniform[0] = width.toFloat()
            sizeUniform[1] = height.toFloat()
            // gl counts rows from the bottom, so the card's top and bottom swap round
            rectUniform[0] = frost.left
            rectUniform[1] = height - frost.bottom
            rectUniform[2] = frost.right
            rectUniform[3] = height - frost.top
        }
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            // the frame's own output, which the base class bound before calling in
            GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, outputFboBuf, 0)

            GlUtil.focusFramebufferUsingCurrentContext(middleFbo, width, height)
            across.use()
            setCard(across)
            across.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            across.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GlUtil.focusFramebufferUsingCurrentContext(outputFboBuf[0], width, height)
            down.use()
            setCard(down)
            down.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            down.setSamplerTexIdUniform("uAcross", middleTexture, 1)
            down.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    private fun setCard(program: GlProgram) {
        program.setFloatsUniform("uSize", sizeUniform)
        program.setFloatsUniform("uRect", rectUniform)
        program.setFloatUniform("uCorner", frost.cornerPx)
        program.setFloatUniform("uSigma", frost.sigma)
    }

    private fun freeMiddle() {
        if (middleFbo != -1) GlUtil.deleteFbo(middleFbo)
        if (middleTexture != -1) GlUtil.deleteTexture(middleTexture)
        middleFbo = -1
        middleTexture = -1
    }

    override fun release() {
        super.release()
        try {
            freeMiddle()
            across.delete()
            down.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }
}

private class ForegroundProgram(private val source: ExportFrames) : BaseGlShaderProgram(false, 1) {
    private var directMode = source.canRenderDirect
    private var width = 0
    private var height = 0

    // zero-copy GPU SurfaceTexture state (API 29+)
    private var externalProgram: GlProgram? = null
    private var externalTexture = -1
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var syncThread: HandlerThread? = null
    private var syncHandler: Handler? = null
    private val texTransform = GlUtil.create4x4IdentityMatrix()
    @Volatile private var pendingFrameLatch: CountDownLatch? = null

    // bitmap fallback state (API < 29 or if direct surface fails)
    private var bitmapProgram: GlProgram? = null
    private var foregroundTexture = -1
    private var uploadedWidth = 0
    private var uploadedHeight = 0

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        if (inputWidth != width || inputHeight != height) {
            width = inputWidth
            height = inputHeight
            if (surfaceTexture != null) {
                releaseDirectSurface()
            }
        }
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            if (directMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (drawDirectGpuFrame(inputTexId, presentationTimeUs)) return
                if (source.isCancelled) return
                Log.w(Tag, "Switching share video export to bitmap fallback")
                releaseDirectSurface()
                directMode = false
            }
            drawBitmapFallbackFrame(inputTexId, presentationTimeUs)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    private fun drawDirectGpuFrame(inputTexId: Int, presentationTimeUs: Long): Boolean {
        val targetSurface = ensureDirectSurface() ?: return false
        val st = surfaceTexture ?: return false
        val prog = externalProgram ?: return false

        val latch = CountDownLatch(1)
        pendingFrameLatch = latch
        val rendered = source.renderToSurface(presentationTimeUs, targetSurface)
        if (!rendered || source.isCancelled) {
            pendingFrameLatch = null
            return false
        }
        // wait briefly for BufferQueue to notify SurfaceTexture (usually already signaled before renderToSurface returns)
        val arrived = try {
            latch.await(500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } finally {
            pendingFrameLatch = null
        }
        if (!arrived || source.isCancelled) return false

        st.updateTexImage()
        st.getTransformMatrix(texTransform)

        prog.use()
        if (!source.opaque) {
            prog.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
        }
        prog.setSamplerTexIdUniform("uForeground", externalTexture, if (source.opaque) 0 else 1)
        prog.setFloatsUniform("uTexTransform", texTransform)
        prog.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        return true
    }

    private fun ensureDirectSurface(): Surface? {
        surface?.takeIf { it.isValid }?.let { return it }
        if (width <= 0 || height <= 0) return null
        return runCatching {
            if (externalProgram == null) {
                externalProgram = quadProgram(if (source.opaque) ExternalOpaqueShader else ExternalOverlayShader)
            }
            if (externalTexture == -1) {
                externalTexture = GlUtil.createExternalTexture()
            }
            val thread = HandlerThread("ShareSurfaceSync").apply { start() }
            val handler = Handler(thread.looper)
            syncThread = thread
            syncHandler = handler
            val st = SurfaceTexture(externalTexture).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener({ pendingFrameLatch?.countDown() }, handler)
            }
            surfaceTexture = st
            Surface(st).also { surface = it }
        }.onFailure {
            Log.w(Tag, "Could not create direct GPU SurfaceTexture", it)
            releaseDirectSurface()
        }.getOrNull()
    }

    private fun releaseDirectSurface() {
        pendingFrameLatch = null
        source.detachSurface()
        runCatching { surface?.release() }
        surface = null
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        syncHandler = null
        runCatching { syncThread?.quitSafely() }
        syncThread = null
        if (externalTexture != -1) {
            runCatching { GlUtil.deleteTexture(externalTexture) }
            externalTexture = -1
        }
    }

    private fun drawBitmapFallbackFrame(inputTexId: Int, presentationTimeUs: Long) {
        val frame = source.frameAt(presentationTimeUs)
        val prog = bitmapProgram ?: quadProgram(ForegroundShader).also { bitmapProgram = it }
        if (foregroundTexture == -1) foregroundTexture = GlUtil.generateTexture()
        prog.use()
        prog.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
        if (frame != null) {
            uploadBitmapTexture(foregroundTexture, frame.bitmap)
            prog.setFloatUniform("uForegroundScaleX", frame.width.toFloat() / frame.bitmap.width)
            prog.setFloatUniform("uHasForeground", 1f)
        } else {
            prog.setFloatUniform("uForegroundScaleX", 1f)
            prog.setFloatUniform("uHasForeground", 0f)
        }
        prog.setSamplerTexIdUniform("uForeground", foregroundTexture, 1)
        prog.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    // reuses GPU texture storage with texSubImage2D when bitmap dimensions stay constant
    private fun uploadBitmapTexture(texId: Int, bitmap: android.graphics.Bitmap) {
        if (bitmap.width == uploadedWidth && bitmap.height == uploadedHeight) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            GlUtil.checkGlError()
        } else {
            GlUtil.setTexture(texId, bitmap)
            uploadedWidth = bitmap.width
            uploadedHeight = bitmap.height
        }
    }

    override fun release() {
        super.release()
        try {
            releaseDirectSurface()
            externalProgram?.delete()
            externalProgram = null
            if (foregroundTexture != -1) {
                GlUtil.deleteTexture(foregroundTexture)
                foregroundTexture = -1
            }
            bitmapProgram?.delete()
            bitmapProgram = null
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }
}
