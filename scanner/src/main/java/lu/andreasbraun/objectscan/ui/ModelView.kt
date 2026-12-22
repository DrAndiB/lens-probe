package lu.andreasbraun.objectscan.ui

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import lu.andreasbraun.objectscan.ModelMesh
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** Shows a model that can be turned with one finger and zoomed with two. */
@SuppressLint("ViewConstructor")
class ModelView(context: Context) : GLSurfaceView(context) {

    private val renderer = Renderer3d()
    private var lastX = 0f
    private var lastY = 0f
    private var fingers = 0
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            renderer.zoom = (renderer.zoom * d.scaleFactor).coerceIn(0.6f, 8f)
            requestRender()
            return true
        }
    })

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        contentDescription = "3D model. Drag to turn it, pinch to zoom."
    }

    fun show(mesh: ModelMesh, coloured: Boolean) {
        renderer.mesh = mesh
        renderer.coloured = coloured
        requestRender()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        // Otherwise the page scrolls away while the model is being turned
        parent?.requestDisallowInterceptTouchEvent(true)
        pinch.onTouchEvent(e)
        // Skip the jump when a finger is added or lifted
        if (e.actionMasked == MotionEvent.ACTION_MOVE && e.pointerCount == 1 && fingers == 1) {
            renderer.turn = (renderer.turn + (e.x - lastX) * 0.4f) % 360
            renderer.tilt = (renderer.tilt + (e.y - lastY) * 0.4f).coerceIn(-90f, 90f)
            requestRender()
        }
        fingers = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) 0 else e.pointerCount
        lastX = e.x
        lastY = e.y
        return true
    }
}

/** Set from the main thread, read by the drawing thread. */
private class Renderer3d : GLSurfaceView.Renderer {
    @Volatile var mesh: ModelMesh? = null
    @Volatile var coloured = true
    @Volatile var turn = 30f
    @Volatile var tilt = 28f
    @Volatile var zoom = 1f

    private var loaded: ModelMesh? = null
    private var program = 0
    private val buffers = IntArray(2)
    private var aspect = 1f

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        loaded = null
        program = GLES30.glCreateProgram().also { p ->
            for ((kind, code) in listOf(GLES30.GL_VERTEX_SHADER to VERTEX, GLES30.GL_FRAGMENT_SHADER to FRAGMENT)) {
                val s = GLES30.glCreateShader(kind)
                GLES30.glShaderSource(s, code)
                GLES30.glCompileShader(s)
                GLES30.glAttachShader(p, s)
            }
            GLES30.glLinkProgram(p)
        }
        GLES30.glGenBuffers(2, buffers, 0)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glClearColor(0.11f, 0.125f, 0.14f, 1f)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        aspect = width.toFloat() / maxOf(1, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val m = mesh ?: return
        if (m.cornerCount == 0 || m.radius <= 0f) return
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[0])
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[1])
        if (loaded !== m) {
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, m.vertices.capacity(), m.vertices, GLES30.GL_STATIC_DRAW)
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, m.corners.capacity(), m.corners, GLES30.GL_STATIC_DRAW)
            loaded = m
        }
        val view = FloatArray(16)
        val projection = FloatArray(16)
        val both = FloatArray(16)
        val distance = m.radius * 3.4f / zoom
        Matrix.setIdentityM(view, 0)
        Matrix.translateM(view, 0, 0f, 0f, -distance)
        Matrix.rotateM(view, 0, tilt - 90, 1f, 0f, 0f) // the model stands on z = 0, the screen's up is y
        Matrix.rotateM(view, 0, turn, 0f, 0f, 1f)
        Matrix.translateM(view, 0, -m.centre[0], -m.centre[1], -m.centre[2])
        // On a tall, narrow view the width decides whether everything fits
        val half = 0.36f / minOf(1f, aspect)
        val near = maxOf(m.radius * 0.02f, distance - m.radius * 1.5f)
        Matrix.frustumM(projection, 0, -half * aspect * near, half * aspect * near, -half * near, half * near, near, distance + m.radius * 1.5f)
        Matrix.multiplyMM(both, 0, projection, 0, view, 0)

        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "all"), 1, false, both, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "view"), 1, false, view, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "coloured"), if (coloured) 1f else 0f)
        for (i in 0..2) GLES30.glEnableVertexAttribArray(i)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, ModelMesh.STRIDE, 0)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, ModelMesh.STRIDE, 12)
        GLES30.glVertexAttribPointer(2, 4, GLES30.GL_UNSIGNED_BYTE, true, ModelMesh.STRIDE, 24)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, m.cornerCount, GLES30.GL_UNSIGNED_INT, 0)
    }

    private companion object {
        const val VERTEX = """#version 300 es
            layout(location = 0) in vec3 place;
            layout(location = 1) in vec3 facing;
            layout(location = 2) in vec4 colour;
            uniform mat4 all;
            uniform mat4 view;
            out vec3 n;
            out vec3 c;
            void main() {
                gl_Position = all * vec4(place, 1.0);
                n = mat3(view) * facing;
                c = colour.rgb;
            }"""
        const val FRAGMENT = """#version 300 es
            precision mediump float;
            in vec3 n;
            in vec3 c;
            uniform float coloured;
            out vec4 o;
            void main() {
                float light = 0.35 + 0.65 * abs(normalize(n).z);
                vec3 base = mix(vec3(0.80, 0.82, 0.86), c * 1.25, coloured);
                // The inside of the shell is seen through gaps: darker, so that gaps stand out
                o = vec4(base * light * (gl_FrontFacing ? 1.0 : 0.35), 1.0);
            }"""
    }
}
