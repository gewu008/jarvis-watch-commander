package com.selfuse.jarviswatch.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Choreographer
import android.view.View
import com.selfuse.jarviswatch.net.SessionInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

enum class CoreState {
    STANDBY,
    LISTENING,
    SPEAKING,
    ALERT,
    FLEET,
}

data class QuickMenuItem(
    val title: String,
    val subtitle: String = "",
)

class JarvisLivingCoreView(context: Context) : View(context), Choreographer.FrameCallback {

    var coreState: CoreState = CoreState.STANDBY
        set(value) {
            if (field != value) {
                field = value
                onStateChanged?.invoke()
            }
            ensureFrameLoopIfNeeded()
            invalidate()
        }

    var onStateChanged: (() -> Unit)? = null

    var subtitleText: String = ""
    var topHintText: String = ""
    var alertTitle: String = ""
    var alertQuestion: String = "要听详细汇报吗？"
    var alertCountdownRatio: Float = 1f
    var runningCount: Int = 0
    var totalCount: Int = 0
    var fleet: List<SessionInfo> = emptyList()
    var fleetSelectedIdx: Int = 0
    var wsOnline: Boolean = false
    var showQuickMenu: Boolean = false
        set(value) {
            field = value
            ensureFrameLoopIfNeeded()
            invalidate()
        }
    var quickMenuItems: List<QuickMenuItem> = emptyList()
    var quickMenuSelectedIdx: Int = 0
    var homeDutyLabel: String = "在家值守：开"
    var chimeLabel: String = "整点报时：开"
    var brainLabel: String = "大脑：自动 (在家/Vertex)"
    var vertexSyncLabel: String = "拉取 Vertex 凭证"
    var vertexReady: Boolean = false
    var brainModeTag: String = "auto"
    var localMemoCount: Int = 0
    var flashlightOn: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                onStateChanged?.invoke()
            }
            ensureFrameLoopIfNeeded()
            invalidate()
        }

    private val menuCardRect = RectF()
    private val menuCardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 10, 82, 104)
        style = Paint.Style.FILL
    }
    private val menuCardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 48, 236, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.6f
    }

    var onTapCenter: (() -> Unit)? = null
    var onLongPressAction: (() -> Unit)? = null
    var onQuickMenuItemTap: ((Int) -> Unit)? = null

    @Volatile
    private var micRms: Float = 0f

    @Volatile
    private var speakRms: Float = 0f

    @Volatile
    private var speakBands: FloatArray = FloatArray(12)

    private var smoothMic = 0f
    private var smoothSpeak = 0f
    private val smoothBands = FloatArray(44)
    private var smoothRadiusScale = 1f
    private var smoothIrisPull = 0f
    private var animTime = 0f
    private var lastFrameNs = 0L
    private var renderActive = false
    private var frameScheduled = false

    // Precomputed subdivided geodesic icosahedron (162 vertices, 480 edges)
    private val geoVerts: FloatArray
    private val geoEdges: IntArray
    private val projX: FloatArray
    private val projY: FloatArray
    private val projZ: FloatArray

    // Precomputed particles & wave paths (zero GC per frame)
    private val particleAngles = FloatArray(72)
    private val particleRadii = FloatArray(72)
    private val particleSpeeds = FloatArray(72)
    private val wavePath = Path()
    private val bladePath = Path()
    private val arcRect = RectF()
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val reusableDate = Date()

    // Cached shaders (avoid per-frame RadialGradient allocations)
    private var cachedCoreKey: Long = -1L
    private var cachedCoreShader: RadialGradient? = null
    private var cachedStandbyScrimW: Int = -1
    private var cachedStandbyScrimH: Int = -1
    private var cachedStandbyScrimShader: RadialGradient? = null
    private var cachedBottomScrimW: Int = -1
    private var cachedBottomScrimH: Int = -1
    private var cachedBottomScrimShader: RadialGradient? = null
    private var cachedAlertScrimW: Int = -1
    private var cachedAlertScrimH: Int = -1
    private var cachedAlertScrimShader: RadialGradient? = null
    private var cachedFleetScrimW: Int = -1
    private var cachedFleetScrimH: Int = -1
    private var cachedFleetScrimShader: RadialGradient? = null

    private val standbyTickRunnable = Runnable {
        if (renderActive && isAttachedToWindow && !flashlightOn && !showQuickMenu) {
            doFrame(System.nanoTime())
        }
    }

    private val coreGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val geoLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val whiteRingHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val whiteRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
    }
    private val bladeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bladeEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
    }
    private val waveGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val waveCrispPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(246, 245, 254, 255)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(252, 244, 253, 255)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 140, 238, 248)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }
    private val menuBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(232, 2, 7, 11)
        style = Paint.Style.FILL
    }
    private val menuLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 34, 224, 246)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        val pair = buildGeodesic(2)
        geoVerts = pair.first
        geoEdges = pair.second
        val vc = geoVerts.size / 3
        projX = FloatArray(vc)
        projY = FloatArray(vc)
        projZ = FloatArray(vc)

        for (i in particleAngles.indices) {
            val f = ((i * 73 + 19) % 100) / 100f
            val g = ((i * 37 + 7) % 100) / 100f
            particleAngles[i] = (i.toFloat() / particleAngles.size) * (2f * PI.toFloat())
            particleRadii[i] = 0.74f + 0.16f * f
            particleSpeeds[i] = 0.25f + 0.55f * g
        }
    }

    fun updateMicRms(rms: Float) {
        micRms = rms.coerceIn(0f, 1f)
    }

    fun updateSpeakerWave(rms: Float, bands: FloatArray) {
        speakRms = rms.coerceIn(0f, 1f)
        speakBands = bands
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resumeRendering()
    }

    override fun onDetachedFromWindow() {
        pauseRendering()
        super.onDetachedFromWindow()
    }

    fun resumeRendering() {
        renderActive = true
        lastFrameNs = System.nanoTime()
        ensureFrameLoopIfNeeded()
        invalidate()
    }

    fun pauseRendering() {
        renderActive = false
        frameScheduled = false
        removeCallbacks(standbyTickRunnable)
        Choreographer.getInstance().removeFrameCallback(this)
    }

    private fun scheduleNextFrame() {
        if (!frameScheduled && renderActive && isAttachedToWindow && !flashlightOn && !showQuickMenu) {
            frameScheduled = true
            if (coreState == CoreState.STANDBY) {
                removeCallbacks(standbyTickRunnable)
                postDelayed(standbyTickRunnable, 66L)
            } else {
                removeCallbacks(standbyTickRunnable)
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    private fun ensureFrameLoopIfNeeded() {
        if (flashlightOn || showQuickMenu) {
            frameScheduled = false
            removeCallbacks(standbyTickRunnable)
            Choreographer.getInstance().removeFrameCallback(this)
        } else {
            frameScheduled = false
            removeCallbacks(standbyTickRunnable)
            Choreographer.getInstance().removeFrameCallback(this)
            scheduleNextFrame()
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (!renderActive || !isAttachedToWindow || flashlightOn || showQuickMenu) {
            return
        }

        val minFrameIntervalNs = if (coreState == CoreState.STANDBY) 66_000_000L else 33_000_000L
        val elapsedNs = frameTimeNanos - lastFrameNs
        if (lastFrameNs != 0L && elapsedNs < minFrameIntervalNs) {
            scheduleNextFrame()
            return
        }

        val dt = (elapsedNs.coerceIn(1_000_000L, 120_000_000L)) / 1_000_000_000f
        lastFrameNs = frameTimeNanos
        animTime += dt

        smoothMic = smoothMic * 0.72f + micRms * 0.28f
        smoothSpeak = smoothSpeak * 0.68f + speakRms * 0.32f

        val targetScale = when (coreState) {
            CoreState.LISTENING -> 0.90f - 0.05f * smoothMic
            CoreState.SPEAKING -> 1.07f + 0.07f * smoothSpeak
            CoreState.ALERT, CoreState.FLEET -> 0.96f
            CoreState.STANDBY -> 1f + 0.018f * sin(animTime * 1.7f)
        }
        smoothRadiusScale = smoothRadiusScale * 0.84f + targetScale * 0.16f

        val targetPull = when (coreState) {
            CoreState.LISTENING -> 1f
            CoreState.SPEAKING -> -1f
            else -> 0f
        }
        smoothIrisPull = smoothIrisPull * 0.86f + targetPull * 0.14f

        val bands = speakBands
        for (i in 0 until 44) {
            val target = when (coreState) {
                CoreState.SPEAKING -> {
                    val b = bands[i % bands.size]
                    (b * 0.85f + 0.2f * abs(sin(i * 0.55f + animTime * 7f)))
                }
                CoreState.LISTENING -> 0.15f + 0.25f * smoothMic
                else -> 0f
            }
            smoothBands[i] = smoothBands[i] * 0.65f + target * 0.35f
        }

        invalidate()
        scheduleNextFrame()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (flashlightOn) {
            canvas.drawColor(Color.WHITE)
            val cx = width * 0.5f
            val half = min(cx, height * 0.5f)
            subPaint.textSize = half * 0.086f
            subPaint.color = Color.argb(190, 40, 40, 40)
            canvas.drawText("轻触关闭手电筒", cx, height * 0.86f, subPaint)
            return
        }
        canvas.drawColor(Color.BLACK)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 10f || h <= 10f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        val half = min(cx, cy)

        val dimFactor = if (coreState == CoreState.ALERT || coreState == CoreState.FLEET) 0.34f else 1f
        val baseSphereR = half * 0.405f * smoothRadiusScale
        val waveBaseR = half * (if (coreState == CoreState.LISTENING) 0.69f else if (coreState == CoreState.SPEAKING) 0.82f else 0.77f)
        val waveAmp = half * (if (coreState == CoreState.SPEAKING) (0.030f + 0.024f * smoothSpeak) else if (coreState == CoreState.LISTENING) 0.018f else 0.024f)

        // 1. Outer swirling translucent organic fluid ribbons + 190 mist particles
        drawFluidVeil(canvas, cx, cy, half, waveBaseR, waveAmp, dimFactor)

        // 2. 44-blade radial optical iris shutter
        val shIn = half * (if (coreState == CoreState.LISTENING) 0.43f else 0.505f)
        val shOut = half * (if (coreState == CoreState.LISTENING) 0.595f else 0.675f)
        drawOpticalShutter(canvas, cx, cy, shIn, shOut, dimFactor)

        // 3. Directional physics rays: Inward absorption (Listening) vs Outward acoustic spray (Speaking)
        if (coreState == CoreState.LISTENING) {
            drawListeningInwardRays(canvas, cx, cy, half, baseSphereR)
        } else if (coreState == CoreState.SPEAKING) {
            drawSpeakingOutwardSpray(canvas, cx, cy, half, baseSphereR)
        }

        // 4. Center volumetric cyan core + 3D geodesic wireframe sphere + sharp white containment ring
        drawGeodesicCore(canvas, cx, cy, baseSphereR, dimFactor)

        // 5. Minimal frameless holographic HUD text
        drawHudOverlay(canvas, cx, cy, half)

        if (showQuickMenu) {
            drawQuickMenuOverlay(canvas, cx, cy, half)
        }
    }

    private fun drawFluidVeil(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        half: Float,
        baseR: Float,
        amp: Float,
        dimFactor: Float,
    ) {
        val isAlert = coreState == CoreState.ALERT || coreState == CoreState.FLEET
        val rCol = if (isAlert) 24 else 28
        val gCol = if (isAlert) 235 else 218
        val bCol = if (isAlert) 182 else 244

        val steps = 48
        for (layer in 0 until 4) {
            val lr = baseR * (0.94f + layer * 0.055f)
            val ph = animTime * (0.65f + layer * 0.22f) + layer * 1.15f
            wavePath.reset()
            for (s in 0..steps) {
                val th = (s.toFloat() / steps) * (2f * PI.toFloat())
                val rip = amp * (sin(th * 3f + ph) + 0.55f * cos(th * 5f - ph * 1.3f) +
                    (if (coreState == CoreState.SPEAKING) 0.45f * sin(th * 11f + ph * 2.1f) else 0.25f * sin(th * 7f + ph)))
                val rr = min(half - 4f, lr + rip)
                val px = cx + rr * cos(th)
                val py = cy + rr * sin(th)
                if (s == 0) wavePath.moveTo(px, py) else wavePath.lineTo(px, py)
            }
            wavePath.close()

            val alphaGlow = ((42 + layer * 16) * (0.6f + 0.4f * dimFactor)).toInt().coerceIn(10, 140)
            waveGlowPaint.color = Color.argb(alphaGlow, rCol, gCol, bCol)
            waveGlowPaint.strokeWidth = 7f + layer * 2.5f
            canvas.drawPath(wavePath, waveGlowPaint)

            val alphaCrisp = ((85 + layer * 22) * (0.65f + 0.35f * dimFactor)).toInt().coerceIn(20, 215)
            waveCrispPaint.color = Color.argb(alphaCrisp, min(255, rCol + 80), min(255, gCol + 25), 255)
            waveCrispPaint.strokeWidth = 1.6f
            canvas.drawPath(wavePath, waveCrispPaint)
        }

        // Swirling gossamer particles drifting around outer fluid rim
        for (i in particleAngles.indices) {
            val ang = particleAngles[i] + animTime * particleSpeeds[i] * (if (coreState == CoreState.SPEAKING) 1.5f else 0.45f)
            val waveOff = amp * sin(ang * 3f + animTime * 0.8f)
            val rr = min(half - 3f, half * particleRadii[i] + waveOff + (if (coreState == CoreState.SPEAKING) smoothSpeak * half * 0.06f else 0f))
            val px = cx + rr * cos(ang)
            val py = cy + rr * sin(ang)
            val twinkle = 0.45f + 0.55f * sin(animTime * 3.1f + i * 0.7f)
            val al = (165f * twinkle * (0.65f + 0.35f * dimFactor)).toInt().coerceIn(25, 225)
            particlePaint.color = if (i % 4 == 0) Color.argb(al, 210, 253, 255) else Color.argb(al, rCol, gCol, bCol)
            val pr = if (i % 5 == 0) 2.1f else 1.25f
            canvas.drawCircle(px, py, pr, particlePaint)
        }
    }

    private fun drawOpticalShutter(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        rIn: Float,
        rOut: Float,
        dimFactor: Float,
    ) {
        val n = 44
        val stepDeg = 360f / n
        for (i in 0 until n) {
            val a0 = (-90f + i * stepDeg + 1.15f) * PI.toFloat() / 180f
            val a1 = (-90f + (i + 1) * stepDeg - 1.15f) * PI.toFloat() / 180f
            val caustic = 0.52f + 0.48f * sin(i * 0.34f + animTime * 0.9f) * cos(i * 0.17f - animTime * 0.4f)

            var ro = rOut
            var al = ((64f + 86f * caustic) * (0.6f + 0.4f * dimFactor)).toInt()
            var cr = 11
            var cg = 128
            var cb = 152

            when (coreState) {
                CoreState.STANDBY -> {
                    val activeBlades = min(runningCount, 6)
                    val doneCount = max(0, totalCount - runningCount).coerceAtMost(4)
                    if (i < activeBlades) {
                        cr = 34; cg = 228; cb = 248
                        al = 175
                    } else if (i in activeBlades until (activeBlades + doneCount)) {
                        cr = 34; cg = 245; cb = 180
                        al = 165
                    }
                }
                CoreState.SPEAKING -> {
                    val sp = smoothBands[i]
                    ro = rOut + halfPx(canvas) * (0.01f + 0.115f * sp)
                    if (sp > 0.35f) {
                        cr = 72; cg = 240; cb = 255
                    } else {
                        cr = 14; cg = 150; cb = 178
                    }
                    al = (95f + 145f * sp).toInt().coerceIn(60, 240)
                }
                CoreState.LISTENING -> {
                    cr = 22; cg = 200; cb = 225
                    al = (88f + 115f * caustic * (0.5f + 0.5f * smoothMic)).toInt().coerceIn(55, 225)
                }
                CoreState.ALERT -> {
                    val lit = i < (n * alertCountdownRatio).toInt()
                    if (lit) {
                        cr = 34; cg = 245; cb = 180
                        al = 148
                    } else {
                        al = 28
                    }
                }
                CoreState.FLEET -> {
                    if (fleet.isNotEmpty()) {
                        val selSector = (fleetSelectedIdx * (n / max(1, fleet.size))) % n
                        if (abs(i - selSector) <= 1) {
                            cr = 34; cg = 245; cb = 180
                            al = 195
                        }
                    }
                }
            }

            bladePath.reset()
            bladePath.moveTo(cx + ro * cos(a0), cy + ro * sin(a0))
            bladePath.lineTo(cx + ro * cos(a1), cy + ro * sin(a1))
            bladePath.lineTo(cx + rIn * cos(a1), cy + rIn * sin(a1))
            bladePath.lineTo(cx + rIn * cos(a0), cy + rIn * sin(a0))
            bladePath.close()

            bladeFillPaint.color = Color.argb(al.coerceIn(18, 245), cr, cg, cb)
            bladeEdgePaint.color = Color.argb((al * 0.48f).toInt().coerceIn(10, 140), 175, 248, 255)
            canvas.drawPath(bladePath, bladeFillPaint)
            canvas.drawPath(bladePath, bladeEdgePaint)
        }
    }

    private fun halfPx(canvas: Canvas): Float = min(canvas.width, canvas.height) * 0.5f

    private fun drawListeningInwardRays(canvas: Canvas, cx: Float, cy: Float, half: Float, sphereR: Float) {
        val phase = (animTime * 1.45f) % 1f
        val n = 60
        for (i in 0 until n) {
            val ang = (i.toFloat() / n) * (2f * PI.toFloat())
            val ca = cos(ang)
            val sa = sin(ang)
            val stream = (phase + (i * 0.37f) % 1f) % 1f
            // Inward traveling photon streak: moves from 0.78*half toward sphereR!
            val rTail = half * (0.80f - 0.28f * stream)
            val rHead = max(sphereR + 4f, rTail - half * (0.08f + 0.11f * smoothMic))
            val al = (95f + 150f * (1f - stream) * (0.5f + 0.5f * smoothMic)).toInt().coerceIn(40, 245)
            rayPaint.color = Color.argb(al, 125, 248, 255)
            rayPaint.strokeWidth = 2.0f
            canvas.drawLine(cx + rTail * ca, cy + rTail * sa, cx + rHead * ca, cy + rHead * sa, rayPaint)
            particlePaint.color = Color.argb(min(255, al + 30), 255, 255, 255)
            canvas.drawCircle(cx + rHead * ca, cy + rHead * sa, 2.2f, particlePaint)
        }
    }

    private fun drawSpeakingOutwardSpray(canvas: Canvas, cx: Float, cy: Float, half: Float, sphereR: Float) {
        // Outward concentric acoustic ripples expanding out of the white containment ring
        for (k in 0..1) {
            val prog = (animTime * 1.35f + k * 0.5f) % 1f
            val rr = sphereR + prog * (half * 0.32f)
            val al = ((1f - prog) * (145f + 95f * smoothSpeak)).toInt().coerceIn(0, 240)
            whiteRingHaloPaint.color = Color.argb(al, 168, 250, 255)
            whiteRingHaloPaint.strokeWidth = 2.5f
            canvas.drawCircle(cx, cy, rr, whiteRingHaloPaint)
        }

        // Outward radial particle ejecta bursting beyond the wave crest
        val phase = (animTime * 1.9f) % 1f
        val n = 48
        for (i in 0 until n) {
            val ang = (i.toFloat() / n) * (2f * PI.toFloat())
            val ca = cos(ang)
            val sa = sin(ang)
            val s = (phase + (i * 0.23f) % 1f) % 1f
            val rIn = half * (0.68f + 0.14f * s)
            val rOut = min(half - 4f, rIn + half * (0.06f + 0.08f * smoothSpeak))
            val al = ((1f - s) * 210f).toInt().coerceIn(25, 235)
            rayPaint.color = Color.argb(al, 180, 253, 255)
            rayPaint.strokeWidth = 2.2f
            canvas.drawLine(cx + rIn * ca, cy + rIn * sa, cx + rOut * ca, cy + rOut * sa, rayPaint)
        }
    }

    private fun drawGeodesicCore(canvas: Canvas, cx: Float, cy: Float, rSphere: Float, dimFactor: Float) {
        // Inner smoky volumetric cyan plasma gradient
        val coreAlpha = when (coreState) {
            CoreState.SPEAKING -> (185 + (65 * smoothSpeak).toInt()).coerceAtMost(245)
            CoreState.LISTENING -> 170
            CoreState.ALERT, CoreState.FLEET -> 65
            CoreState.STANDBY -> 130
        }
        val coreKey = (width.toLong() shl 40) or
            (height.toLong() shl 24) or
            ((coreAlpha / 8).toLong() shl 12) or
            ((rSphere / 4f).toInt().toLong() and 0xFFFL)
        if (cachedCoreShader == null || cachedCoreKey != coreKey) {
            cachedCoreKey = coreKey
            cachedCoreShader = RadialGradient(
                cx,
                cy,
                rSphere * 1.06f,
                intArrayOf(
                    Color.argb(coreAlpha, 195, 252, 255),
                    Color.argb((coreAlpha * 0.65f).toInt(), 20, 185, 210),
                    Color.argb(0, 0, 28, 36),
                ),
                floatArrayOf(0f, 0.56f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        coreGlowPaint.shader = cachedCoreShader
        canvas.drawCircle(cx, cy, rSphere * 1.04f, coreGlowPaint)

        // Rotate & project all 162 geodesic sphere vertices
        val speed = if (coreState == CoreState.SPEAKING) 0.55f else if (coreState == CoreState.LISTENING) 0.35f else 0.16f
        val rx = 0.36f + animTime * speed * 0.42f
        val ry = animTime * speed
        val cyR = cos(ry)
        val syR = sin(ry)
        val cxR = cos(rx)
        val sxR = sin(rx)
        val meshR = rSphere * 0.93f

        val vc = projX.size
        for (i in 0 until vc) {
            var x = geoVerts[i * 3]
            var y = geoVerts[i * 3 + 1]
            var z = geoVerts[i * 3 + 2]
            val tx = x * cyR + z * syR
            val tz = -x * syR + z * cyR
            x = tx; z = tz
            val ty = y * cxR - z * sxR
            val tz2 = y * sxR + z * cxR
            y = ty; z = tz2

            val persp = 3.2f / (3.2f - z * 0.45f)
            projX[i] = cx + x * meshR * persp
            projY[i] = cy + y * meshR * persp
            projZ[i] = z
        }

        // Draw crisp triangular geodesic mesh lines (back dim, front bright icy cyan-white)
        val ec = geoEdges.size / 2
        val boost = if (coreState == CoreState.SPEAKING) 1.25f else 1f
        for (e in 0 until ec) {
            val u = geoEdges[e * 2]
            val v = geoEdges[e * 2 + 1]
            val zAvg = (projZ[u] + projZ[v]) * 0.5f
            val depth = ((zAvg + 1f) * 0.5f).coerceIn(0f, 1f)
            val al = ((16f + 185f * depth * depth) * dimFactor * boost).toInt().coerceIn(10, 248)
            geoLinePaint.color = if (depth > 0.62f) {
                Color.argb(al, 232, 253, 255)
            } else {
                Color.argb(al, 128, 234, 248)
            }
            geoLinePaint.strokeWidth = if (depth > 0.58f) 1.7f else 0.95f
            canvas.drawLine(projX[u], projY[u], projX[v], projY[v], geoLinePaint)
        }

        // Outer cyan halo + razor-sharp pure white containment ring
        whiteRingHaloPaint.color = Color.argb((145 * dimFactor).toInt().coerceIn(25, 190), 34, 224, 246)
        whiteRingHaloPaint.strokeWidth = 7f
        canvas.drawCircle(cx, cy, rSphere, whiteRingHaloPaint)

        whiteRingPaint.alpha = (250f * max(0.35f, dimFactor)).toInt()
        whiteRingPaint.strokeWidth = 3.2f
        canvas.drawCircle(cx, cy, rSphere, whiteRingPaint)
    }

    private fun drawHudOverlay(canvas: Canvas, cx: Float, cy: Float, half: Float) {
        when (coreState) {
            CoreState.STANDBY -> {
                if (cachedStandbyScrimShader == null || cachedStandbyScrimW != width || cachedStandbyScrimH != height) {
                    cachedStandbyScrimW = width
                    cachedStandbyScrimH = height
                    cachedStandbyScrimShader = RadialGradient(
                        cx, cy, half * 0.34f,
                        intArrayOf(Color.argb(175, 0, 6, 10), Color.argb(0, 0, 6, 10)),
                        null, Shader.TileMode.CLAMP,
                    )
                }
                scrimPaint.shader = cachedStandbyScrimShader
                canvas.drawCircle(cx, cy, half * 0.34f, scrimPaint)

                clockPaint.textSize = half * 0.235f
                reusableDate.time = System.currentTimeMillis()
                canvas.drawText(timeFmt.format(reusableDate), cx, cy + half * 0.045f, clockPaint)

                subPaint.textSize = half * 0.088f
                subPaint.color = Color.argb(230, 148, 244, 252)
                val memoTag = if (localMemoCount > 0) " · 备忘$localMemoCount" else ""
                val idleCount = (totalCount - runningCount).coerceAtLeast(0)
                val statusStr = when {
                    !vertexReady -> "待同步 Vertex 凭证$memoTag"
                    totalCount > 0 -> "$runningCount 运行 · $idleCount 待命$memoTag"
                    wsOnline -> "统一大脑 · 总管在线$memoTag"
                    else -> "Vertex 统一大脑$memoTag"
                }
                canvas.drawText(statusStr, cx, cy + half * 0.175f, subPaint)
            }

            CoreState.LISTENING, CoreState.SPEAKING -> {
                // Smooth bottom radial veil so frameless text sits cleanly over void edge
                if (cachedBottomScrimShader == null || cachedBottomScrimW != width || cachedBottomScrimH != height) {
                    cachedBottomScrimW = width
                    cachedBottomScrimH = height
                    cachedBottomScrimShader = RadialGradient(
                        cx, half * 1.92f, half * 0.65f,
                        intArrayOf(Color.argb(235, 0, 4, 8), Color.argb(0, 0, 4, 8)),
                        null, Shader.TileMode.CLAMP,
                    )
                }
                scrimPaint.shader = cachedBottomScrimShader
                canvas.drawCircle(cx, half * 1.92f, half * 0.65f, scrimPaint)

                subPaint.textSize = half * 0.082f
                subPaint.color = Color.argb(230, 130, 245, 255)
                val top = topHintText.ifBlank {
                    if (coreState == CoreState.LISTENING) "正在听你说 · 引力收声" else "贾维斯语音播报中"
                }
                canvas.drawText(top, cx, half * 1.54f, subPaint)

                if (subtitleText.isNotBlank()) {
                    titlePaint.textSize = half * 0.095f
                    val shown = if (subtitleText.length > 14) subtitleText.take(14) + "…" else subtitleText
                    canvas.drawText(shown, cx, half * 1.69f, titlePaint)
                }
            }

            CoreState.ALERT -> {
                if (cachedAlertScrimShader == null || cachedAlertScrimW != width || cachedAlertScrimH != height) {
                    cachedAlertScrimW = width
                    cachedAlertScrimH = height
                    cachedAlertScrimShader = RadialGradient(
                        cx, cy, half * 0.56f,
                        intArrayOf(Color.argb(205, 0, 6, 10), Color.argb(0, 0, 6, 10)),
                        null, Shader.TileMode.CLAMP,
                    )
                }
                scrimPaint.shader = cachedAlertScrimShader
                canvas.drawCircle(cx, cy, half * 0.56f, scrimPaint)

                // Bottom 8s auto-listen glowing emerald arc
                arcRect.set(cx - half * 0.88f, cy - half * 0.88f, cx + half * 0.88f, cy + half * 0.88f)
                waveCrispPaint.color = Color.argb(235, 34, 245, 180)
                waveCrispPaint.strokeWidth = 4.2f
                canvas.drawArc(arcRect, 90f - 36f * alertCountdownRatio, 72f * alertCountdownRatio, false, waveCrispPaint)

                subPaint.textSize = half * 0.092f
                subPaint.color = Color.argb(250, 34, 245, 180)
                val t = if (alertTitle.length > 12) alertTitle.take(12) + "…" else alertTitle
                canvas.drawText("● $t · 已完工", cx, cy - half * 0.16f, subPaint)

                titlePaint.textSize = half * 0.135f
                canvas.drawText(alertQuestion, cx, cy + half * 0.02f, titlePaint)

                subPaint.textSize = half * 0.080f
                subPaint.color = Color.argb(220, 155, 228, 236)
                canvas.drawText("轻触听取汇报 · 12s 自动待机", cx, cy + half * 0.18f, subPaint)
            }

            CoreState.FLEET -> {
                if (cachedFleetScrimShader == null || cachedFleetScrimW != width || cachedFleetScrimH != height) {
                    cachedFleetScrimW = width
                    cachedFleetScrimH = height
                    cachedFleetScrimShader = RadialGradient(
                        cx, cy, half * 0.58f,
                        intArrayOf(Color.argb(215, 0, 6, 10), Color.argb(0, 0, 6, 10)),
                        null, Shader.TileMode.CLAMP,
                    )
                }
                scrimPaint.shader = cachedFleetScrimShader
                canvas.drawCircle(cx, cy, half * 0.58f, scrimPaint)

                // 3 o'clock rotating bezel detent lock triangle
                particlePaint.color = Color.argb(250, 34, 245, 180)
                bladePath.reset()
                bladePath.moveTo(cx + half * 0.94f, cy - 8f)
                bladePath.lineTo(cx + half * 0.85f, cy)
                bladePath.lineTo(cx + half * 0.94f, cy + 8f)
                bladePath.close()
                canvas.drawPath(bladePath, particlePaint)

                if (fleet.isEmpty()) {
                    titlePaint.textSize = half * 0.115f
                    canvas.drawText("暂无活跃窗口", cx, cy, titlePaint)
                    subPaint.textSize = half * 0.082f
                    canvas.drawText("轻触直接说话或刷新", cx, cy + half * 0.16f, subPaint)
                } else {
                    val idx = fleetSelectedIdx.coerceIn(0, fleet.lastIndex)
                    val cur = fleet[idx]
                    subPaint.textSize = half * 0.084f
                    subPaint.color = Color.argb(235, 140, 238, 248)
                    canvas.drawText("总管雷达 · ${idx + 1} / ${fleet.size}", cx, cy - half * 0.24f, subPaint)

                    titlePaint.textSize = half * 0.125f
                    val st = if (cur.title.length > 11) cur.title.take(11) + "…" else cur.title
                    canvas.drawText(st, cx, cy - half * 0.02f, titlePaint)

                    val running = cur.runState == "running"
                    subPaint.textSize = half * 0.090f
                    subPaint.color = if (running) Color.argb(250, 34, 228, 248) else Color.argb(245, 34, 245, 180)
                    canvas.drawText(if (running) "● 正在执行任务" else "● 已待命 / 可听汇报", cx, cy + half * 0.13f, subPaint)

                    subPaint.textSize = half * 0.078f
                    subPaint.color = Color.argb(205, 165, 215, 224)
                    canvas.drawText("轻触播报与派活 · 表圈切换", cx, cy + half * 0.30f, subPaint)
                }
            }
        }
    }

    private fun drawQuickMenuOverlay(canvas: Canvas, cx: Float, cy: Float, half: Float) {
        canvas.drawCircle(cx, cy, half, menuBgPaint)
        val items = quickMenuItems.ifEmpty {
            listOf(
                QuickMenuItem(brainLabel, "切换大脑模式"),
                QuickMenuItem(homeDutyLabel, "桌面实时通道"),
                QuickMenuItem(chimeLabel, "01–07 静默"),
                QuickMenuItem("试听整点报时", "离线男声"),
                QuickMenuItem(vertexSyncLabel, "从电脑同步密钥"),
                QuickMenuItem("检查更新软件", "蓝牙免 Wi-Fi 升级"),
                QuickMenuItem("返回主表盘", "退出菜单"),
            )
        }
        val count = items.size
        val sel = quickMenuSelectedIdx.coerceIn(0, count - 1)

        // Header count + rotary guidance
        subPaint.textSize = half * 0.076f
        subPaint.color = Color.argb(225, 118, 235, 248)
        canvas.drawText("设置 ${sel + 1}/$count · 旋表圈切换", cx, cy - half * 0.67f, subPaint)

        // Previous item above focus card
        if (count > 1) {
            val prev = items[(sel - 1 + count) % count]
            subPaint.textSize = half * 0.095f
            subPaint.color = Color.argb(150, 175, 225, 235)
            canvas.drawText(prev.title, cx, cy - half * 0.41f, subPaint)
        }

        // Focused large center card
        val corner = half * 0.14f
        menuCardRect.set(cx - half * 0.78f, cy - half * 0.22f, cx + half * 0.78f, cy + half * 0.22f)
        canvas.drawRoundRect(menuCardRect, corner, corner, menuCardFillPaint)
        canvas.drawRoundRect(menuCardRect, corner, corner, menuCardBorderPaint)

        val cur = items[sel]
        titlePaint.textSize = half * 0.132f
        val titleY = if (cur.subtitle.isNotBlank()) cy - half * 0.015f else cy + half * 0.045f
        canvas.drawText(cur.title, cx, titleY, titlePaint)

        if (cur.subtitle.isNotBlank()) {
            subPaint.textSize = half * 0.080f
            subPaint.color = Color.argb(240, 130, 245, 255)
            canvas.drawText(cur.subtitle, cx, cy + half * 0.132f, subPaint)
        }

        // Next item below focus card
        if (count > 1) {
            val next = items[(sel + 1) % count]
            subPaint.textSize = half * 0.095f
            subPaint.color = Color.argb(150, 175, 225, 235)
            canvas.drawText(next.title, cx, cy + half * 0.45f, subPaint)
        }

        // Bottom tap hint
        subPaint.textSize = half * 0.072f
        subPaint.color = Color.argb(190, 150, 215, 225)
        canvas.drawText("轻触中间确认 · 长按退出", cx, cy + half * 0.71f, subPaint)

        // Curved right-edge rotary scrollbar arc (-35° to +35°)
        if (count > 1) {
            val rArc = half * 0.91f
            arcRect.set(cx - rArc, cy - rArc, cx + rArc, cy + rArc)
            waveCrispPaint.color = Color.argb(70, 80, 210, 235)
            waveCrispPaint.strokeWidth = 3.2f
            canvas.drawArc(arcRect, -35f, 70f, false, waveCrispPaint)

            val segSweep = (70f / count).coerceAtLeast(8f)
            val thumbStart = -35f + (70f - segSweep) * (sel.toFloat() / (count - 1).coerceAtLeast(1))
            waveCrispPaint.color = Color.argb(245, 56, 242, 255)
            waveCrispPaint.strokeWidth = 5.0f
            canvas.drawArc(arcRect, thumbStart, segSweep, false, waveCrispPaint)
        }
    }

    /**
     * Returns 0 if user tapped the large centered active card, -1 for upper scroll zone, +1 for lower scroll zone.
     */
    fun hitTestQuickMenuZone(y: Float): Int {
        val cy = height * 0.5f
        val half = min(width, height) * 0.5f
        val cardHalfH = half * 0.24f
        return when {
            y < cy - cardHalfH -> -1
            y > cy + cardHalfH -> 1
            else -> 0
        }
    }

    private fun buildGeodesic(subdivisions: Int): Pair<FloatArray, IntArray> {
        val phi = ((1.0 + sqrt(5.0)) / 2.0).toFloat()
        val raw = arrayOf(
            floatArrayOf(-1f, phi, 0f), floatArrayOf(1f, phi, 0f), floatArrayOf(-1f, -phi, 0f), floatArrayOf(1f, -phi, 0f),
            floatArrayOf(0f, -1f, phi), floatArrayOf(0f, 1f, phi), floatArrayOf(0f, -1f, -phi), floatArrayOf(0f, 1f, -phi),
            floatArrayOf(phi, 0f, -1f), floatArrayOf(phi, 0f, 1f), floatArrayOf(-phi, 0f, -1f), floatArrayOf(-phi, 0f, 1f),
        )
        val verts = ArrayList<FloatArray>()
        fun norm(v: FloatArray): FloatArray {
            val l = hypot(hypot(v[0].toDouble(), v[1].toDouble()), v[2].toDouble()).toFloat()
            return floatArrayOf(v[0] / l, v[1] / l, v[2] / l)
        }
        raw.forEach { verts.add(norm(it)) }

        var faces = mutableListOf(
            intArrayOf(0, 11, 5), intArrayOf(0, 5, 1), intArrayOf(0, 1, 7), intArrayOf(0, 7, 10), intArrayOf(0, 10, 11),
            intArrayOf(1, 5, 9), intArrayOf(5, 11, 4), intArrayOf(11, 10, 2), intArrayOf(10, 7, 6), intArrayOf(7, 1, 8),
            intArrayOf(3, 9, 4), intArrayOf(3, 4, 2), intArrayOf(3, 2, 6), intArrayOf(3, 6, 8), intArrayOf(3, 8, 9),
            intArrayOf(4, 9, 5), intArrayOf(2, 4, 11), intArrayOf(6, 2, 10), intArrayOf(8, 6, 7), intArrayOf(9, 8, 1),
        )

        repeat(subdivisions) {
            val midMap = HashMap<Long, Int>()
            fun midpoint(a: Int, b: Int): Int {
                val lo = min(a, b)
                val hi = max(a, b)
                val key = (lo.toLong() shl 20) or hi.toLong()
                midMap[key]?.let { return it }
                val va = verts[a]
                val vb = verts[b]
                val vm = norm(floatArrayOf((va[0] + vb[0]) * 0.5f, (va[1] + vb[1]) * 0.5f, (va[2] + vb[2]) * 0.5f))
                val idx = verts.size
                verts.add(vm)
                midMap[key] = idx
                return idx
            }
            val nextFaces = ArrayList<IntArray>(faces.size * 4)
            for (f in faces) {
                val ab = midpoint(f[0], f[1])
                val bc = midpoint(f[1], f[2])
                val ca = midpoint(f[2], f[0])
                nextFaces.add(intArrayOf(f[0], ab, ca))
                nextFaces.add(intArrayOf(f[1], bc, ab))
                nextFaces.add(intArrayOf(f[2], ca, bc))
                nextFaces.add(intArrayOf(ab, bc, ca))
            }
            faces = nextFaces
        }

        val edgeSet = HashSet<Long>()
        for (f in faces) {
            for ((a, b) in arrayOf(f[0] to f[1], f[1] to f[2], f[2] to f[0])) {
                val lo = min(a, b)
                val hi = max(a, b)
                edgeSet.add((lo.toLong() shl 20) or hi.toLong())
            }
        }
        val flatVerts = FloatArray(verts.size * 3)
        for (i in verts.indices) {
            flatVerts[i * 3] = verts[i][0]
            flatVerts[i * 3 + 1] = verts[i][1]
            flatVerts[i * 3 + 2] = verts[i][2]
        }
        val flatEdges = IntArray(edgeSet.size * 2)
        var ei = 0
        for (k in edgeSet) {
            flatEdges[ei++] = (k shr 20).toInt()
            flatEdges[ei++] = (k and 0xFFFFFL).toInt()
        }
        return flatVerts to flatEdges
    }
}
