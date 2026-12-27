package dev.vocallab

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES20.*
import android.opengl.GLUtils
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Upload the shared Canvas chart to a texture and submit it to the AVC input surface.
 * EGL timestamps come from audio sample position, never the speed of this device.
 */
internal class PracticeVideoSurface : Closeable {
    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private val texture = IntArray(1)
    private var program = 0
    private val vertices = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply {
            put(floatArrayOf(-1f,-1f,0f,1f, 1f,-1f,1f,1f, -1f,1f,0f,0f, 1f,1f,1f,0f))
            position(0)
        }

    fun open(surface: Surface, image: Bitmap) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display,null,0,null,0)) {
            "无法初始化视频画布"
        }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE,8, EGL14.EGL_GREEN_SIZE,8, EGL14.EGL_BLUE_SIZE,8,
            EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,
            0x3142,1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display,attrs,0,configs,0,1,count,0) && count[0] > 0) {
            "未找到可录制的视频画布"
        }
        val config = checkNotNull(configs[0])
        context = EGL14.eglCreateContext(display,config,EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
        check(context != EGL14.EGL_NO_CONTEXT)
        window = EGL14.eglCreateWindowSurface(display,config,surface,intArrayOf(EGL14.EGL_NONE),0)
        check(window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display,window,window,context))
        glViewport(0,0,image.width,image.height)
        program = glCreateProgram()
        attach(GL_VERTEX_SHADER, """
            attribute vec2 coord;
            attribute vec2 uv;
            varying vec2 textureCoord;
            void main() { gl_Position = vec4(coord, 0., 1.); textureCoord = uv; }
        """.trimIndent())
        attach(GL_FRAGMENT_SHADER, """
            precision mediump float;
            varying vec2 textureCoord;
            uniform sampler2D image;
            void main() { gl_FragColor = texture2D(image, textureCoord); }
        """.trimIndent())
        glLinkProgram(program)
        glGetProgramiv(program,GL_LINK_STATUS,count,0)
        check(count[0] == GL_TRUE) { glGetProgramInfoLog(program) }
        glUseProgram(program)
        for ((index,name) in listOf("coord","uv").withIndex()) {
            val attrib = glGetAttribLocation(program,name)
            vertices.position(index*2)
            glVertexAttribPointer(attrib,2,GL_FLOAT,false,16,vertices)
            glEnableVertexAttribArray(attrib)
        }
        glActiveTexture(GL_TEXTURE0)
        glGenTextures(1,texture,0)
        glBindTexture(GL_TEXTURE_2D,texture[0])
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE)
        glUniform1i(glGetUniformLocation(program,"image"),0)
        GLUtils.texImage2D(GL_TEXTURE_2D,0,image,0)
        check(glGetError() == GL_NO_ERROR) { "视频画布初始化失败" }
    }

    private fun attach(kind: Int, source: String) {
        val shader = glCreateShader(kind)
        try {
            glShaderSource(shader,source)
            glCompileShader(shader)
            val ok = IntArray(1)
            glGetShaderiv(shader,GL_COMPILE_STATUS,ok,0)
            check(ok[0] == GL_TRUE) { glGetShaderInfoLog(shader) }
            glAttachShader(program,shader)
        } finally {
            glDeleteShader(shader)
        }
    }

    fun submit(image: Bitmap, nanos: Long) {
        GLUtils.texSubImage2D(GL_TEXTURE_2D,0,0,0,image)
        glDrawArrays(GL_TRIANGLE_STRIP,0,4)
        check(glGetError() == GL_NO_ERROR &&
            EGLExt.eglPresentationTimeANDROID(display,window,nanos) &&
            EGL14.eglSwapBuffers(display,window)) { "视频帧提交失败" }
    }

    override fun close() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        if (context != EGL14.EGL_NO_CONTEXT && EGL14.eglGetCurrentContext() == context) {
            if (program != 0) glDeleteProgram(program)
            glDeleteTextures(1,texture,0)
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
        }
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display,window)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display,context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
    }
}
