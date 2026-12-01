package com.selfuse.jarviswatch

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.GestureDetector
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.InputDeviceCompat
import androidx.core.view.MotionEventCompat
import androidx.core.view.ViewConfigurationCompat
import com.selfuse.jarviswatch.agent.AgentReply
import com.selfuse.jarviswatch.agent.CloudSpeechClient
import com.selfuse.jarviswatch.agent.GeminiWatchAgent
import com.selfuse.jarviswatch.agent.JarvisNotificationListener
import com.selfuse.jarviswatch.agent.LocalFallbackSpeaker
import com.selfuse.jarviswatch.agent.LocalFastRouter
import com.selfuse.jarviswatch.agent.VertexAuthClient
import com.selfuse.jarviswatch.agent.VertexNetworkRouter
import com.selfuse.jarviswatch.agent.WatchMemoStore
import com.selfuse.jarviswatch.agent.WatchSystemTools
import com.selfuse.jarviswatch.audio.AudioWavePlayer
import com.selfuse.jarviswatch.audio.VoiceRecorder
import com.selfuse.jarviswatch.chime.HourlyChimeScheduler
import com.selfuse.jarviswatch.net.CommanderClient
import com.selfuse.jarviswatch.net.VoiceResponse
import com.selfuse.jarviswatch.service.WatchDutyService
import com.selfuse.jarviswatch.ui.CoreState
import com.selfuse.jarviswatch.ui.JarvisLivingCoreView
import com.selfuse.jarviswatch.ui.QuickMenuItem
import com.selfuse.jarviswatch.update.InstallResultReceiver
import com.selfuse.jarviswatch.update.WatchSelfUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var coreView: JarvisLivingCoreView
    private val recorder = VoiceRecorder()
    private val player = AudioWavePlayer()
    private val localSpeaker by lazy { LocalFallbackSpeaker(this) }
    private val uiHandler = Handler(Looper.getMainLooper())

    private var focusedConvId: String = ""
    private var pendingAlertConvId: String = ""
    private var expectNextStep: Boolean = false
    private var bezelAccum = 0f

    private var speechRecognizer: SpeechRecognizer? = null
    private var asrListening: Boolean = false
    private var asrUsingOnDevice: Boolean = false
    private var onDeviceAsrBroken: Boolean = false
    private var systemAsrBroken: Boolean = false
    private var lastPartialText: String = ""
    private var lastFleetRefreshMs: Long = 0L
    private var activeAgentJob: Job? = null
    private var pendingFallbackRunnable: Runnable? = null
    private var otaInProgress: Boolean = false
    private var asrSessionSeq: Int = 0

    private var alertCountdownRunnable: Runnable? = null
    private val fleetReturnRunnable = Runnable {
        if (coreView.coreState == CoreState.FLEET) {
            coreView.coreState = CoreState.STANDBY
        }
    }

    private val dutyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WatchDutyService.ACTION_FLEET_UPDATE -> {
                    val raw = intent.getStringExtra("json").orEmpty()
                    if (raw.isNotEmpty()) {
                        try {
                            val (run, list) = CommanderClient.parseFleet(JSONObject(raw))
                            coreView.runningCount = run
                            coreView.totalCount = list.size
                            coreView.fleet = list
                            coreView.wsOnline = true
                        } catch (_: Throwable) {
                        }
                    }
                }
                WatchSystemTools.ACTION_FLASHLIGHT -> {
                    setFlashlight(intent.getBooleanExtra("on", false))
                }
                JarvisNotificationListener.ACTION_INCOMING_ANNOUNCE -> {
                    val sender = intent.getStringExtra("sender").orEmpty()
                    val cat = intent.getStringExtra("category").orEmpty()
                    if (sender.isNotBlank() &&
                        coreView.coreState == CoreState.STANDBY &&
                        !coreView.flashlightOn &&
                        !recorder.isRecording() &&
                        !coreView.showQuickMenu
                    ) {
                        announceIncomingAlert(sender, cat)
                    }
                }
                InstallResultReceiver.ACTION_INSTALL_CONFIRM -> {
                    val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    }
                    if (confirmIntent != null) {
                        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { startActivity(confirmIntent) }
                    }
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.ensureBatteryDefaultsMigrated(this)

        coreView = JarvisLivingCoreView(this)
        coreView.onStateChanged = { runOnUiThread { syncKeepScreenOn() } }
        setContentView(coreView)
        localSpeaker.warmUp()
        syncMenuLabels()

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (coreView.flashlightOn) {
                    setFlashlight(false)
                    return true
                }
                if (coreView.showQuickMenu) {
                    val zone = coreView.hitTestQuickMenuZone(e.y)
                    if (zone == 0) {
                        executeQuickMenuItem(coreView.quickMenuSelectedIdx)
                    } else {
                        stepQuickMenu(zone)
                    }
                } else {
                    handleMainTap()
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                vibrateTick()
                coreView.showQuickMenu = !coreView.showQuickMenu
                if (coreView.showQuickMenu) {
                    syncMenuLabels()
                }
                coreView.invalidate()
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float,
            ): Boolean {
                if (!coreView.showQuickMenu) return false
                if (abs(velocityY) > abs(velocityX) && abs(velocityY) > 180f) {
                    stepQuickMenu(if (velocityY < 0f) 1 else -1)
                    return true
                }
                return false
            }
        })

        coreView.setOnTouchListener { _, ev ->
            detector.onTouchEvent(ev)
            true
        }

        coreView.setOnGenericMotionListener { v, event ->
            if (event.action == MotionEvent.ACTION_SCROLL &&
                event.isFromSource(InputDeviceCompat.SOURCE_ROTARY_ENCODER)
            ) {
                val delta = -event.getAxisValue(MotionEventCompat.AXIS_SCROLL) *
                    ViewConfigurationCompat.getScaledVerticalScrollFactor(
                        android.view.ViewConfiguration.get(this), this
                    )
                onBezelRotate(delta)
                true
            } else {
                false
            }
        }
        coreView.requestFocus()

        requestWatchPermissions()
        if (Prefs.isChimeEnabled(this)) {
            HourlyChimeScheduler.scheduleNext(this)
        }
        if (Prefs.isHomeDutyEnabled(this)) {
            WatchDutyService.start(this)
        } else {
            WatchDutyService.stop(this)
        }

        if (Prefs.isHomeDutyEnabled(this) || !VertexAuthClient.hasCredentials(this)) {
            refreshFleet()
        }
        handleIncomingIntent(intent)
    }

    private fun syncKeepScreenOn() {
        val keepOn = coreView.flashlightOn ||
            coreView.coreState == CoreState.LISTENING ||
            coreView.coreState == CoreState.SPEAKING ||
            coreView.coreState == CoreState.ALERT
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onResume() {
        super.onResume()
        coreView.resumeRendering()
        syncKeepScreenOn()
    }

    override fun onPause() {
        coreView.pauseRendering()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(WatchDutyService.ACTION_FLEET_UPDATE)
            addAction(WatchSystemTools.ACTION_FLASHLIGHT)
            addAction(JarvisNotificationListener.ACTION_INCOMING_ANNOUNCE)
            addAction(InstallResultReceiver.ACTION_INSTALL_CONFIRM)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(dutyReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(dutyReceiver, filter)
        }
        coreView.wsOnline = WatchDutyService.isWsConnected || CommanderClient.lastPcReachable
        if (Prefs.isHomeDutyEnabled(this) || !VertexAuthClient.hasCredentials(this)) {
            refreshFleet(force = false)
        }
        prewarmVertexToken()
    }

    private fun cancelInFlightWork() {
        asrSessionSeq++
        activeAgentJob?.cancel()
        activeAgentJob = null
        pendingFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        pendingFallbackRunnable = null
        destroySpeechRecognizer()
        recorder.stop()
        player.stop()
        localSpeaker.stop()
    }

    override fun onStop() {
        try {
            unregisterReceiver(dutyReceiver)
        } catch (_: Throwable) {
        }
        uiHandler.removeCallbacks(fleetReturnRunnable)
        alertCountdownRunnable?.let { uiHandler.removeCallbacks(it) }
        cancelInFlightWork()
        if (coreView.coreState == CoreState.LISTENING || coreView.coreState == CoreState.SPEAKING) {
            coreView.coreState = CoreState.STANDBY
        }
        super.onStop()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        cancelInFlightWork()
        localSpeaker.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action != WatchDutyService.ACTION_TASK_ALERT) return
        val convId = intent.getStringExtra("conv_id").orEmpty()
        val title = intent.getStringExtra("title").orEmpty()
        if (convId.isBlank()) return

        pendingAlertConvId = convId
        focusedConvId = convId
        expectNextStep = false
        coreView.alertTitle = title
        coreView.alertQuestion = "轻触听取汇报"
        coreView.alertCountdownRatio = 1f
        coreView.coreState = CoreState.ALERT
        startAlertVisualCountdown()

        val msg = "先生，${title}已经完成了，轻触表盘即可听取汇报。"
        speakJarvisMp3OrLocal(topHint = "完工提醒 · $title", text = msg, preserveAlertState = true) {
            if (coreView.coreState == CoreState.SPEAKING) {
                coreView.coreState = CoreState.STANDBY
            }
        }
    }

    private fun startAlertVisualCountdown() {
        val startAt = System.currentTimeMillis()
        val durationMs = 12_000L
        alertCountdownRunnable?.let { uiHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                val left = durationMs - (System.currentTimeMillis() - startAt)
                if (coreView.coreState != CoreState.ALERT) return
                if (left <= 0L) {
                    coreView.coreState = CoreState.STANDBY
                    pendingAlertConvId = ""
                    return
                }
                coreView.alertCountdownRatio = (left.toFloat() / durationMs).coerceIn(0f, 1f)
                uiHandler.postDelayed(this, 60L)
            }
        }
        alertCountdownRunnable = r
        uiHandler.post(r)
    }

    private fun setFlashlight(on: Boolean) {
        runOnUiThread {
            coreView.flashlightOn = on
            val lp = window.attributes
            lp.screenBrightness = if (on) 1.0f else -1.0f
            window.attributes = lp
            coreView.invalidate()
        }
    }

    private fun announceIncomingAlert(sender: String, category: String) {
        val line = if (category == "phone") {
            "先生，您有来自${sender}的未接来电。"
        } else {
            "先生，${sender}发来一条微信。"
        }
        val tag = if (category == "phone") "来电提醒" else "微信来信"
        speakJarvisMp3OrLocal(topHint = "$tag · $sender", text = line) {
            if (coreView.coreState == CoreState.SPEAKING) {
                coreView.coreState = CoreState.STANDBY
            }
        }
    }

    private fun speakJarvisMp3OrLocal(
        topHint: String,
        text: String,
        preserveAlertState: Boolean = false,
        onDone: () -> Unit,
    ) {
        activeAgentJob?.cancel()
        activeAgentJob = scope.launch {
            val mp3 = if (VertexAuthClient.hasCredentials(this@MainActivity)) {
                withContext(Dispatchers.IO) {
                    VertexNetworkRouter.acquireSession(this@MainActivity, connectSec = 5L, readSec = 15L, writeSec = 10L).use { netSession ->
                        CloudSpeechClient.synthesizeMp3(this@MainActivity, text, netSession.client)
                    }
                }
            } else {
                null
            }

            if (recorder.isRecording() || coreView.showQuickMenu || coreView.flashlightOn) return@launch
            if (!preserveAlertState) {
                coreView.topHintText = topHint
                coreView.subtitleText = text
                coreView.coreState = CoreState.SPEAKING
            }
            if (mp3 != null) {
                player.playMp3Bytes(
                    this@MainActivity,
                    mp3,
                    onWave = { rms, bands -> coreView.updateSpeakerWave(rms, bands) },
                    onComplete = { runOnUiThread(onDone) },
                )
            } else {
                localSpeaker.speak(
                    text,
                    onWave = { rms, bands -> coreView.updateSpeakerWave(rms, bands) },
                    onComplete = { runOnUiThread(onDone) },
                )
            }
        }
    }

    private fun handleMainTap() {
        vibrateTick()
        uiHandler.removeCallbacks(fleetReturnRunnable)

        if (coreView.flashlightOn) {
            setFlashlight(false)
            return
        }

        when (coreView.coreState) {
            CoreState.LISTENING -> {
                if (asrListening) {
                    asrListening = false
                    runCatching { speechRecognizer?.stopListening() }
                } else {
                    recorder.stop(userInitiated = true)
                }
            }
            CoreState.SPEAKING -> {
                cancelInFlightWork()
                coreView.coreState = CoreState.STANDBY
            }
            CoreState.ALERT -> {
                alertCountdownRunnable?.let { uiHandler.removeCallbacks(it) }
                val targetId = pendingAlertConvId.ifBlank { focusedConvId }
                val targetTitle = coreView.alertTitle.ifBlank { "会话窗口" }
                pendingAlertConvId = ""
                requestManualReport(targetId, targetTitle)
            }
            CoreState.FLEET -> {
                val item = coreView.fleet.getOrNull(coreView.fleetSelectedIdx)
                if (item != null) {
                    focusedConvId = item.convId
                    pendingAlertConvId = ""
                    expectNextStep = false
                    requestManualReport(item.convId, item.title)
                } else {
                    beginRecording()
                }
            }
            CoreState.STANDBY -> {
                beginRecording()
            }
        }
    }

    private fun onBezelRotate(delta: Float) {
        bezelAccum += delta
        if (abs(bezelAccum) < 16f) return
        val dir = if (bezelAccum > 0f) 1 else -1
        bezelAccum = 0f

        if (coreView.showQuickMenu) {
            stepQuickMenu(dir)
            return
        }
        if (recorder.isRecording()) return
        vibrateTick()

        if (coreView.fleet.isNotEmpty()) {
            coreView.fleetSelectedIdx = (coreView.fleetSelectedIdx + dir + coreView.fleet.size) % coreView.fleet.size
        } else {
            refreshFleet(force = false)
        }
        coreView.coreState = CoreState.FLEET
        uiHandler.removeCallbacks(fleetReturnRunnable)
        uiHandler.postDelayed(fleetReturnRunnable, 6500L)
    }

    private fun stepQuickMenu(dir: Int) {
        val count = coreView.quickMenuItems.size
        if (count <= 0) return
        vibrateTick()
        coreView.quickMenuSelectedIdx = (coreView.quickMenuSelectedIdx + dir + count) % count
        coreView.invalidate()
    }

    private fun requestManualReport(convId: String, title: String) {
        cancelInFlightWork()
        coreView.coreState = CoreState.SPEAKING
        coreView.topHintText = "读取『${title.take(10)}』汇报中..."
        coreView.subtitleText = ""

        activeAgentJob = scope.launch {
            val (spoken, mp3) = withContext(Dispatchers.IO) {
                val rep = CommanderClient.fetchSessionReportText(this@MainActivity, convId = convId)
                if (rep == null) {
                    return@withContext ("先生，当前未能连上家里电脑总管。" to null)
                }
                if (!rep.ok) {
                    return@withContext (rep.summaryText.ifBlank { "先生，没有找到该窗口记录。" } to null)
                }
                if (!VertexAuthClient.hasCredentials(this@MainActivity)) {
                    return@withContext ("为您汇报『${rep.title}』：${rep.summaryText}" to null)
                }
                VertexNetworkRouter.acquireSession(this@MainActivity).use { netSession ->
                    val summary = GeminiWatchAgent.summarizeTextWithGemini(
                        this@MainActivity,
                        rep.title.ifBlank { title },
                        rep.rawText.ifBlank { rep.summaryText },
                        netSession,
                    )
                    val audio = CloudSpeechClient.synthesizeMp3(this@MainActivity, summary, netSession.client)
                    summary to audio
                }
            }

            coreView.topHintText = "汇报 · ${title.take(10)}"
            coreView.subtitleText = spoken
            coreView.coreState = CoreState.SPEAKING
            if (mp3 != null) {
                player.playMp3Bytes(
                    this@MainActivity,
                    mp3,
                    onWave = { rms, bands -> coreView.updateSpeakerWave(rms, bands) },
                    onComplete = { runOnUiThread { coreView.coreState = CoreState.STANDBY } },
                )
            } else {
                localSpeaker.speak(
                    spoken,
                    onWave = { rms, bands -> coreView.updateSpeakerWave(rms, bands) },
                    onComplete = { runOnUiThread { coreView.coreState = CoreState.STANDBY } },
                )
            }
        }
    }

    private fun beginRecording(topHint: String = "正在听你说 · 引力收声") {
        if (!hasMicPermission()) {
            requestWatchPermissions()
            return
        }
        player.stop()
        localSpeaker.stop()

        if (Prefs.isFastAsrEnabled(this)) {
            val canOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(this) }.getOrDefault(false) &&
                !onDeviceAsrBroken
            val canSystem = runCatching { SpeechRecognizer.isRecognitionAvailable(this) }.getOrDefault(false) &&
                !systemAsrBroken
            if (canOnDevice || canSystem) {
                beginFastSpeechRecognition(topHint, preferOnDevice = canOnDevice)
                return
            }
        }
        startWavRecorder(topHint)
    }

    private fun destroySpeechRecognizer() {
        asrListening = false
        val rec = speechRecognizer
        speechRecognizer = null
        if (rec != null) {
            runCatching { rec.cancel() }
            runCatching { rec.destroy() }
        }
    }

    private fun beginFastSpeechRecognition(topHint: String, preferOnDevice: Boolean) {
        destroySpeechRecognizer()
        val mySeq = ++asrSessionSeq
        lastPartialText = ""
        asrUsingOnDevice = preferOnDevice

        val sr = runCatching {
            if (preferOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            } else {
                SpeechRecognizer.createSpeechRecognizer(this)
            }
        }.getOrNull()

        if (sr == null) {
            if (preferOnDevice) onDeviceAsrBroken = true else systemAsrBroken = true
            startWavRecorder(topHint)
            return
        }

        speechRecognizer = sr
        coreView.topHintText = if (preferOnDevice) "本地极速听写中 · 轻触结束" else "系统听写分流中 · 轻触结束"
        coreView.subtitleText = if (expectNextStep) "请直接说出下一步指令..." else "说完即刻执行"
        coreView.coreState = CoreState.LISTENING
        asrListening = true

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                if (mySeq != asrSessionSeq) return
                val level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                coreView.updateMicRms(level)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                if (mySeq != asrSessionSeq) return
                coreView.updateMicRms(0f)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (mySeq != asrSessionSeq) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotBlank()) {
                    lastPartialText = partial
                    coreView.subtitleText = partial
                    coreView.invalidate()
                }
            }

            override fun onResults(results: Bundle?) {
                if (mySeq != asrSessionSeq) return
                asrListening = false
                destroySpeechRecognizer()
                val transcript = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                    .ifBlank { lastPartialText.trim() }
                if (transcript.isBlank()) {
                    coreView.coreState = CoreState.STANDBY
                } else {
                    handleFastTranscript(transcript)
                }
            }

            override fun onError(error: Int) {
                if (mySeq != asrSessionSeq) return
                val hadOnDevice = asrUsingOnDevice
                asrListening = false
                destroySpeechRecognizer()
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    val saved = lastPartialText.trim()
                    if (saved.length >= 2) {
                        handleFastTranscript(saved)
                    } else {
                        coreView.coreState = CoreState.STANDBY
                    }
                    return
                }
                if (hadOnDevice) {
                    onDeviceAsrBroken = true
                } else {
                    systemAsrBroken = true
                }
                coreView.coreState = CoreState.STANDBY
                pendingFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
                val r = Runnable {
                    if (mySeq == asrSessionSeq) {
                        startWavRecorder("已切高精度录音 · 请说话")
                    }
                }
                pendingFallbackRunnable = r
                uiHandler.postDelayed(r, 180L)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }
        val started = runCatching {
            sr.startListening(intent)
            true
        }.getOrDefault(false)
        if (!started) {
            destroySpeechRecognizer()
            if (preferOnDevice) onDeviceAsrBroken = true else systemAsrBroken = true
            startWavRecorder(topHint)
        }
    }

    private fun startWavRecorder(topHint: String = "正在听你说 · 引力收声") {
        player.stop()
        localSpeaker.stop()
        coreView.topHintText = topHint
        coreView.subtitleText = if (expectNextStep) "请直接说出下一步指令..." else "长句可自然停顿 · 轻触立刻发"
        coreView.coreState = CoreState.LISTENING

        recorder.start(
            onRms = { rms -> coreView.updateMicRms(rms) },
            onElapsedSec = { sec ->
                runOnUiThread {
                    if (coreView.coreState == CoreState.LISTENING) {
                        val mm = sec / 60
                        val ss = sec % 60
                        coreView.topHintText = String.format("正在听你说 %d:%02d · 轻触发送", mm, ss)
                        coreView.invalidate()
                    }
                }
            },
            onFinished = { wavBytes ->
                runOnUiThread {
                    if (wavBytes == null || wavBytes.isEmpty()) {
                        coreView.coreState = CoreState.STANDBY
                        return@runOnUiThread
                    }
                    uploadVoiceWav(wavBytes)
                }
            },
        )
    }

    private fun handleFastTranscript(transcript: String) {
        activeAgentJob?.cancel()
        coreView.topHintText = "极速分流中..."
        coreView.subtitleText = transcript
        coreView.coreState = CoreState.SPEAKING

        activeAgentJob = scope.launch {
            val fastRes = withContext(Dispatchers.IO) {
                LocalFastRouter.tryHandle(this@MainActivity, transcript)
            }
            if (fastRes.handled) {
                if (fastRes.useCloudTts) {
                    speakJarvisMp3OrLocal(fastRes.topHint, fastRes.speech) {
                        if (coreView.coreState == CoreState.SPEAKING) {
                            coreView.coreState = CoreState.STANDBY
                        }
                    }
                } else {
                    coreView.topHintText = fastRes.topHint
                    coreView.subtitleText = fastRes.speech
                    coreView.coreState = CoreState.SPEAKING
                    localSpeaker.speak(
                        fastRes.speech,
                        onWave = { rms, bands -> coreView.updateSpeakerWave(rms, bands) },
                        onComplete = { runOnUiThread { coreView.coreState = CoreState.STANDBY } },
                    )
                }
            } else {
                runVertexTextAgent(transcript)
            }
        }
    }

    private fun uploadVoiceWav(wavBytes: ByteArray) {
        runVertexAgent(wavBytes)
    }

    private fun runVertexTextAgent(userText: String) {
        if (!VertexAuthClient.hasCredentials(this)) {
            coreView.coreState = CoreState.STANDBY
            Toast.makeText(this, "尚未同步 Vertex 凭证，请长按菜单拉取", Toast.LENGTH_SHORT).show()
            return
        }
        activeAgentJob?.cancel()
        pendingAlertConvId = ""
        expectNextStep = false
        val btPrecheck = VertexNetworkRouter.isBluetoothNetworkAvailable(this)
        coreView.topHintText = if (btPrecheck) "Vertex 文本直连思考中..." else "Vertex 寻找蓝牙通道中..."
        coreView.subtitleText = userText
        coreView.coreState = CoreState.SPEAKING

        activeAgentJob = scope.launch {
            val (reply, ttsMp3) = withContext(Dispatchers.IO) {
                VertexNetworkRouter.acquireSession(this@MainActivity).use { netSession ->
                    runOnUiThread {
                        coreView.topHintText = "Vertex (${netSession.transportLabel}) 思考中..."
                    }
                    val rep = GeminiWatchAgent.processText(this@MainActivity, userText, focusedConvId, netSession)
                    val mp3 = if (rep.ok && !rep.silentNoSpeech && !rep.fastLocalSpeech) {
                        CloudSpeechClient.synthesizeMp3(this@MainActivity, rep.speech, netSession.client)
                    } else {
                        null
                    }
                    rep to mp3
                }
            }
            speakAgentReply(reply, ttsMp3)
        }
    }

    private fun runVertexAgent(wavBytes: ByteArray) {
        if (!VertexAuthClient.hasCredentials(this)) {
            coreView.coreState = CoreState.STANDBY
            Toast.makeText(this, "尚未同步 Vertex 凭证，请长按菜单拉取", Toast.LENGTH_SHORT).show()
            return
        }
        activeAgentJob?.cancel()
        pendingAlertConvId = ""
        expectNextStep = false
        val btPrecheck = VertexNetworkRouter.isBluetoothNetworkAvailable(this)
        coreView.topHintText = if (btPrecheck) "Vertex (手机蓝牙代理) 思考中..." else "Vertex 寻找蓝牙通道中..."
        coreView.subtitleText = ""
        coreView.coreState = CoreState.SPEAKING

        activeAgentJob = scope.launch {
            val (reply, ttsMp3) = withContext(Dispatchers.IO) {
                VertexNetworkRouter.acquireSession(this@MainActivity).use { netSession ->
                    runOnUiThread {
                        coreView.topHintText = "Vertex (${netSession.transportLabel}) 思考中..."
                    }
                    val rep = GeminiWatchAgent.processVoice(this@MainActivity, wavBytes, focusedConvId, netSession)
                    val mp3 = if (rep.ok && !rep.silentNoSpeech && !rep.fastLocalSpeech) {
                        CloudSpeechClient.synthesizeMp3(this@MainActivity, rep.speech, netSession.client)
                    } else {
                        null
                    }
                    rep to mp3
                }
            }
            speakAgentReply(reply, ttsMp3)
        }
    }

    private fun speakAgentReply(reply: AgentReply, ttsMp3: ByteArray?) {
        syncMenuLabels()

        if (reply.silentNoSpeech) {
            coreView.coreState = CoreState.STANDBY
            return
        }

        val tag = if (reply.transportLabel.isNotBlank()) " · ${reply.transportLabel}" else ""
        if (ttsMp3 != null) {
            coreView.topHintText = "Vertex 贾维斯$tag"
            coreView.subtitleText = reply.speech
            coreView.coreState = CoreState.SPEAKING
            player.playMp3Bytes(
                this@MainActivity,
                ttsMp3,
                onWave = { rms, bands -> coreView.updateSpeakerWave(rms, bands) },
                onComplete = { runOnUiThread { coreView.coreState = CoreState.STANDBY } },
            )
        } else {
            coreView.topHintText = if (reply.ok) "Vertex 贾维斯$tag" else "Vertex 异常$tag"
            coreView.subtitleText = reply.speech
            coreView.coreState = CoreState.SPEAKING
            localSpeaker.speak(
                reply.speech,
                onWave = { rms, bands -> coreView.updateSpeakerWave(rms, bands) },
                onComplete = { runOnUiThread { coreView.coreState = CoreState.STANDBY } },
            )
        }
    }

    private fun handleServerVoiceResult(res: VoiceResponse) {
        if (res.fleet.isNotEmpty()) {
            coreView.runningCount = res.runningCount
            coreView.totalCount = res.fleet.size
            coreView.fleet = res.fleet
        }
        if (res.focusConvId.isNotBlank()) {
            focusedConvId = res.focusConvId
        }
        pendingAlertConvId = ""
        expectNextStep = res.autoListen

        if (res.intent == "request_watch_memo_sync") {
            syncLocalMemosToPc(targetHint = res.transcript)
            return
        }

        scope.launch {
            val wav = withContext(Dispatchers.IO) {
                CommanderClient.fetchAudioBytes(this@MainActivity, res.audioUrl)
            }
            if (wav != null) {
                playJarvisResponse(
                    wav,
                    topHint = "贾维斯 · ${res.intent}",
                    subtitle = res.speech,
                ) {
                    if (res.autoListen) {
                        beginRecording(topHint = "请继续说下一步指令...")
                    } else {
                        coreView.coreState = CoreState.STANDBY
                    }
                }
            } else {
                coreView.coreState = CoreState.STANDBY
            }
        }
    }

    private fun syncLocalMemosToPc(targetHint: String) {
        val pending = WatchMemoStore.listUnsynced(this)
        coreView.topHintText = "正在同步手表备忘录..."
        coreView.subtitleText = if (pending.isEmpty()) "无待同步记录" else "共 ${pending.size} 条"
        scope.launch {
            val syncRes = withContext(Dispatchers.IO) {
                CommanderClient.syncMemosToPc(this@MainActivity, pending, targetHint, focusedConvId)
            }
            if (syncRes == null) {
                coreView.coreState = CoreState.STANDBY
                Toast.makeText(this@MainActivity, "同步备忘录失败：未连上电脑总管", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (syncRes.ok && syncRes.syncedCount > 0) {
                WatchMemoStore.markSynced(this@MainActivity, pending.map { it.id })
                syncMenuLabels()
            }
            if (syncRes.focusConvId.isNotBlank()) {
                focusedConvId = syncRes.focusConvId
            }
            val wav = withContext(Dispatchers.IO) {
                CommanderClient.fetchAudioBytes(this@MainActivity, syncRes.audioUrl)
            }
            if (wav != null) {
                playJarvisResponse(
                    wav,
                    topHint = "备忘录已同步",
                    subtitle = syncRes.speech,
                ) {
                    coreView.coreState = CoreState.STANDBY
                }
            } else {
                coreView.coreState = CoreState.STANDBY
                Toast.makeText(this@MainActivity, syncRes.speech, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun playJarvisResponse(
        wavBytes: ByteArray,
        topHint: String,
        subtitle: String,
        onDone: () -> Unit,
    ) {
        coreView.topHintText = topHint
        coreView.subtitleText = subtitle
        coreView.coreState = CoreState.SPEAKING
        player.playWavBytes(
            wavBytes,
            onWave = { rms, bands -> coreView.updateSpeakerWave(rms, bands) },
            onComplete = { runOnUiThread(onDone) },
        )
    }

    private fun refreshFleet(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastFleetRefreshMs) < 15_000L) return
        lastFleetRefreshMs = now
        scope.launch {
            val res = withContext(Dispatchers.IO) { CommanderClient.fetchFleet(this@MainActivity) }
            if (res != null) {
                coreView.runningCount = res.first
                coreView.totalCount = res.second.size
                coreView.fleet = res.second
                coreView.wsOnline = true
                if (!VertexAuthClient.hasCredentials(this@MainActivity)) {
                    pullVertexProvision(showToastIfMissing = false)
                }
            } else {
                coreView.wsOnline = WatchDutyService.isWsConnected || CommanderClient.lastPcReachable
            }
        }
    }

    private fun pullVertexProvision(showToastIfMissing: Boolean) {
        scope.launch {
            val prov = withContext(Dispatchers.IO) { CommanderClient.fetchVertexProvision(this@MainActivity) }
            if (prov == null) {
                if (showToastIfMissing) {
                    Toast.makeText(this@MainActivity, "未连上电脑总管，无法拉取凭证", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            if (!prov.configured || prov.saJson.isBlank()) {
                if (showToastIfMissing) {
                    Toast.makeText(this@MainActivity, "电脑端尚未放入 vertex_sa.local.json", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val saved = withContext(Dispatchers.IO) {
                val r = VertexAuthClient.saveCredentials(this@MainActivity, prov.saJson)
                if (r.isSuccess) {
                    Prefs.setVertexLocation(this@MainActivity, prov.location)
                    Prefs.setVertexFallbackLocation(this@MainActivity, prov.fallbackLocation)
                    Prefs.setVertexModel(this@MainActivity, prov.model)
                    Prefs.setVertexTtsVoice(this@MainActivity, prov.ttsVoice)
                }
                r
            }
            syncMenuLabels()
            if (saved.isSuccess) {
                Toast.makeText(this@MainActivity, "Vertex 凭证已安全写入手表 (${saved.getOrNull()})", Toast.LENGTH_SHORT).show()
            } else if (showToastIfMissing) {
                Toast.makeText(this@MainActivity, "凭证校验失败：${saved.exceptionOrNull()?.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun prewarmVertexToken() {
        if (!VertexAuthClient.hasCredentials(this)) return
        scope.launch(Dispatchers.IO) {
            VertexAuthClient.getAccessToken(this@MainActivity)
        }
    }

    private fun checkAndSelfUpdate() {
        if (otaInProgress) {
            Toast.makeText(this, "正在检查或下载更新，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        otaInProgress = true
        coreView.topHintText = "正在检查电脑端更新..."
        coreView.subtitleText = "当前版本 v${BuildConfig.VERSION_NAME}"
        coreView.coreState = CoreState.SPEAKING
        scope.launch {
            try {
                val info = withContext(Dispatchers.IO) { WatchSelfUpdater.fetchApkInfo(this@MainActivity) }
                if (info == null) {
                    coreView.coreState = CoreState.STANDBY
                    Toast.makeText(this@MainActivity, "未连上电脑总管 (8792)", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                if (!info.available) {
                    coreView.coreState = CoreState.STANDBY
                    Toast.makeText(this@MainActivity, "电脑 releases 目录暂无安装包", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                if (info.versionCode <= BuildConfig.VERSION_CODE) {
                    coreView.coreState = CoreState.STANDBY
                    Toast.makeText(this@MainActivity, "已是最新版本 v${BuildConfig.VERSION_NAME}", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                coreView.topHintText = "发现新版本 v${info.versionName}"
                coreView.subtitleText = "准备传输 (${info.sizeBytes / 1024 / 1024} MB)..."
                val res = withContext(Dispatchers.IO) {
                    WatchSelfUpdater.downloadAndInstall(
                        this@MainActivity,
                        expectedSha256 = info.sha256,
                        expectedSizeBytes = info.sizeBytes,
                    ) { pct ->
                        runOnUiThread {
                            coreView.subtitleText = "蓝牙/局域网下载中 $pct%"
                            coreView.invalidate()
                        }
                    }
                }
                coreView.coreState = CoreState.STANDBY
                val msg = res.getOrElse { "更新失败: ${it.message ?: "unknown"}" }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            } finally {
                otaInProgress = false
            }
        }
    }

    private fun executeQuickMenuItem(index: Int) {
        vibrateTick()
        when (index) {
            0 -> {
                val next = !Prefs.isWechatAnnounceEnabled(this)
                Prefs.setWechatAnnounceEnabled(this, next)
                syncMenuLabels()
                if (next && !JarvisNotificationListener.isEnabled(this)) {
                    coreView.showQuickMenu = false
                    val res = WatchSystemTools.controlDisplayAndMedia(this, "open_app", "notif_settings")
                    val tip = res.optString("speech").ifBlank { res.optString("opened_label") }
                        .ifBlank { "请打开通知权限以接收微信与来电播报" }
                    Toast.makeText(this, tip, Toast.LENGTH_LONG).show()
                }
            }
            1 -> {
                val next = !Prefs.isFastAsrEnabled(this)
                Prefs.setFastAsrEnabled(this, next)
                if (next) {
                    onDeviceAsrBroken = false
                    systemAsrBroken = false
                }
                syncMenuLabels()
            }
            2 -> {
                val next = !Prefs.isHomeDutyEnabled(this)
                Prefs.setHomeDutyEnabled(this, next)
                if (next) WatchDutyService.start(this) else WatchDutyService.stop(this)
                syncMenuLabels()
            }
            3 -> {
                val next = !Prefs.isChimeEnabled(this)
                Prefs.setChimeEnabled(this, next)
                if (next) HourlyChimeScheduler.scheduleNext(this) else HourlyChimeScheduler.cancel(this)
                syncMenuLabels()
            }
            4 -> {
                coreView.showQuickMenu = false
                val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val resId = HourlyChimeScheduler.rawResIdForHour(this, hour)
                if (resId != 0) {
                    coreView.topHintText = "离线整点报时试听"
                    coreView.subtitleText = "${hour}点整播报中..."
                    coreView.coreState = CoreState.SPEAKING
                    player.playRawMp3(this, resId) {
                        runOnUiThread { coreView.coreState = CoreState.STANDBY }
                    }
                }
            }
            5 -> {
                coreView.showQuickMenu = false
                pullVertexProvision(showToastIfMissing = true)
            }
            6 -> {
                coreView.showQuickMenu = false
                checkAndSelfUpdate()
            }
            else -> {
                coreView.showQuickMenu = false
            }
        }
        coreView.invalidate()
    }

    private fun syncMenuLabels() {
        val wechatOn = Prefs.isWechatAnnounceEnabled(this)
        val fastOn = Prefs.isFastAsrEnabled(this)
        val hasCreds = VertexAuthClient.hasCredentials(this)
        val dutyOn = Prefs.isHomeDutyEnabled(this)
        val chimeOn = Prefs.isChimeEnabled(this)
        coreView.brainModeTag = "unified"
        coreView.vertexReady = hasCreds
        coreView.localMemoCount = WatchMemoStore.countUnsynced(this)

        coreView.brainLabel = "统一大脑：Vertex"
        coreView.vertexSyncLabel = if (hasCreds) "更新 Vertex 凭证" else "拉取 Vertex 凭证"
        coreView.homeDutyLabel = if (dutyOn) "电脑提醒：开" else "电脑提醒：关"
        coreView.chimeLabel = if (chimeOn) "报时：开" else "报时：关"

        coreView.quickMenuItems = listOf(
            QuickMenuItem(if (wechatOn) "微信轻声报信：开" else "微信轻声报信：关", "仅报发信人 · 不自动念正文"),
            QuickMenuItem(if (fastOn) "极速本地分流：开" else "极速本地分流：关", "手表指令零云端秒执行"),
            QuickMenuItem(if (dutyOn) "电脑完工提醒：开" else "电脑完工提醒：关", "默认关更省电 · 按需直连电脑"),
            QuickMenuItem(if (chimeOn) "整点报时：开" else "整点报时：关", "01:00–07:00 自动静默"),
            QuickMenuItem("试听整点报时", "离线神经男声"),
            QuickMenuItem(if (hasCreds) "同步 Vertex 凭证" else "拉取 Vertex 凭证", if (hasCreds) "已就绪 · 点此更新" else "从电脑端导入密钥"),
            QuickMenuItem("检查更新软件", "当前 v${BuildConfig.VERSION_NAME} · 蓝牙自更新"),
            QuickMenuItem("返回主表盘", "退出设置菜单"),
        )
        coreView.invalidate()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestWatchPermissions() {
        val needed = mutableListOf<String>()
        if (!hasMicPermission()) needed.add(Manifest.permission.RECORD_AUDIO)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_CONTACTS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CALL_PHONE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 901)
        }
    }

    private fun vibrateTick() {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        } catch (_: Throwable) {
        }
    }
}
