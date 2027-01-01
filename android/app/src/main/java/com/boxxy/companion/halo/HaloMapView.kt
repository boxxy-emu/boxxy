package com.boxxy.companion.halo

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import com.boxxy.NativeInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * What the map draws, built off the GL thread by [HaloCompanion] and handed
 * over whole: the loaded section's vertices, and index lists for the edges and faces
 * of the rooms revealed so far.
 */
internal class HaloMapScene(
    val map: String?,
    val section: HaloSection,
    /** The explored rooms of the level's other sections: their vertices follow the section's. */
    val around: HaloElsewhere?,
    /** Of those, what to draw. */
    val beyond: HaloElsewhere.Lists?,
    val lines: IntArray,
    val walls: IntArray,
    val floors: IntArray,
    /** Every face drawn: depth only, so lines behind a wall stay hidden. */
    val depth: IntArray,
)

/**
 * The Halo map: a cutaway wireframe hologram of the loaded section, cyan on
 * near-black, rooms appearing as the player enters them (the Mac viewer's
 * Explore mode, tools/halo-map/viewer).  Drag to turn, pinch to zoom; the
 * camera follows the player.  Draws only when something changed.
 */
@SuppressLint("ViewConstructor")
class HaloMapView(context: Context, private val model: HaloMapModel) : GLSurfaceView(context) {
    private val renderer = MapRenderer()
    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            model.distance = (model.distance / d.scaleFactor).coerceIn(6f, 600f)
            requestRender(); return true
        }
    })
    private var lastX = 0f; private var lastY = 0f; private var dragging = false
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onLongPress(e: MotionEvent) {
            if (!scale.isInProgress && dragging) { dragging = false; model.onLongPress?.invoke() }
        }
    })

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        model.onChange = { requestRender() }
    }

    override fun onDetachedFromWindow() {
        if (model.onChange != null) model.onChange = null
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        scale.onTouchEvent(e)
        gestures.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y; dragging = true }
            MotionEvent.ACTION_POINTER_DOWN -> dragging = false
            MotionEvent.ACTION_MOVE -> if (dragging && e.pointerCount == 1 && !scale.isInProgress) {
                model.yaw -= (e.x - lastX) * 0.3f
                model.pitch = (model.pitch + (e.y - lastY) * 0.2f).coerceIn(15f, 89f)
                lastX = e.x; lastY = e.y; requestRender()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    private inner class MapRenderer : Renderer {
        private var prog = 0; private var uMvp = 0; private var uPlace = 0; private var uColor = 0; private var uCut = 0; private var uEdge = 0
        private var uFollow = 0; private var uGrid = 0; private var uBlend = 0; private var uLevel = 0
        private var uAbove = 0; private var uLow = 0; private var uRim = 0
        /* The ground the cut follows: the one shown and the one before it, blended when it changes. */
        private val groundTex = IntArray(2); private var shownGround: HaloGround? = null
        private var groundAt = 0L; private var hasOldGround = false
        private var vbo = 0; private var uploaded: HaloSection? = null; private var uploadedAround: HaloElsewhere? = null; private var uploadedMap: String? = null
        private val ibo = IntArray(7); private val count = IntArray(7)
        private var shownScene: HaloMapScene? = null
        private var markerVbo = 0
        private var trailVbo = 0
        private var uploadedTrail: FloatArray? = null
        private val proj = FloatArray(16); private val view = FloatArray(16); private val mvp = FloatArray(16)
        private val tmp = FloatArray(16); private val model4 = FloatArray(16)
        private var aspect = 1f
        private val target = FloatArray(3)
        private var hasTarget = false
        private val glide = HaloGlide()
        /** 0 on foot to 1 in flight, gliding. */
        private var flight = 0f

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            prog = program(
                // aA: a per-point opacity (the trail's fade); 1 unless an array is bound.
                "#version 300 es\nuniform mat4 uMvp, uPlace; layout(location=0) in vec3 aPos;\n" +
                "layout(location=1) in float aA; out float vZ; out float vA; out vec2 vXY;\n" +
                // uPlace: where a moving part is; the identity for everything else.
                "void main() { vec4 p = uPlace * vec4(aPos, 1.0); vZ = p.z; vXY = p.xy; vA = aA; gl_Position = uMvp * p; }",
                // The cutaway: nothing more than a storey above the floor there, or a few in the open
                // (the ground grid, [HaloGround]: height and rise; uFollow 0: above the height uCut), so walls
                // never stand between the camera and the floor; where a wall is sliced, a bright
                // line (uEdge), which reads as a floor plan; levels well below, dimmer.
                "#version 300 es\nprecision highp float; uniform vec4 uColor; uniform float uCut, uEdge, uFollow, uBlend, uLevel, uAbove; uniform vec2 uLow; uniform vec3 uRim;\n" +
                "uniform highp sampler2D uGround, uOldGround; uniform vec3 uGrid;\n" +
                "in float vZ; in float vA; in vec2 vXY; out vec4 o;\n" +
                "vec2 ground(highp sampler2D s) {\n" +       // by hand: float textures don't filter
                "  ivec2 top = textureSize(s, 0) - 1;\n" +
                "  vec2 p = clamp((vXY - uGrid.xy) / uGrid.z, vec2(0.0), vec2(top)); ivec2 i = ivec2(p); vec2 f = p - vec2(i);\n" +
                "  vec2 a = texelFetch(s, i, 0).rg, b = texelFetch(s, min(i + ivec2(1, 0), top), 0).rg;\n" +
                "  vec2 c = texelFetch(s, min(i + ivec2(0, 1), top), 0).rg, d = texelFetch(s, min(i + 1, top), 0).rg;\n" +
                "  return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);\n" +
                "}\n" +
                "void main() {\n" +
                "  float cut = uCut, low = uCut;\n" +
                "  if (uFollow > 0.0) {\n" +
                "    vec2 g = ground(uGround);\n" +
                "    if (uBlend < 1.0) g = mix(ground(uOldGround), g, uBlend);\n" +
                "    cut = max(cut, g.x + g.y); low = max(low, g.x + $CUT_ABOVE);\n" +
                "  }\n" +
                "  if (uAbove > 0.0) {\n" +                      // only what the cut took away, fading out upwards
                "    if (vZ <= cut || vZ > cut + uAbove) discard;\n" +
                "    o = vec4(uColor.rgb, uColor.a * (1.0 - (vZ - cut) / uAbove)); return;\n" +
                "  }\n" +
                "  if (vZ > cut) discard;\n" +
                "  low = min(low, uLevel);\n" +              // under a higher storey is not "far below"
                "  float a = uColor.a * mix(0.3, 1.0, smoothstep(low - uLow.y, low - uLow.x, vZ));\n" +
                "  vec3 c = uColor.rgb;\n" +
                "  if (uEdge > 0.0 && cut - vZ < fwidth(vZ) * 1.6) { c = uRim; a = uEdge; }\n" +
                "  o = vec4(c, a * vA);\n" +
                "}")
            uMvp = glGetUniformLocation(prog, "uMvp"); uPlace = glGetUniformLocation(prog, "uPlace"); uRim = glGetUniformLocation(prog, "uRim"); uColor = glGetUniformLocation(prog, "uColor")
            uCut = glGetUniformLocation(prog, "uCut"); uEdge = glGetUniformLocation(prog, "uEdge")
            uFollow = glGetUniformLocation(prog, "uFollow"); uBlend = glGetUniformLocation(prog, "uBlend")
            uGrid = glGetUniformLocation(prog, "uGrid"); uLevel = glGetUniformLocation(prog, "uLevel")
            uAbove = glGetUniformLocation(prog, "uAbove"); uLow = glGetUniformLocation(prog, "uLow")
            glUseProgram(prog)
            glUniform1i(glGetUniformLocation(prog, "uGround"), 0)
            glUniform1i(glGetUniformLocation(prog, "uOldGround"), 1)
            Matrix.setIdentityM(model4, 0); glUniformMatrix4fv(uPlace, 1, false, model4, 0)
            shapes.clear()                              // they went with the last context
            glGenTextures(2, groundTex, 0)
            for (tex in groundTex) {
                glBindTexture(GL_TEXTURE_2D, tex)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                glTexImage2D(GL_TEXTURE_2D, 0, GL_R32F, 1, 1, 0, GL_RED, GL_FLOAT, floats(FloatArray(1)))
            }
            shownGround = null; hasOldGround = false
            val ids = IntArray(10); glGenBuffers(10, ids, 0)
            vbo = ids[0]; for (i in 0..6) ibo[i] = ids[1 + i]; markerVbo = ids[8]; trailVbo = ids[9]
            uploadedTrail = null
            // The player: an arrow (4 points, 2 triangles) and a ring, in units of the marker size.
            val m = ArrayList<Float>()
            fun p(x: Float, y: Float) { m += x; m += y; m += 0f }
            p(0.9f, 0f); p(-0.5f, 0.55f); p(-0.2f, 0f); p(0.9f, 0f); p(-0.2f, 0f); p(-0.5f, -0.55f)
            for (i in 0..40) { val a = i / 40f * 6.2832f; p(cos(a) * 1.1f, sin(a) * 1.1f) }
            // Others (fans, from 47): a disc for units, a diamond for vehicles, a square for pickups.
            p(0f, 0f); for (i in 0..16) { val a = i / 16f * 6.2832f; p(cos(a), sin(a)) }
            p(0f, 0f); p(1.2f, 0f); p(0f, 1.2f); p(-1.2f, 0f); p(0f, -1.2f); p(1.2f, 0f)
            p(0f, 0f); p(0.8f, 0.8f); p(-0.8f, 0.8f); p(-0.8f, -0.8f); p(0.8f, -0.8f); p(0.8f, 0.8f)
            // From 77: a line straight up, 1 high.
            p(0f, 0f); m += 0f; m += 0f; m += 1f
            // From 79: two chevrons pointing along x, for the ways out; 24 points.
            for (x in floatArrayOf(-0.55f, 0.25f)) for (side in floatArrayOf(1f, -1f)) {
                p(x, 0.8f * side); p(x + 0.3f, 0.8f * side); p(x + 0.9f, 0f)
                p(x, 0.8f * side); p(x + 0.9f, 0f); p(x + 0.6f, 0f)
            }
            // From 103: a broad ring (a strip), for a way out with no direction; 50 points.
            for (i in 0..24) { val a = i / 24f * 6.2832f; p(cos(a) * 0.9f, sin(a) * 0.9f); p(cos(a) * 0.6f, sin(a) * 0.6f) }
            glBindBuffer(GL_ARRAY_BUFFER, markerVbo)
            glBufferData(GL_ARRAY_BUFFER, m.size * 4, floats(m.toFloatArray()), GL_STATIC_DRAW)
            uploaded = null; uploadedAround = null; uploadedMap = null; shownScene = null
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            glViewport(0, 0, w, h); aspect = w.toFloat() / max(1, h)
        }

        override fun onDrawFrame(gl: GL10?) {
            val ink = model.colours
            glClearColor(ink.back[0], ink.back[1], ink.back[2], 1f)
            glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
            val scene = model.scene ?: return
            if (uploaded !== scene.section || uploadedAround !== scene.around) {
                val own = scene.section.verts.size * 4; val more = scene.around?.verts
                glBindBuffer(GL_ARRAY_BUFFER, vbo)
                glBufferData(GL_ARRAY_BUFFER, own + (more?.size ?: 0) * 4, null, GL_STATIC_DRAW)
                glBufferSubData(GL_ARRAY_BUFFER, 0, own, floats(scene.section.verts))
                if (more != null && more.isNotEmpty()) glBufferSubData(GL_ARRAY_BUFFER, own, more.size * 4, floats(more))
                // Into the next section of a level the player just walks on, and so does the view.
                if (uploadedMap != scene.map) { hasTarget = false; glide.reset() }
                uploaded = scene.section; uploadedAround = scene.around; uploadedMap = scene.map
                for (s in shapes.values) glDeleteBuffers(2, s.ids, 0)
                shapes.clear(); lastPlaces.clear()
            }
            if (shownScene !== scene) {
                val b = scene.beyond; val none = IntArray(0)
                val lists = arrayOf(scene.depth, scene.walls, scene.floors, scene.lines, b?.walls ?: none, b?.floors ?: none, b?.lines ?: none)
                for (i in 0..6) {
                    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibo[i])
                    glBufferData(GL_ELEMENT_ARRAY_BUFFER, max(4, lists[i].size * 4), ints(lists[i]), GL_DYNAMIC_DRAW)
                    count[i] = lists[i].size
                }
                shownScene = scene
            }

            // Camera: glide towards the player, orbit at the player's chosen angle and distance.
            val pos = if (glide.step(model)) glide.pos else null
            var moving = pos != null && glide.moving
            // The same glide at any frame rate.
            fun ease(rate: Float) = 1 - exp(-rate * glide.dt)
            val ground = model.ground
            if (pos != null) {
                // At the height of the floor, not the feet, so jumping does not bob the view.
                val at = floatArrayOf(pos[0], pos[1],
                    ground?.view(pos) ?: pos[2])
                if (!hasTarget) { at.copyInto(target); hasTarget = true }
                for (k in 0..2) {
                    val d = at[k] - target[k]
                    if (abs(d) > 0.01f) { target[k] += d * ease(12f); moving = true } else target[k] = at[k]
                }
            }
            val to = if (model.flying) 1f else 0f
            if (abs(to - flight) > 0.005f) { flight += (to - flight) * ease(5f); moving = true } else flight = to
            val dist = model.distance * (1f + FLIGHT_ZOOM * flight)
            val yaw = Math.toRadians(model.yaw.toDouble())
            val pitch = Math.toRadians((model.pitch + FLIGHT_TILT * flight).coerceAtMost(89f).toDouble())
            val ex = target[0] + (dist * cos(pitch) * cos(yaw)).toFloat()
            val ey = target[1] + (dist * cos(pitch) * sin(yaw)).toFloat()
            val ez = target[2] + (dist * sin(pitch)).toFloat()
            Matrix.perspectiveM(proj, 0, 45f, aspect, max(0.05f, dist / 200f), dist * 20f + 400f)
            Matrix.setLookAtM(view, 0, ex, ey, ez, target[0], target[1], target[2], 0f, 0f, 1f)
            Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)

            glUseProgram(prog)
            glDisableVertexAttribArray(1); glVertexAttrib1f(1, 1f)
            glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
            val follow = if (ground != null) 1f else 0f
            if (ground != null && setGround(ground)) moving = true
            glUniform1f(uFollow, follow)
            glUniform1f(uLevel, if (ground != null && hasTarget) ground.at(target[0], target[1]) + CUT_ABOVE else 1e9f)
            val cut = if (ground != null) -1e9f else if (hasTarget) target[2] + CUT_ABOVE else 1e9f
            glUniform1f(uCut, cut)
            glUniform1f(uEdge, 0f)
            glUniform1f(uAbove, 0f)
            glUniform3f(uRim, ink.line[0], ink.line[1], ink.line[2])
            if (model.flying) glUniform2f(uLow, FLIGHT_FULL, FLIGHT_FADE) else glUniform2f(uLow, LOW_FULL, LOW_FADE)
            glEnableVertexAttribArray(0)
            if (placeMovers()) moving = true
            /* The section's list [i], and the same of what moves in it, each
             * part cut a storey above its own floor. */
            fun drawAll(i: Int, mode: Int) {
                glBindBuffer(GL_ARRAY_BUFFER, vbo)
                glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0)
                drawElems(i, mode)
                if (placed.isEmpty()) return
                glUniform1f(uFollow, 0f)
                for ((s, at) in placed) {
                    if (hasTarget && !model.flying && at[14] + s.floor * at[10] > target[2] + STOREY) continue
                    glUniform1f(uCut, at[14] + s.floor * at[10] + CUT_ABOVE)
                    glUniformMatrix4fv(uPlace, 1, false, at, 0)
                    glBindBuffer(GL_ARRAY_BUFFER, s.ids[0]); glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0)
                    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, s.ids[1])
                    // Its walls and floors, one after the other, are also its depth.
                    val from = when (i) { 0, 1 -> 0; 2 -> s.walls; else -> s.walls + s.floors }
                    val n = when (i) { 0 -> s.walls + s.floors; 1 -> s.walls; 2 -> s.floors; else -> s.lines }
                    glDrawElements(mode, n, GL_UNSIGNED_INT, from * 4)
                }
                Matrix.setIdentityM(model4, 0); glUniformMatrix4fv(uPlace, 1, false, model4, 0)
                glUniform1f(uFollow, follow); glUniform1f(uCut, cut)
            }
            fun drawBeyond(i: Int, mode: Int) {
                glBindBuffer(GL_ARRAY_BUFFER, vbo); glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0)
                drawElems(i, mode)
            }
            glEnable(GL_DEPTH_TEST); glDepthFunc(GL_LEQUAL)

            // 1. Depth only, pushed back, so the lines on a face pass and the ones behind it don't.
            glColorMask(false, false, false, false); glDepthMask(true)
            glEnable(GL_POLYGON_OFFSET_FILL); glPolygonOffset(2f, 2f)
            drawAll(0, GL_TRIANGLES)
            glColorMask(true, true, true, true); glDepthMask(false)
            // 2. Faint fills: walls, then floors a little stronger.
            glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
            glPolygonOffset(1f, 1f)
            glUniform1f(uEdge, 0.9f)
            glUniform4f(uColor, ink.fill[0], ink.fill[1], ink.fill[2], 0.16f); drawAll(1, GL_TRIANGLES)
            glUniform1f(uEdge, 0.9f * BEYOND); glUniform4f(uColor, ink.fill[0], ink.fill[1], ink.fill[2], 0.16f * BEYOND); drawBeyond(4, GL_TRIANGLES)
            glUniform1f(uEdge, 0f)
            glUniform4f(uColor, ink.fill[0], ink.fill[1], ink.fill[2], 0.28f); drawAll(2, GL_TRIANGLES)
            glUniform4f(uColor, ink.fill[0], ink.fill[1], ink.fill[2], 0.28f * BEYOND); drawBeyond(5, GL_TRIANGLES)
            glDisable(GL_POLYGON_OFFSET_FILL)
            // 3. The edges.
            glUniform4f(uColor, ink.line[0], ink.line[1], ink.line[2], 0.85f); drawAll(3, GL_LINES)
            glUniform4f(uColor, ink.line[0], ink.line[1], ink.line[2], 0.85f * BEYOND); drawBeyond(6, GL_LINES)
            // In flight, also a ghost of what is overhead: a bridge to fly under.
            if (model.flying) {
                glDisable(GL_DEPTH_TEST)
                glUniform1f(uAbove, OVERHEAD)
                glBindBuffer(GL_ARRAY_BUFFER, vbo); glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0)
                glUniform4f(uColor, ink.line[0], ink.line[1], ink.line[2], 0.35f); drawElems(3, GL_LINES)
                glUniform1f(uAbove, 0f)
                glEnable(GL_DEPTH_TEST)
            }

            // 4. The trail behind the player: on the floor, fading towards its
            // far end; the cutaway applies (world heights), so it hides above
            // the cut and dims far below like everything else.
            val trail = model.trail
            if (trail != null && trail.size >= 8) {
                glDisable(GL_DEPTH_TEST)
                glUniform1f(uEdge, 0f)
                // In flight the trail is far above the ground: it shows up to the player's height.
                glUniform1f(uCut, if (hasTarget && !model.flying) target[2] + CUT_ABOVE else 1e9f)
                if (model.flying) glUniform2f(uLow, 2e9f, 3e9f)
                glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
                glBindBuffer(GL_ARRAY_BUFFER, trailVbo)
                if (trail !== uploadedTrail) {
                    glBufferData(GL_ARRAY_BUFFER, trail.size * 4, floats(trail), GL_DYNAMIC_DRAW)
                    uploadedTrail = trail
                }
                glVertexAttribPointer(0, 3, GL_FLOAT, false, 16, 0)
                glEnableVertexAttribArray(1)
                glVertexAttribPointer(1, 1, GL_FLOAT, false, 16, 12)
                glLineWidth(4f)
                glUniform4f(uColor, 0.85f, 0.95f, 1f, 0.9f)
                glDrawArrays(GL_LINE_STRIP, 0, trail.size / 4)
                glLineWidth(1f)
                glDisableVertexAttribArray(1); glVertexAttrib1f(1, 1f)
            }

            // 5. Units, vehicles and pickups: under the player's marker, on the
            // storey the map shows there and below (dimmer far below).  From
            // here on, nothing is cut by the ground: markers are flat shapes.
            glUniform1f(uFollow, 0f); glUniform1f(uLevel, 1e9f)
            for (e in model.exits) drawExit(e, dist, pos, ground)
            val others = model.markers
            if (pos != null && others.isNotEmpty()) {
                glDisable(GL_DEPTH_TEST)
                glUniform1f(uCut, 1f); glUniform1f(uEdge, 0f)
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
                glBindBuffer(GL_ARRAY_BUFFER, markerVbo)
                glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0)
                val base = max(0.45f, dist / 40f)
                for (m in others) {
                    /* Up to a storey above: a unit is a point, not a wall in
                     * the way, and some hover (the Monitor). */
                    val floor = ground?.at(m.x, m.y) ?: pos[2]
                    if (m.z > max(floor, pos[2]) + STOREY) continue
                    val low = if (!model.flying && m.z < min(floor, pos[2]) - LOW_FULL) 0.4f else 1f
                    val (first, count, scale) = when (m.kind) {
                        HaloMarkerKind.VEHICLE -> Triple(65, 6, 0.55f)
                        HaloMarkerKind.WEAPON, HaloMarkerKind.HEALTH -> Triple(71, 6, 0.3f)
                        else -> Triple(47, 18, 0.45f)
                    }
                    /* Friend and foe in the motion tracker's own colours (yellow,
                     * red); vehicles white, health packs light blue, so nothing
                     * else is mistaken for either. */
                    when (m.kind) {
                        HaloMarkerKind.ENEMY -> glUniform4f(uColor, 1f, 0.27f, 0.22f, low)
                        HaloMarkerKind.ALLY -> glUniform4f(uColor, 1f, 0.86f, 0.2f, low)
                        HaloMarkerKind.NEUTRAL -> glUniform4f(uColor, 0.8f, 0.8f, 0.8f, low)
                        HaloMarkerKind.VEHICLE -> glUniform4f(uColor, 1f, 1f, 1f, low)
                        HaloMarkerKind.WEAPON -> glUniform4f(uColor, 0.75f, 0.82f, 0.95f, 0.75f * low)
                        HaloMarkerKind.HEALTH -> glUniform4f(uColor, 0.45f, 0.75f, 1f, low)
                    }
                    Matrix.setIdentityM(model4, 0)
                    Matrix.translateM(model4, 0, m.x, m.y, m.z + 0.05f)
                    Matrix.scaleM(model4, 0, base * scale, base * scale, base * scale)
                    Matrix.multiplyMM(tmp, 0, mvp, 0, model4, 0)
                    glUniformMatrix4fv(uMvp, 1, false, tmp, 0)
                    glDrawArrays(GL_TRIANGLE_FAN, first, count)
                }
            }

            // 6. The player, over everything.
            if (pos != null) {
                glDisable(GL_DEPTH_TEST)
                /* The marker's own coordinates are flat at z = 0: a cut just
                 * above that neither cuts it nor dims it.  (A huge cut, as
                 * before, put it "far below" and drew it at 30%.) */
                glUniform1f(uCut, 1f)
                glUniform1f(uEdge, 0f)
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
                val size = max(0.45f, dist / 40f)
                glBindBuffer(GL_ARRAY_BUFFER, markerVbo)
                glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0)
                // In flight: a line down to what is straight below, with a dot there.
                val under = model.under
                if (model.flying && under != null && pos[2] - under > 1f) {
                    glUniform4f(uColor, 0.85f, 0.95f, 1f, 0.55f)
                    for (dot in 0..1) {
                        Matrix.setIdentityM(model4, 0)
                        Matrix.translateM(model4, 0, pos[0], pos[1], under + 0.05f)
                        if (dot == 1) Matrix.scaleM(model4, 0, size * 0.35f, size * 0.35f, 1f)
                        else Matrix.scaleM(model4, 0, 1f, 1f, pos[2] - under)
                        Matrix.multiplyMM(tmp, 0, mvp, 0, model4, 0)
                        glUniformMatrix4fv(uMvp, 1, false, tmp, 0)
                        if (dot == 1) glDrawArrays(GL_TRIANGLE_FAN, 47, 18) else glDrawArrays(GL_LINES, 77, 2)
                    }
                }
                Matrix.setIdentityM(model4, 0)
                Matrix.translateM(model4, 0, pos[0], pos[1], pos[2] + 0.05f)
                Matrix.rotateM(model4, 0, glide.heading, 0f, 0f, 1f)
                Matrix.scaleM(model4, 0, size, size, size)
                Matrix.multiplyMM(tmp, 0, mvp, 0, model4, 0)
                glUniformMatrix4fv(uMvp, 1, false, tmp, 0)
                glBindBuffer(GL_ARRAY_BUFFER, markerVbo)
                glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0)
                glUniform4f(uColor, 1f, 1f, 1f, 1f); glDrawArrays(GL_TRIANGLES, 0, 6)
                glUniform4f(uColor, 1f, 1f, 1f, 0.9f); glDrawArrays(GL_LINE_STRIP, 6, 41)
            }
            // 7. Waypoints, always in sight.
            for (w in model.waypoints) drawWaypoint(w)
            glDisable(GL_BLEND); glDepthMask(true)
            if (moving) requestRender()
        }

        /** A shape's buffers -- vertices; walls, floors and lines, one after the other -- and how long each list is. */
        private inner class Uploaded(s: HaloShape) {
            val ids = IntArray(2).also { glGenBuffers(2, it, 0) }
            val walls = s.walls.size; val floors = s.floors.size; val lines = s.lines.size; val floor = s.floor
            init {
                glBindBuffer(GL_ARRAY_BUFFER, ids[0])
                glBufferData(GL_ARRAY_BUFFER, s.verts.size * 4, floats(s.verts), GL_STATIC_DRAW)
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ids[1])
                val all = s.walls + s.floors + s.lines
                glBufferData(GL_ELEMENT_ARRAY_BUFFER, all.size * 4, ints(all), GL_STATIC_DRAW)
            }
        }
        private val shapes = HashMap<HaloShape, Uploaded>()
        /** What moves, and its matrix, for this frame. */
        private val placed = ArrayList<Pair<Uploaded, FloatArray>>()
        private val lastPlaces = HashMap<Long, FloatArray>()
        private val placeBuf = ByteBuffer.allocateDirect(HaloMover.PLACE).order(ByteOrder.LITTLE_ENDIAN)

        /** Fills [placed], from the game as it is now ([HaloGlide] has why); true while any of it moves. */
        private fun placeMovers(): Boolean {
            placed.clear()
            var moving = false
            for (m in model.movers) {
                val now = if (NativeInterface.readGuestRam(m.at, placeBuf, HaloMover.PLACE)) HaloMover.place(placeBuf) else null
                // Gone since: only a place near the one checked will do.
                val f = now?.takeIf { p -> (10..12).all { abs(p[it] - m.place[it]) < 5f } } ?: m.place
                if (lastPlaces.put(m.at, f)?.contentEquals(f) == false) moving = true
                val at = FloatArray(16)
                for (k in 0..2) for (j in 0..2) at[4 * k + j] = f[0] * f[1 + 3 * k + j]
                for (j in 0..2) at[12 + j] = f[10 + j]
                at[15] = 1f
                placed += shapes.getOrPut(m.shape) { Uploaded(m.shape) } to at
            }
            return moving
        }

        /** Bind [g] for the cut, blending from the last one; true while that is still going. */
        private fun setGround(g: HaloGround): Boolean {
            val now = android.os.SystemClock.uptimeMillis()
            if (g !== shownGround) {
                val last = shownGround
                // Another section's grid lies elsewhere: nothing to blend from.
                hasOldGround = last != null && last.w == g.w && last.h == g.h && last.x0 == g.x0 && last.y0 == g.y0
                groundTex.reverse()
                glActiveTexture(GL_TEXTURE0)
                glBindTexture(GL_TEXTURE_2D, groundTex[0])
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RG32F, g.w, g.h, 0, GL_RG, GL_FLOAT, floats(g.pairs()))
                shownGround = g; groundAt = now
            }
            glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, groundTex[1])
            glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, groundTex[0])
            val blend = if (hasOldGround) min(1f, (now - groundAt) / BLEND_MS) else 1f
            glUniform1f(uBlend, blend * blend * (3f - 2f * blend))
            glUniform3f(uGrid, g.x0, g.y0, g.cell)
            return blend < 1f
        }

        /**
         * A way out: chevrons on the floor pointing through it -- upright, as
         * seen on screen, where the way is up or down (a lift).  The waypoints'
         * orange; the one the player came in by, a faint green.
         */
        private fun drawExit(e: HaloExit, dist: Float, pos: FloatArray?, ground: HaloGround?) {
            val floor = ground?.at(e.at[0], e.at[1])
            if (pos != null && !model.flying && e.at[2] > max(floor ?: pos[2], pos[2]) + STOREY) return
            glDisable(GL_DEPTH_TEST)
            glUniform1f(uCut, 1f); glUniform1f(uEdge, 0f)
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0); glBindBuffer(GL_ARRAY_BUFFER, markerVbo)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0)
            val size = max(0.6f, dist / 30f) * 0.8f
            val way = e.way
            val across = if (way == null) 0f else sqrt(way[0] * way[0] + way[1] * way[1])
            Matrix.setIdentityM(model4, 0)
            if (way != null && abs(way[2]) > across) {
                // In the plane of the screen: its axes are the view's rows.
                for (k in 0..2) { model4[k] = view[1 + 4 * k] * if (way[2] > 0) 1f else -1f
                                  model4[4 + k] = view[4 * k]; model4[8 + k] = view[2 + 4 * k] }
                for (k in 0..2) model4[12 + k] = e.at[k] + if (k == 2) size else 0f
            } else {
                Matrix.translateM(model4, 0, e.at[0], e.at[1], e.at[2] + 0.1f)
                if (way != null) Matrix.rotateM(model4, 0, Math.toDegrees(atan2(way[1], way[0]).toDouble()).toFloat(), 0f, 0f, 1f)
            }
            Matrix.scaleM(model4, 0, size, size, size)
            Matrix.multiplyMM(tmp, 0, mvp, 0, model4, 0)
            glUniformMatrix4fv(uMvp, 1, false, tmp, 0)
            if (e.cameBy) glUniform4f(uColor, 0.35f, 1f, 0.55f, 0.45f) else glUniform4f(uColor, 1f, 0.58f, 0.40f, 1f)
            // A one-way drop has nothing to tell its direction by: a ring.
            if (way != null) glDrawArrays(GL_TRIANGLES, 79, 24) else glDrawArrays(GL_TRIANGLE_STRIP, 103, 50)
        }

        /**
         * A waypoint, in the game's orange, the same size at any zoom: a
         * diamond where it is, or, when that is off the view, an arrow at the
         * edge pointing to it.
         */
        private fun drawWaypoint(w: FloatArray) {
            val p = project(w[0], w[1], w[2])
            var x = 0f; var y = 0f
            val inside = p != null && abs(p[0]) <= EDGE && abs(p[1]) <= EDGE
            var angle = 0f
            if (inside) { x = p!![0]; y = p[1] } else {
                // Which way it lies on screen: a short step towards it from the view's centre.
                val dx = w[0] - target[0]; val dy = w[1] - target[1]; val dz = w[2] - target[2]
                val n = max(1e-3f, sqrt(dx * dx + dy * dy + dz * dz))
                val s = project(target[0] + dx / n, target[1] + dy / n, target[2] + dz / n) ?: return
                val m = max(abs(s[0]), abs(s[1]))
                if (m < 1e-6f) return
                x = s[0] / m * EDGE; y = s[1] / m * EDGE
                angle = Math.toDegrees(atan2(s[1], s[0] * aspect).toDouble()).toFloat()
            }
            glDisable(GL_DEPTH_TEST)
            glUniform1f(uCut, 1f); glUniform1f(uEdge, 0f)
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
            glBindBuffer(GL_ARRAY_BUFFER, markerVbo)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0)
            fun shape(scale: Float, r: Float, g: Float, b: Float) {
                Matrix.setIdentityM(tmp, 0)
                Matrix.translateM(tmp, 0, x, y, 0f)
                Matrix.scaleM(tmp, 0, scale / aspect, scale, 1f)
                Matrix.rotateM(tmp, 0, angle, 0f, 0f, 1f)
                glUniformMatrix4fv(uMvp, 1, false, tmp, 0)
                glUniform4f(uColor, r, g, b, 1f)
                if (inside) glDrawArrays(GL_TRIANGLE_FAN, 65, 6) else glDrawArrays(GL_TRIANGLES, 0, 6)
            }
            shape(WAYPOINT * 1.45f, 0.016f, 0.027f, 0.051f)      // a dark rim, so it stands out on lines
            shape(WAYPOINT, 1f, 0.58f, 0.40f)
        }

        /** Where a world point falls on the view (-1..1 each way); null behind the camera. */
        private fun project(x: Float, y: Float, z: Float): FloatArray? {
            val w = mvp[3] * x + mvp[7] * y + mvp[11] * z + mvp[15]
            if (w <= 0.01f) return null
            return floatArrayOf((mvp[0] * x + mvp[4] * y + mvp[8] * z + mvp[12]) / w,
                                (mvp[1] * x + mvp[5] * y + mvp[9] * z + mvp[13]) / w)
        }

        private fun drawElems(i: Int, mode: Int) {
            if (count[i] == 0) return
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibo[i])
            glDrawElements(mode, count[i], GL_UNSIGNED_INT, 0)
        }
    }

    private companion object {
        /** World units (about 3 m each) kept above the floor: a storey's walls, no ceiling. */
        const val CUT_ABOVE = HaloGround.RISE
        /** How strongly the explored rooms of other sections show, of the loaded one's. */
        const val BEYOND = 0.5f
        /** Changing to another storey's ground. */
        const val BLEND_MS = 400f
        /** Below the cut by this much, geometry starts to dim, down to 30% at [LOW_FADE]. */
        const val LOW_FULL = 2.5f; const val LOW_FADE = 7f
        /** Markers this far above the floor there, or the player, still show (about 10 m: a
         *  storey, and the Monitor hovering 3 units up). */
        const val STOREY = 3.5f
        /** In flight: tilted this many degrees further towards straight down (a slanted view puts
         *  a flyer over somewhere else), and this much further away. */
        const val FLIGHT_TILT = 28f; const val FLIGHT_ZOOM = 0.4f
        /** The layers below stay clear, dimming a little with depth; ones this far overhead are ghosts. */
        const val FLIGHT_FULL = 15f; const val FLIGHT_FADE = 90f
        const val OVERHEAD = 25f
        /** Waypoints: half-size, and how far out they stay (of the half-view). */
        const val WAYPOINT = 0.035f; const val EDGE = 0.92f
    }

    private fun program(vs: String, fs: String): Int {
        fun shader(type: Int, src: String) = glCreateShader(type).also { glShaderSource(it, src); glCompileShader(it) }
        return glCreateProgram().also { p ->
            glAttachShader(p, shader(GL_VERTEX_SHADER, vs)); glAttachShader(p, shader(GL_FRAGMENT_SHADER, fs))
            glLinkProgram(p)
        }
    }

    private fun floats(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(a).also { it.position(0) }

    private fun ints(a: IntArray): IntBuffer =
        ByteBuffer.allocateDirect(max(4, a.size * 4)).order(ByteOrder.nativeOrder()).asIntBuffer().put(a).also { it.position(0) }
}

/** The map's own colours, red, green, blue: its edges, its surfaces and what is behind them. */
class HaloMapColours(val line: FloatArray, val fill: FloatArray, val back: FloatArray)

/** A way into another section: where, which way (null: unknown), and whether the player came in by it. */
class HaloExit(val at: FloatArray, val way: FloatArray?, val cameBy: Boolean)

/** What the map shows and how it is looked at; shared by the companion's thread and the view. */
class HaloMapModel(val colours: HaloMapColours) {
    @Volatile internal var scene: HaloMapScene? = null
    @Volatile var pos: FloatArray? = null
    @Volatile var fwd: FloatArray? = null
    /** Where those were read, to read them again ([HaloGlide]). */
    @Volatile var body: HaloBody? = null
    /** Flying: the map is cut at the player's height, seen from higher up and further away. */
    @Volatile var flying = false
    /** Flying: the height of what is straight below, if known. */
    @Volatile var under: Float? = null
    /** The floor heights the cutaway follows; null: cut level with the player. */
    @Volatile var ground: HaloGround? = null
    /** Units, vehicles and pickups near the player. */
    @Volatile var markers: List<HaloMarker> = emptyList()
    /** The parts of the level that move. */
    @Volatile var movers: List<HaloMover> = emptyList()
    /** The ways out of the section. */
    @Volatile var exits: List<HaloExit> = emptyList()
    /** The game's waypoints: world positions. */
    @Volatile var waypoints: List<FloatArray> = emptyList()
    /** Where the player has walked: x, y, z, opacity per point, oldest first. */
    @Volatile var trail: FloatArray? = null
    /* The opening view: tilted like an isometric map (45 degrees, so walls
     * read as walls) and turned a little off north, so they show depth on
     * both axes; far enough out to see the rooms around the player.  Drag
     * and pinch change all three. */
    @Volatile var yaw = -70f
    @Volatile var pitch = 45f
    @Volatile var distance = 45f
    @Volatile var onChange: (() -> Unit)? = null
    /** A finger held on the map (on the main thread). */
    var onLongPress: (() -> Unit)? = null
    fun changed() { onChange?.invoke() }
}
