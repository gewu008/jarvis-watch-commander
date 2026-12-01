package com.selfuse.jarviswatch

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val PREFS_NAME = "jarvis_watch_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_AUTH_TOKEN = "auth_token"
    private const val KEY_HOME_DUTY = "home_duty_enabled"
    private const val KEY_CHIME_ENABLED = "chime_enabled"
    private const val KEY_QUIET_HOURS = "quiet_hours_enabled"
    private const val KEY_BRAIN_MODE = "brain_mode"
    private const val KEY_VERTEX_LOCATION = "vertex_location"
    private const val KEY_VERTEX_FALLBACK_LOCATION = "vertex_fallback_location"
    private const val KEY_VERTEX_MODEL = "vertex_model"
    private const val KEY_VERTEX_TTS_VOICE = "vertex_tts_voice"
    private const val KEY_WECHAT_ANNOUNCE = "wechat_announce_enabled"
    private const val KEY_FAST_ASR = "fast_asr_enabled"
    private const val KEY_BATTERY_MIGRATED_220 = "battery_defaults_migrated_220"

    const val BRAIN_AUTO = "auto"
    const val BRAIN_VERTEX = "vertex"
    const val BRAIN_HOME = "home"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getServerUrl(ctx: Context): String {
        val raw = sp(ctx).getString(KEY_SERVER_URL, null)?.trim().orEmpty()
        return raw.ifEmpty { BuildConfig.DEFAULT_SERVER_URL }
    }

    fun setServerUrl(ctx: Context, url: String) {
        sp(ctx).edit().putString(KEY_SERVER_URL, url.trim().trimEnd('/')).apply()
    }

    fun getAuthToken(ctx: Context): String {
        val raw = sp(ctx).getString(KEY_AUTH_TOKEN, null)?.trim().orEmpty()
        return raw.ifEmpty { BuildConfig.DEFAULT_AUTH_TOKEN }
    }

    fun setAuthToken(ctx: Context, token: String) {
        sp(ctx).edit().putString(KEY_AUTH_TOKEN, token.trim()).apply()
    }

    fun isHomeDutyEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_HOME_DUTY, false)

    fun setHomeDutyEnabled(ctx: Context, enabled: Boolean) {
        sp(ctx).edit().putBoolean(KEY_HOME_DUTY, enabled).apply()
    }

    fun ensureBatteryDefaultsMigrated(ctx: Context) {
        val prefs = sp(ctx)
        if (!prefs.getBoolean(KEY_BATTERY_MIGRATED_220, false)) {
            prefs.edit()
                .putBoolean(KEY_HOME_DUTY, false)
                .putBoolean(KEY_BATTERY_MIGRATED_220, true)
                .apply()
        }
    }

    fun isChimeEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_CHIME_ENABLED, true)

    fun setChimeEnabled(ctx: Context, enabled: Boolean) {
        sp(ctx).edit().putBoolean(KEY_CHIME_ENABLED, enabled).apply()
    }

    fun isQuietHoursEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_QUIET_HOURS, true)

    fun setQuietHoursEnabled(ctx: Context, enabled: Boolean) {
        sp(ctx).edit().putBoolean(KEY_QUIET_HOURS, enabled).apply()
    }

    fun isWechatAnnounceEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_WECHAT_ANNOUNCE, true)

    fun setWechatAnnounceEnabled(ctx: Context, enabled: Boolean) {
        sp(ctx).edit().putBoolean(KEY_WECHAT_ANNOUNCE, enabled).apply()
    }

    fun isFastAsrEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_FAST_ASR, true)

    fun setFastAsrEnabled(ctx: Context, enabled: Boolean) {
        sp(ctx).edit().putBoolean(KEY_FAST_ASR, enabled).apply()
    }

    fun getBrainMode(ctx: Context): String {
        val raw = sp(ctx).getString(KEY_BRAIN_MODE, BRAIN_AUTO).orEmpty()
        return when (raw) {
            BRAIN_VERTEX, BRAIN_HOME -> raw
            else -> BRAIN_AUTO
        }
    }

    fun setBrainMode(ctx: Context, mode: String) {
        sp(ctx).edit().putString(KEY_BRAIN_MODE, mode).apply()
    }

    fun getVertexLocation(ctx: Context): String =
        sp(ctx).getString(KEY_VERTEX_LOCATION, "global")?.trim().orEmpty().ifEmpty { "global" }

    fun setVertexLocation(ctx: Context, location: String) {
        sp(ctx).edit().putString(KEY_VERTEX_LOCATION, location.trim()).apply()
    }

    fun getVertexFallbackLocation(ctx: Context): String =
        sp(ctx).getString(KEY_VERTEX_FALLBACK_LOCATION, "us-central1")?.trim().orEmpty().ifEmpty { "us-central1" }

    fun setVertexFallbackLocation(ctx: Context, location: String) {
        sp(ctx).edit().putString(KEY_VERTEX_FALLBACK_LOCATION, location.trim()).apply()
    }

    fun getVertexModel(ctx: Context): String =
        sp(ctx).getString(KEY_VERTEX_MODEL, "gemini-3-flash-preview")?.trim().orEmpty().ifEmpty { "gemini-3-flash-preview" }

    fun setVertexModel(ctx: Context, model: String) {
        sp(ctx).edit().putString(KEY_VERTEX_MODEL, model.trim()).apply()
    }

    fun getVertexTtsVoice(ctx: Context): String =
        sp(ctx).getString(KEY_VERTEX_TTS_VOICE, "cmn-CN-Wavenet-B")?.trim().orEmpty().ifEmpty { "cmn-CN-Wavenet-B" }

    fun setVertexTtsVoice(ctx: Context, voice: String) {
        sp(ctx).edit().putString(KEY_VERTEX_TTS_VOICE, voice.trim()).apply()
    }
}
