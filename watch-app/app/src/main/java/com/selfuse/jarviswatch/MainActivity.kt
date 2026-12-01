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
import com.selfuse.jarviswatch.agent.CloudSpeechClient
import com.selfuse.jarviswatch.agent.GeminiWatchAgent
import com.selfuse.jarviswatch.agent.LocalFallbackSpeaker
import com.selfuse.jarviswatch.agent.VertexAuthClient
import com.selfuse.jarviswatch.agent.VertexNetworkRouter
import com.selfuse.jarviswatch.agent.WatchMemoStore
import com.selfuse.jarviswatch.audio.AudioWavePlayer
import com.selfuse.jarviswatch.audio.VoiceRecorder
import com.selfuse.jarviswatch.chime.HourlyChimeScheduler
import com.selfuse.jarviswatch.net.CommanderClient
import com.selfuse.jarviswatch.net.VoiceResponse
import com.selfuse.jarviswatch.service.WatchDutyService
import com.selfuse.jarviswatch.ui.CoreState
import com.selfuse.jarviswatch.ui.JarvisLivingCoreView
import com.selfuse.jarviswatch.ui.QuickMenuItem
import com.selfuse.jarviswatch.update.WatchSelfUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

    private var alertCountdownRunnable: Runnable? = null
    private val fleetReturnRunnable = Runnable {
        if (coreView.coreState == CoreState.FLEET) {
            coreView.coreState = CoreState.STANDBY
        }
    }

    private val dutyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == WatchDutyService.ACTION_FLEET_UPDATE) {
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
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        coreView = JarvisLivingCoreView(this)
        setContentView(coreView)
        syncMenuLabels()

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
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
        }

        refreshFleet()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(WatchDutyService.ACTION_FLEET_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(dutyReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(dutyReceiver, filter)
        }
        coreView.wsOnline = WatchDutyService.isWsConnected
        refreshFleet()
        prewarmVertexToken()
    }

    override fun onStop() {
        try {
            unregisterReceiver(dutyReceiver)
        } catch (_: Throwable) {
        }
        super.onStop()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        recorder.stop()
        player.stop()
        localSpeaker.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action != WatchDutyService.ACTION_TASK_ALERT) return
        val convId = intent.getStringExtra("conv_id").orEmpty()
        val title = intent.getStringExtra("title").orEmpty()
        val audioUrl = intent.getStringExtra("audio_url").orEmpty()
        if (convId.isBlank()) return

        pendingAlertConvId = convId
        focusedConvId = convId
        expectNextStep = false
        coreView.alertTitle = title
        coreView.alertQuestion = "要听详细汇报吗？"
        coreView.alertCountdownRatio = 1f
        coreView.coreState = CoreState.ALERT

        scope.launch {
            val wav = withContext(Dispatchers.IO) { CommanderClient.fetchAudioBytes(this@MainActivity, audioUrl) }
            if (wav != null) {
                playJarvisResponse(wav, topHint = "完工提醒 · $title", subtitle = "要听详细汇报吗？") {
                    startAlertAutoListenWindow()
                }
            } else {
                startAlertAutoListenWindow()
            }
        }
    }

    private fun startAlertAutoListenWindow() {
        val startAt = System.currentTimeMillis()
        val durationMs = 8000L
        alertCountdownRunnable?.let { uiHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                val left = durationMs - (System.currentTimeMillis() - startAt)
                if (coreView.coreState != CoreState.ALERT && coreView.coreState != CoreState.LISTENING) return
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

        // Immediately listen for 8s so user can say "要" / "不要" hands-free!
        beginRecording(topHint = "8s 内请说“要”或“不用”")
    }

    private fun handleMainTap() {
        vibrateTick()
        uiHandler.removeCallbacks(fleetReturnRunnable)

        when (coreView.coreState) {
            CoreState.LISTENING -> {
                recorder.stop(userInitiated = true)
            }
            CoreState.SPEAKING -> {
                player.stop()
                localSpeaker.stop()
                coreView.coreState = CoreState.STANDBY
            }
            CoreState.ALERT -> {
                // Tap while on alert -> dismiss gently back to standby
                alertCountdownRunnable?.let { uiHandler.removeCallbacks(it) }
                recorder.stop()
                pendingAlertConvId = ""
                coreView.coreState = CoreState.STANDBY
                scope.launch(Dispatchers.IO) { CommanderClient.sendAction(this@MainActivity, "dismiss") }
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
        coreView.coreState = CoreState.SPEAKING
        coreView.topHintText = "读取『${title.take(10)}』汇报中..."
        coreView.subtitleText = ""

        scope.launch {
            val res = withContext(Dispatchers.IO) {
                CommanderClient.sendAction(this@MainActivity, "report", convId = convId)
            }
            if (res == null) {
                coreView.coreState = CoreState.STANDBY
                Toast.makeText(this@MainActivity, "未能连接电脑总管", Toast.LENGTH_SHORT).show()
                return@launch
            }
            handleServerVoiceResult(res)
        }
    }

    private fun beginRecording(topHint: String = "正在听你说 · 引力收声") {
        if (!hasMicPermission()) {
            requestWatchPermissions()
            return
        }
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

    private fun uploadVoiceWav(wavBytes: ByteArray) {
        val brainMode = Prefs.getBrainMode(this)
        if (brainMode == Prefs.BRAIN_VERTEX) {
            runVertexAgent(wavBytes)
            return
        }

        coreView.topHintText = "RTX 4060 Ti 极速解码中..."
        coreView.subtitleText = ""
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                CommanderClient.sendVoiceWav(
                    this@MainActivity,
                    wavBytes,
                    focusConvId = focusedConvId,
                    pendingAlertId = pendingAlertConvId,
                    expectNextStep = expectNextStep,
                )
            }
            if (res == null) {
                if (brainMode == Prefs.BRAIN_AUTO && VertexAuthClient.hasCredentials(this@MainActivity)) {
                    runVertexAgent(wavBytes)
                } else {
                    coreView.coreState = CoreState.STANDBY
                    val msg = if (brainMode == Prefs.BRAIN_HOME) {
                        "仅家总管模式：未连上电脑"
                    } else {
                        "未连家网，且未同步 Vertex 凭证"
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            handleServerVoiceResult(res)
        }
    }

    private fun runVertexAgent(wavBytes: ByteArray) {
        if (!VertexAuthClient.hasCredentials(this)) {
            coreView.coreState = CoreState.STANDBY
            Toast.makeText(this, "尚未同步 Vertex 凭证，请在家长按菜单拉取", Toast.LENGTH_SHORT).show()
            return
        }
        pendingAlertConvId = ""
        expectNextStep = false
        val btPrecheck = VertexNetworkRouter.isBluetoothNetworkAvailable(this)
        coreView.topHintText = if (btPrecheck) "Vertex (手机蓝牙代理) 思考中..." else "Vertex 寻找蓝牙通道中..."
        coreView.subtitleText = ""

        scope.launch {
            val (reply, ttsMp3) = withContext(Dispatchers.IO) {
                VertexNetworkRouter.acquireSession(this@MainActivity).use { netSession ->
                    runOnUiThread {
                        coreView.topHintText = "Vertex (${netSession.transportLabel}) 思考中..."
                    }
                    val rep = GeminiWatchAgent.processVoice(this@MainActivity, wavBytes, focusedConvId, netSession)
                    // Download compact MP3 (5x-10x smaller than WAV) only when Vertex succeeded
                    val mp3 = if (rep.ok) {
                        CloudSpeechClient.synthesizeMp3(this@MainActivity, rep.speech, netSession.client)
                    } else {
                        null
                    }
                    rep to mp3
                }
            }
            syncMenuLabels()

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

    private fun refreshFleet() {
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
                coreView.wsOnline = WatchDutyService.isWsConnected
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
        coreView.topHintText = "正在检查电脑端更新..."
        coreView.subtitleText = "当前版本 v${BuildConfig.VERSION_NAME}"
        coreView.coreState = CoreState.SPEAKING
        scope.launch {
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
                WatchSelfUpdater.downloadAndInstall(this@MainActivity) { pct ->
                    runOnUiThread {
                        coreView.subtitleText = "蓝牙/局域网下载中 $pct%"
                        coreView.invalidate()
                    }
                }
            }
            coreView.coreState = CoreState.STANDBY
            val msg = res.getOrElse { "更新失败: ${it.message ?: "unknown"}" }
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun executeQuickMenuItem(index: Int) {
        vibrateTick()
        when (index) {
            0 -> {
                val next = when (Prefs.getBrainMode(this)) {
                    Prefs.BRAIN_AUTO -> Prefs.BRAIN_VERTEX
                    Prefs.BRAIN_VERTEX -> Prefs.BRAIN_HOME
                    else -> Prefs.BRAIN_AUTO
                }
                Prefs.setBrainMode(this, next)
                syncMenuLabels()
                if (next == Prefs.BRAIN_VERTEX) {
                    if (!VertexAuthClient.hasCredentials(this)) {
                        Toast.makeText(this, "尚未同步 Vertex 凭证，请旋至第5项同步", Toast.LENGTH_SHORT).show()
                    } else {
                        prewarmVertexToken()
                    }
                }
            }
            1 -> {
                val next = !Prefs.isHomeDutyEnabled(this)
                Prefs.setHomeDutyEnabled(this, next)
                if (next) WatchDutyService.start(this) else WatchDutyService.stop(this)
                syncMenuLabels()
            }
            2 -> {
                val next = !Prefs.isChimeEnabled(this)
                Prefs.setChimeEnabled(this, next)
                if (next) HourlyChimeScheduler.scheduleNext(this) else HourlyChimeScheduler.cancel(this)
                syncMenuLabels()
            }
            3 -> {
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
            4 -> {
                coreView.showQuickMenu = false
                pullVertexProvision(showToastIfMissing = true)
            }
            5 -> {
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
        val mode = Prefs.getBrainMode(this)
        val hasCreds = VertexAuthClient.hasCredentials(this)
        val dutyOn = Prefs.isHomeDutyEnabled(this)
        val chimeOn = Prefs.isChimeEnabled(this)
        coreView.brainModeTag = mode
        coreView.vertexReady = hasCreds
        coreView.localMemoCount = WatchMemoStore.countUnsynced(this)

        val brainTitle = when (mode) {
            Prefs.BRAIN_VERTEX -> "仅 Vertex 独立"
            Prefs.BRAIN_HOME -> "仅家总管"
            else -> "自动双脑"
        }
        val brainSub = when (mode) {
            Prefs.BRAIN_VERTEX -> "走手机蓝牙代理"
            Prefs.BRAIN_HOME -> "只连家里电脑总管"
            else -> "在家总管 · 出门 Vertex"
        }
        coreView.brainLabel = "大脑：$brainTitle"
        coreView.vertexSyncLabel = if (hasCreds) "更新 Vertex 凭证" else "拉取 Vertex 凭证"
        coreView.homeDutyLabel = if (dutyOn) "值守：开启" else "值守：关闭"
        coreView.chimeLabel = if (chimeOn) "报时：开启" else "报时：关闭"

        coreView.quickMenuItems = listOf(
            QuickMenuItem(brainTitle, brainSub),
            QuickMenuItem(if (dutyOn) "在家值守：开" else "在家值守：关", "桌面实时通知通道"),
            QuickMenuItem(if (chimeOn) "整点报时：开" else "整点报时：关", "01:00–07:00 自动静默"),
            QuickMenuItem("试听整点报时", "离线神经男声"),
            QuickMenuItem(if (hasCreds) "同步 Vertex 凭证" else "拉取 Vertex 凭证", if (hasCreds) "已就绪 · 点此更新" else "从电脑端导入密钥"),
            QuickMenuItem("检查更新软件", "当前 v${BuildConfig.VERSION_NAME} · 免 Wi-Fi 升级"),
            QuickMenuItem("返回主表盘", "退出设置菜单"),
        )
        coreView.invalidate()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestWatchPermissions() {
        val needed = mutableListOf<String>()
        if (!hasMicPermission()) needed.add(Manifest.permission.RECORD_AUDIO)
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
