package com.selfuse.jarviswatch.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.selfuse.jarviswatch.Prefs
import com.selfuse.jarviswatch.agent.VertexNetworkRouter
import com.selfuse.jarviswatch.net.CommanderClient
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ApkUpdateInfo(
    val available: Boolean,
    val sizeBytes: Long = 0L,
    val versionCode: Int = 0,
    val versionName: String = "",
    val sha256: String = "",
)

object WatchSelfUpdater {
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .build()

    fun fetchApkInfo(ctx: Context): ApkUpdateInfo? {
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/apk/info")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .get()
            .build()
        return CommanderClient.executeWithTransportFallback(ctx, connectSec = 3L, readSec = 10L, writeSec = 10L) { client ->
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val obj = JSONObject(resp.body?.string().orEmpty())
                if (!obj.optBoolean("available", false)) {
                    return@use ApkUpdateInfo(available = false)
                }
                ApkUpdateInfo(
                    available = true,
                    sizeBytes = obj.optLong("size_bytes", 0L),
                    versionCode = obj.optInt("version_code", 0),
                    versionName = obj.optString("version_name", ""),
                    sha256 = obj.optString("sha256", ""),
                )
            }
        }
    }

    fun downloadAndInstall(
        ctx: Context,
        expectedSha256: String = "",
        expectedSizeBytes: Long = 0L,
        onProgress: (Int) -> Unit,
    ): Result<String> {
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/apk/latest")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .get()
            .build()

        val tryBtFirst = CommanderClient.preferBluetoothForPc
        val firstRes = tryDownloadWithClient(ctx, req, expectedSha256, expectedSizeBytes, useBluetooth = tryBtFirst, onProgress)
        if (firstRes.isSuccess) return firstRes

        val secondRes = tryDownloadWithClient(ctx, req, expectedSha256, expectedSizeBytes, useBluetooth = !tryBtFirst, onProgress)
        return if (secondRes.isSuccess) secondRes else firstRes
    }

    private fun tryDownloadWithClient(
        ctx: Context,
        req: Request,
        expectedSha256: String,
        expectedSizeBytes: Long,
        useBluetooth: Boolean,
        onProgress: (Int) -> Unit,
    ): Result<String> {
        var session: PackageInstaller.Session? = null
        return try {
            val client = if (useBluetooth) {
                VertexNetworkRouter.acquireSession(ctx, connectSec = 4L, readSec = 120L, writeSec = 15L).use { sess ->
                    if (!sess.usingBluetooth) {
                        return Result.failure(IllegalStateException("蓝牙伴侣通道未就绪"))
                    }
                    sess.client.newBuilder()
                        .callTimeout(180, TimeUnit.SECONDS)
                        .build()
                }
            } else {
                http
            }

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(IllegalStateException("下载更新包失败 HTTP ${resp.code}"))
                }
                val body = resp.body ?: return Result.failure(IllegalStateException("更新包响应为空"))
                val contentLen = body.contentLength()
                val expectedLen = if (contentLen > 0L) contentLen else expectedSizeBytes

                val installer = ctx.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                val sessionId = installer.createSession(params)
                session = installer.openSession(sessionId)

                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                session!!.openWrite("jarvis_update.apk", 0L, if (expectedLen > 0L) expectedLen else -1L).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(16 * 1024)
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            copied += n
                            if (expectedLen > 0L) {
                                val pct = ((copied * 100L) / expectedLen).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                    }
                    session!!.fsync(out)
                }

                if (copied <= 0L) {
                    runCatching { session?.abandon() }
                    return Result.failure(IllegalStateException("更新包下载为空"))
                }
                if (contentLen > 0L && copied != contentLen) {
                    runCatching { session?.abandon() }
                    return Result.failure(IllegalStateException("安装包下载不完整 ($copied/$contentLen)"))
                }
                if (expectedSizeBytes > 0L && copied != expectedSizeBytes) {
                    runCatching { session?.abandon() }
                    return Result.failure(IllegalStateException("安装包大小不匹配 ($copied/$expectedSizeBytes)"))
                }
                if (expectedSha256.isNotBlank()) {
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
                        runCatching { session?.abandon() }
                        return Result.failure(IllegalStateException("安装包 SHA-256 校验失败"))
                    }
                }

                val statusIntent = Intent(ctx, InstallResultReceiver::class.java)
                val pi = PendingIntent.getBroadcast(
                    ctx,
                    sessionId,
                    statusIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session!!.commit(pi.intentSender)
                session = null
                Result.success("校验通过并已提交安装，请在手表弹框点击确认")
            }
        } catch (t: Throwable) {
            runCatching { session?.abandon() }
            Result.failure(t)
        }
    }
}
