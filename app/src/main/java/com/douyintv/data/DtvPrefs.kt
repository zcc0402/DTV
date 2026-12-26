package com.douyintv.data

import android.content.Context
import com.douyintv.model.ChannelTab

enum class VideoAspectMode(val label: String) {
    AUTO("智能自适应"),
    ZOOM_FILL("居中放大铺满"),
    FIT_ORIGINAL("原始完整显示");

    fun next(): VideoAspectMode {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
}

class DtvPrefs(context: Context) {

    private val prefs = context.getSharedPreferences("dtv_prefs", Context.MODE_PRIVATE)

    var ambientGlowEnabled: Boolean
        get() = prefs.getBoolean(KEY_AMBIENT_GLOW, true)
        set(value) = prefs.edit().putBoolean(KEY_AMBIENT_GLOW, value).apply()

    var splitCompanionMode: Boolean
        get() = prefs.getBoolean(KEY_SPLIT_COMPANION, true)
        set(value) = prefs.edit().putBoolean(KEY_SPLIT_COMPANION, value).apply()

    var companionLargeText: Boolean
        get() = prefs.getBoolean(KEY_COMPANION_LARGE_TEXT, false)
        set(value) = prefs.edit().putBoolean(KEY_COMPANION_LARGE_TEXT, value).apply()

    var audioSoftFadeEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUDIO_SOFT_FADE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUDIO_SOFT_FADE, value).apply()

    var videoAspectMode: VideoAspectMode
        get() {
            val saved = prefs.getString(KEY_VIDEO_ASPECT_MODE, VideoAspectMode.AUTO.name)
            return VideoAspectMode.entries.firstOrNull { it.name == saved } ?: VideoAspectMode.AUTO
        }
        set(value) = prefs.edit().putString(KEY_VIDEO_ASPECT_MODE, value.name).apply()

    var autoPlayNext: Boolean
        get() = prefs.getBoolean(KEY_AUTO_PLAY_NEXT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_PLAY_NEXT, value).apply()

    var autoHideHud: Boolean
        get() = prefs.getBoolean(KEY_AUTO_HIDE_HUD, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_HIDE_HUD, value).apply()

    var playbackSpeed: Float
        get() = prefs.getFloat(KEY_PLAYBACK_SPEED, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_PLAYBACK_SPEED, value).apply()

    var clearScreenMode: Boolean
        get() = prefs.getBoolean(KEY_CLEAR_SCREEN, false)
        set(value) = prefs.edit().putBoolean(KEY_CLEAR_SCREEN, value).apply()

    var hasSeenOnboarding: Boolean
        get() = prefs.getBoolean(KEY_SEEN_ONBOARDING, false)
        set(value) = prefs.edit().putBoolean(KEY_SEEN_ONBOARDING, value).apply()

    var githubRepo: String
        get() = prefs.getString(KEY_GITHUB_REPO, "zcc0402/DTV").orEmpty().ifBlank { "zcc0402/DTV" }
        set(value) = prefs.edit().putString(KEY_GITHUB_REPO, value.trim()).apply()

    var autoCheckUpdateEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_UPDATE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK_UPDATE, value).apply()

    var skippedUpdateVersion: String
        get() = prefs.getString(KEY_SKIPPED_UPDATE_VER, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SKIPPED_UPDATE_VER, value.trim()).apply()

    var lastChannel: ChannelTab
        get() {
            val saved = prefs.getString(KEY_LAST_CHANNEL, ChannelTab.RECOMMEND.name)
            return ChannelTab.entries.firstOrNull { it.name == saved } ?: ChannelTab.RECOMMEND
        }
        set(value) = prefs.edit().putString(KEY_LAST_CHANNEL, value.name).apply()

    companion object {
        private const val KEY_AMBIENT_GLOW = "ambient_glow"
        private const val KEY_SPLIT_COMPANION = "split_companion"
        private const val KEY_COMPANION_LARGE_TEXT = "companion_large_text"
        private const val KEY_AUDIO_SOFT_FADE = "audio_soft_fade"
        private const val KEY_VIDEO_ASPECT_MODE = "video_aspect_mode"
        private const val KEY_AUTO_PLAY_NEXT = "auto_play_next"
        private const val KEY_AUTO_HIDE_HUD = "auto_hide_hud"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_CLEAR_SCREEN = "clear_screen"
        private const val KEY_SEEN_ONBOARDING = "seen_onboarding"
        private const val KEY_LAST_CHANNEL = "last_channel"
        private const val KEY_GITHUB_REPO = "github_repo"
        private const val KEY_AUTO_CHECK_UPDATE = "auto_check_update"
        private const val KEY_SKIPPED_UPDATE_VER = "skipped_update_ver"

        val SPEED_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    }
}
