package com.selffeed.player

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 带 GL 通路的 SurfaceView。
 *
 * 关锐化时它就是一块普通 SurfaceView：不建线程、不进 GL、零开销，
 * 所以四格同屏完全不受影响。
 *
 * 开锐化时链路变成：
 *   解码器 → SurfaceTexture（一块外部纹理）→ 锐化 shader → EGL 窗口 → 屏幕
 * shader 用的是最普通的 unsharp mask：中心点减去四邻域均值，再按强度加回去。
 *
 * 这里只用 EGL14 / GLES20 / SurfaceTexture 这些十几年没变过的接口，
 * 不依赖 media3-effect 的实验性 API，免得跟着版本号漂。
 */
class GlVideoView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    /** GL 通路建好了，可以拿 videoSurface 挂给播放器 */
    var onGlReady: (() -> Unit)? = null

    /** Surface 建好/销毁的通知，true = 建好。销毁通知先于 GL 资源释放发出 */
    var onSurfaceEvent: ((Boolean) -> Unit)? = null

    /** 挂给播放器的接收面，只有 GL 就绪后才非空 */
    var videoSurface: Surface? = null
        private set

    /** 锐化强度，0 表示关 */
    @Volatile
    var strength = 0f

    @Volatile
    private var videoAspect = 0f

    @Volatile
    private var fillScreen = false

    @Volatile
    private var viewWidth = 1

    @Volatile
    private var viewHeight = 1

    @Volatile
    private var videoWidth = 0

    @Volatile
    private var videoHeight = 0

    private var renderer: GlRenderer? = null
    private var glWanted = false

    init {
        holder.addCallback(this)
        holder.setFormat(PixelFormat.OPAQUE)
    }

    /** 打开/关闭 GL 通路；关闭会立刻把线程和 EGL 全放掉 */
    fun setGlEnabled(enabled: Boolean) {
        if (glWanted == enabled) return
        glWanted = enabled
        if (enabled) {
            if (holder.surface?.isValid == true) startRenderer()
        } else {
            stopRenderer()
        }
    }

    /** 画面该铺满还是留黑，交给 GL 那边算几何 */
    fun setGeometry(aspect: Float, fill: Boolean) {
        videoAspect = aspect
        fillScreen = fill
    }

    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == videoWidth && height == videoHeight) return
        videoWidth = width
        videoHeight = height
        renderer?.refreshBufferSize()
    }

    val glActive: Boolean get() = videoSurface != null

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (glWanted) startRenderer()
        onSurfaceEvent?.invoke(true)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // 先让播放器松手，再把 EGL 和 Surface 放掉，顺序反了会出 "surface abandoned"
        onSurfaceEvent?.invoke(false)
        stopRenderer()
    }

    private fun startRenderer() {
        if (renderer != null) return
        val surface = holder.surface ?: return
        if (!surface.isValid) return
        val r = GlRenderer(surface)
        renderer = r
        r.start()
    }

    private fun stopRenderer() {
        val r = renderer ?: return
        renderer = null
        videoSurface = null
        r.shutdown()
    }

    // ---------- GL 渲染线程 ----------

    private inner class GlRenderer(private val window: Surface) : HandlerThread("gl-video") {

        private var handler: Handler? = null

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        private var program = 0
        private var texId = 0
        private var surfaceTexture: SurfaceTexture? = null
        private var sink: Surface? = null

        private var aPosition = -1
        private var aTexCoord = -1
        private var uTexMatrix = -1
        private var uTexture = -1
        private var uTexel = -1
        private var uAmount = -1

        private val texMatrix = FloatArray(16)
        private val drawTask = Runnable { drawFrame() }

        override fun onLooperPrepared() {
            handler = Handler(looper)
            val ok = setup()
            this@GlVideoView.post {
                if (ok) {
                    videoSurface = sink
                    onGlReady?.invoke()
                }
            }
        }

        fun shutdown() {
            handler?.removeCallbacksAndMessages(null)
            handler?.post { releaseAll() }
            quitSafely()
            // 别在主线程上等太久，正常情况下 20ms 内就退干净了
            runCatching { join(300) }
        }

        /** 视频分辨率后到时补一次缓冲尺寸，避免 SurfaceTexture 用默认的 720p */
        fun refreshBufferSize() {
            val w = videoWidth
            val h = videoHeight
            if (w <= 0 || h <= 0) return
            handler?.post { runCatching { surfaceTexture?.setDefaultBufferSize(w, h) } }
        }

        private fun setup(): Boolean {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false

            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false

            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, CONFIG, 0, configs, 0, 1, count, 0)) return false
            if (count[0] <= 0) return false
            val config = configs[0] ?: return false

            eglContext = EGL14.eglCreateContext(
                eglDisplay, config, EGL14.EGL_NO_CONTEXT, CONTEXT_ATTRIBS, 0
            )
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false

            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, config, window, intArrayOf(EGL14.EGL_NONE), 0
            )
            if (eglSurface == EGL14.EGL_NO_SURFACE) return false

            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false

            program = buildProgram()
            if (program == 0) return false

            aPosition = GLES20.glGetAttribLocation(program, "aPosition")
            aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
            uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
            uTexture = GLES20.glGetUniformLocation(program, "sTexture")
            uTexel = GLES20.glGetUniformLocation(program, "uTexel")
            uAmount = GLES20.glGetUniformLocation(program, "uAmount")

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            texId = textures[0]
            GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
            )
            GLES20.glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
            )

            val st = SurfaceTexture(texId)
            if (videoWidth > 0 && videoHeight > 0) st.setDefaultBufferSize(videoWidth, videoHeight)
            st.setOnFrameAvailableListener({ handler?.post(drawTask) }, handler)
            surfaceTexture = st
            sink = Surface(st)
            return true
        }

        private fun drawFrame() {
            val st = surfaceTexture ?: return
            if (program == 0) return
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return

            runCatching { st.updateTexImage() }.onFailure { return }
            st.getTransformMatrix(texMatrix)

            val vw = viewWidth.coerceAtLeast(1)
            val vh = viewHeight.coerceAtLeast(1)

            GLES20.glViewport(0, 0, vw, vh)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            // 画面在视口里怎么摆：铺满就裁纹理，完整就缩顶点，和 VideoCell 的规则一致
            var posX = 1f
            var posY = 1f
            var uvX = 1f
            var uvY = 1f
            val va = videoAspect
            if (va > 0f) {
                val viewAspect = vw.toFloat() / vh
                if (fillScreen) {
                    if (va > viewAspect) uvX = viewAspect / va else uvY = va / viewAspect
                } else {
                    if (va > viewAspect) posY = viewAspect / va else posX = va / viewAspect
                }
            }

            val u0 = 0.5f - 0.5f * uvX
            val u1 = 0.5f + 0.5f * uvX
            val v0 = 0.5f - 0.5f * uvY
            val v1 = 0.5f + 0.5f * uvY

            val vertices = floatArrayOf(
                -posX, -posY, u0, v0,
                posX, -posY, u1, v0,
                -posX, posY, u0, v1,
                posX, posY, u1, v1
            )
            val buffer = ByteBuffer.allocateDirect(vertices.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            buffer.put(vertices)
            buffer.position(0)

            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glUniform1i(uTexture, 0)
            GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
            // 一个屏幕像素对应的纹理偏移，锐化半径跟着屏幕走
            GLES20.glUniform2f(uTexel, uvX / vw, uvY / vh)
            GLES20.glUniform1f(uAmount, strength)

            buffer.position(0)
            GLES20.glEnableVertexAttribArray(aPosition)
            GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, buffer)
            buffer.position(2)
            GLES20.glEnableVertexAttribArray(aTexCoord)
            GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, buffer)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aPosition)
            GLES20.glDisableVertexAttribArray(aTexCoord)
            GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0)
            GLES20.glUseProgram(0)

            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        private fun releaseAll() {
            runCatching {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                    if (eglSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    }
                    if (eglContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext)
                    }
                    EGL14.eglTerminate(eglDisplay)
                }
            }
            eglSurface = EGL14.EGL_NO_SURFACE
            eglContext = EGL14.EGL_NO_CONTEXT
            eglDisplay = EGL14.EGL_NO_DISPLAY

            runCatching {
                surfaceTexture?.setOnFrameAvailableListener(null)
                surfaceTexture?.release()
            }
            surfaceTexture = null

            runCatching { sink?.release() }
            sink = null

            if (program != 0) {
                runCatching { GLES20.glDeleteProgram(program) }
                program = 0
            }
            if (texId != 0) {
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(texId), 0) }
                texId = 0
            }
        }

        private fun buildProgram(): Int {
            val vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
            val fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
            if (vertex == 0 || fragment == 0) return 0

            val id = GLES20.glCreateProgram()
            if (id == 0) return 0
            GLES20.glAttachShader(id, vertex)
            GLES20.glAttachShader(id, fragment)
            GLES20.glLinkProgram(id)

            val status = IntArray(1)
            GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
            GLES20.glDeleteShader(vertex)
            GLES20.glDeleteShader(fragment)
            if (status[0] == 0) {
                GLES20.glDeleteProgram(id)
                return 0
            }
            return id
        }

        private fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            if (shader == 0) return 0
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                GLES20.glDeleteShader(shader)
                return 0
            }
            return shader
        }
    }

    companion object {
        /** GL_TEXTURE_EXTERNAL_OES，GLES20 里没给常量 */
        private const val GL_TEXTURE_EXTERNAL_OES = 0x8D65

        private val CONFIG = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )

        private val CONTEXT_ATTRIBS = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )

        private const val VERTEX_SHADER = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            uniform vec2 uTexel;
            uniform float uAmount;
            void main() {
                vec3 c  = texture2D(sTexture, vTexCoord).rgb;
                vec3 n  = texture2D(sTexture, vTexCoord + vec2(0.0, -uTexel.y)).rgb;
                vec3 s  = texture2D(sTexture, vTexCoord + vec2(0.0,  uTexel.y)).rgb;
                vec3 w  = texture2D(sTexture, vTexCoord + vec2(-uTexel.x, 0.0)).rgb;
                vec3 e  = texture2D(sTexture, vTexCoord + vec2( uTexel.x, 0.0)).rgb;
                vec3 blur = (n + s + w + e) * 0.25;
                vec3 sharp = c + uAmount * (c - blur);
                gl_FragColor = vec4(clamp(sharp, 0.0, 1.0), 1.0);
            }
        """
    }
}
