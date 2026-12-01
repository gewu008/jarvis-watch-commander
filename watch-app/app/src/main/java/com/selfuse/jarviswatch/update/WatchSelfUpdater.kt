package com.selfuse.jarviswatch.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.selfuse.jarviswatch.Prefs
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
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
        .build()

    fun fetchApkInfo(ctx: Context): ApkUpdateInfo? {
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/apk/info")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())
                if (!obj.optBoolean("available", false)) {
                    return ApkUpdateInfo(available = false)
                }
                ApkUpdateInfo(
                    available = true,
                    sizeBytes = obj.optLong("size_bytes", 0L),
                    versionCode = obj.optInt("version_code", 0),
                    versionName = obj.optString("version_name", ""),
                    sha256 = obj.optString("sha256", ""),
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun downloadAndInstall(
        ctx: Context,
        onProgress: (Int) -> Unit,
    ): Result<String> {
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/apk/latest")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .get()
            .build()

        var session: PackageInstaller.Session? = null
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(IllegalStateException("下载更新包失败 HTTP ${resp.code}"))
                }
                val body = resp.body ?: return Result.failure(IllegalStateException("更新包响应为空"))
                val total = body.contentLength()

                val installer = ctx.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                val sessionId = installer.createSession(params)
                session = installer.openSession(sessionId)

                session!!.openWrite("jarvis_update.apk", 0L, if (total > 0L) total else -1L).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(16 * 1024)
                        var copied = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                            if (total > 0L) {
                                val pct = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                    }
                    session!!.fsync(out)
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
                Result.success("已提交系统安装，请留意手表确认提示")
            }
        } catch (t: Throwable) {
            runCatching { session?.abandon() }
            Result.failure(t)
        }
    }
}
