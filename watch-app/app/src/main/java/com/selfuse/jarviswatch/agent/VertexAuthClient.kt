package com.selfuse.jarviswatch.agent

import android.content.Context
import android.util.Base64
import okhttp3.FormBody
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.TimeUnit

data class ServiceAccountInfo(
    val projectId: String,
    val clientEmail: String,
    val privateKeyPem: String,
    val privateKeyId: String,
    val tokenUri: String,
)

object VertexAuthClient {
    private const val SA_FILE_NAME = "vertex_sa.json"
    private const val DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"
    private const val SCOPE_CLOUD_PLATFORM = "https://www.googleapis.com/auth/cloud-platform"

    @Volatile
    private var cachedToken: String = ""

    @Volatile
    private var cachedExpireAtMs: Long = 0L

    @Volatile
    private var cachedProjectId: String = ""

    @Volatile
    private var cachedHasCreds: Boolean? = null

    private fun saFile(ctx: Context): File = File(ctx.filesDir, SA_FILE_NAME)

    @Synchronized
    fun hasCredentials(ctx: Context): Boolean {
        cachedHasCreds?.let { return it }
        val f = saFile(ctx)
        val ok = f.isFile && f.length() >= 100L && parseServiceAccount(f.readText(Charsets.UTF_8)) != null
        cachedHasCreds = ok
        return ok
    }

    @Synchronized
    fun getProjectId(ctx: Context): String {
        if (cachedProjectId.isNotBlank()) return cachedProjectId
        val f = saFile(ctx)
        if (!f.isFile) return ""
        val info = parseServiceAccount(runCatching { f.readText(Charsets.UTF_8) }.getOrNull().orEmpty())
        if (info != null) {
            cachedProjectId = info.projectId
        }
        return cachedProjectId
    }

    @Synchronized
    fun saveCredentials(ctx: Context, rawJson: String): Result<String> {
        val info = parseServiceAccount(rawJson)
            ?: return Result.failure(IllegalArgumentException("Service Account JSON 缺少必要字段"))
        return try {
            // Verify the RSA private key can actually be parsed before persisting
            decodePrivateKey(info.privateKeyPem)
            ctx.openFileOutput(SA_FILE_NAME, Context.MODE_PRIVATE).use { fos ->
                fos.write(rawJson.toByteArray(Charsets.UTF_8))
            }
            cachedToken = ""
            cachedExpireAtMs = 0L
            cachedProjectId = info.projectId
            cachedHasCreds = true
            Result.success(info.projectId)
        } catch (t: Throwable) {
            Result.failure(IllegalArgumentException("RSA 私钥格式解析失败: ${t.message ?: "unknown"}"))
        }
    }

    @Synchronized
    fun clearCredentials(ctx: Context) {
        cachedToken = ""
        cachedExpireAtMs = 0L
        cachedProjectId = ""
        cachedHasCreds = false
        runCatching { saFile(ctx).delete() }
    }

    @Synchronized
    fun getAccessToken(ctx: Context, client: OkHttpClient? = null): Result<String> {
        val nowMs = System.currentTimeMillis()
        // 5-minute safety margin before token expiration
        if (cachedToken.isNotBlank() && nowMs < cachedExpireAtMs - 300_000L) {
            return Result.success(cachedToken)
        }

        val f = saFile(ctx)
        if (!f.isFile) {
            return Result.failure(IllegalStateException("尚未配置 GCP Vertex 凭证"))
        }
        val info = parseServiceAccount(runCatching { f.readText(Charsets.UTF_8) }.getOrNull().orEmpty())
            ?: return Result.failure(IllegalStateException("本地 Vertex 凭证已损坏"))
        cachedProjectId = info.projectId

        if (client == null) {
            return VertexNetworkRouter.acquireSession(ctx, connectSec = 5L, readSec = 15L, writeSec = 10L).use { sess ->
                exchangeToken(info, sess.client)
            }
        }
        return exchangeToken(info, client)
    }

    private fun exchangeToken(info: ServiceAccountInfo, httpClient: OkHttpClient): Result<String> {
        return try {
            val assertion = buildSignedJwt(info)
            val form = FormBody.Builder()
                .add("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
                .add("assertion", assertion)
                .build()
            val req = okhttp3.Request.Builder()
                .url(info.tokenUri)
                .post(form)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errObj = runCatching { JSONObject(bodyStr) }.getOrNull()
                    val desc = errObj?.optString("error_description").orEmpty()
                        .ifBlank { errObj?.optString("error").orEmpty() }
                        .ifBlank { "HTTP ${resp.code}" }
                    return Result.failure(IllegalStateException("OAuth2 换取令牌失败: $desc"))
                }
                val json = JSONObject(bodyStr)
                val token = json.optString("access_token").trim()
                val expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(300L)
                if (token.isBlank()) {
                    return Result.failure(IllegalStateException("OAuth2 返回空 access_token"))
                }
                cachedToken = token
                cachedExpireAtMs = System.currentTimeMillis() + expiresIn * 1000L
                Result.success(token)
            }
        } catch (_: SocketTimeoutException) {
            Result.failure(IllegalStateException("连接谷歌认证超时，请确认手机代理已开启且未绕过穿戴与Play服务"))
        } catch (_: ConnectException) {
            Result.failure(IllegalStateException("无法连接谷歌认证服务，请确认手机蓝牙代理在线"))
        } catch (_: UnknownHostException) {
            Result.failure(IllegalStateException("无法解析谷歌域名，请检查手机蓝牙代理网络"))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun parseServiceAccount(rawJson: String): ServiceAccountInfo? {
        if (rawJson.isBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val projectId = obj.optString("project_id").trim()
            val clientEmail = obj.optString("client_email").trim()
            val privateKeyPem = obj.optString("private_key").trim()
            val privateKeyId = obj.optString("private_key_id").trim()
            val rawUri = obj.optString("token_uri").trim().ifBlank { DEFAULT_TOKEN_URI }
            val parsedUri = runCatching { java.net.URI(rawUri) }.getOrNull()
            val host = parsedUri?.host?.lowercase().orEmpty()
            val validTokenUri = parsedUri != null &&
                parsedUri.scheme.equals("https", ignoreCase = true) &&
                (host == "oauth2.googleapis.com" || host.endsWith(".googleapis.com"))
            val tokenUri = if (validTokenUri) rawUri else DEFAULT_TOKEN_URI
            if (projectId.isBlank() || clientEmail.isBlank() || privateKeyPem.isBlank()) {
                null
            } else {
                ServiceAccountInfo(projectId, clientEmail, privateKeyPem, privateKeyId, tokenUri)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodePrivateKey(pem: String): PrivateKey {
        val cleaned = pem
            .replace(Regex("-----[^-]+-----"), "")
            .replace("\\n", "")
            .replace(Regex("\\s+"), "")
            .trim()
        val der = Base64.decode(cleaned, Base64.DEFAULT)
        val spec = PKCS8EncodedKeySpec(der)
        return KeyFactory.getInstance("RSA").generatePrivate(spec)
    }

    private fun buildSignedJwt(info: ServiceAccountInfo): String {
        val nowSec = System.currentTimeMillis() / 1000L
        val header = JSONObject().apply {
            put("alg", "RS256")
            put("typ", "JWT")
            if (info.privateKeyId.isNotBlank()) {
                put("kid", info.privateKeyId)
            }
        }
        val payload = JSONObject().apply {
            put("iss", info.clientEmail)
            put("scope", SCOPE_CLOUD_PLATFORM)
            put("aud", info.tokenUri)
            put("iat", nowSec)
            put("exp", nowSec + 3600L)
        }
        val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        val hEnc = Base64.encodeToString(header.toString().toByteArray(Charsets.UTF_8), flags)
        val pEnc = Base64.encodeToString(payload.toString().toByteArray(Charsets.UTF_8), flags)
        val signingInput = "$hEnc.$pEnc"

        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(decodePrivateKey(info.privateKeyPem))
            update(signingInput.toByteArray(Charsets.UTF_8))
        }.sign()
        val sEnc = Base64.encodeToString(sig, flags)
        return "$signingInput.$sEnc"
    }
}
