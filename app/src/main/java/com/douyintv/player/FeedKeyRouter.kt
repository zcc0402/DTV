package com.douyintv.player

import android.view.KeyEvent
import com.douyintv.model.AwemeType

enum class UiLayer {
    FEED,
    NAV_DRAWER,
    COMPANION_PANEL,
    ACTION_RAIL,
    COMMENT_DRAWER,
    QUICK_MENU,
    QR_LOGIN,
    UPDATE_DIALOG,
    SCRUB_BAR,
    WEB_FALLBACK
}

sealed class KeyAction {
    data object None : KeyAction()
    data object DelegateToSystem : KeyAction()
    data object NextItem : KeyAction()
    data object PrevItem : KeyAction()
    data object TogglePlayPause : KeyAction()
    data object QuickLike : KeyAction()
    data object OpenQuickMenu : KeyAction()
    data object OpenNavDrawer : KeyAction()
    data object FocusCompanionPanel : KeyAction()
    data object FocusActionRail : KeyAction()
    data object CloseOverlay : KeyAction()
    data object ExitAppPrompt : KeyAction()
    data object PrevImageSlide : KeyAction()
    data object NextImageSlide : KeyAction()
    data object SeekForward : KeyAction()
    data object SeekBackward : KeyAction()
    data object FocusScrubBar : KeyAction()
    data class ForwardToWeb(val keyCode: Int) : KeyAction()
}

/**
 * Pure unit-testable state machine routing Xiaomi TV remote D-pad keys
 * across Short Videos, Image-Text Posts (图文), Live Rooms (直播), Companion Panel, and UI drawers.
 * Supports long-press OK quick-like, right-edge drawer Left-to-close symmetry, and CH+/CH- zapping.
 */
object FeedKeyRouter {

    fun route(
        keyCode: Int,
        layer: UiLayer,
        itemType: AwemeType,
        currentSlideIndex: Int = 0,
        totalSlides: Int = 0,
        isLongPress: Boolean = false,
        hasCompanionPanel: Boolean = false
    ): KeyAction {
        if (layer == UiLayer.WEB_FALLBACK) {
            return when (keyCode) {
                KeyEvent.KEYCODE_BACK -> KeyAction.CloseOverlay
                KeyEvent.KEYCODE_MENU -> KeyAction.OpenQuickMenu
                else -> KeyAction.ForwardToWeb(keyCode)
            }
        }

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return if (layer == UiLayer.FEED) KeyAction.ExitAppPrompt else KeyAction.CloseOverlay
        }

        if (keyCode == KeyEvent.KEYCODE_MENU) {
            return if (layer == UiLayer.QUICK_MENU) KeyAction.CloseOverlay else KeyAction.OpenQuickMenu
        }

        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            return KeyAction.TogglePlayPause
        }

        return when (layer) {
            UiLayer.FEED -> routeFeedLayer(keyCode, itemType, currentSlideIndex, totalSlides, isLongPress)
            UiLayer.NAV_DRAWER -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> KeyAction.CloseOverlay
                else -> KeyAction.DelegateToSystem
            }
            UiLayer.COMPANION_PANEL -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> KeyAction.CloseOverlay
                KeyEvent.KEYCODE_DPAD_RIGHT -> KeyAction.FocusActionRail
                else -> KeyAction.DelegateToSystem
            }
            UiLayer.ACTION_RAIL -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (hasCompanionPanel) KeyAction.FocusCompanionPanel else KeyAction.CloseOverlay
                }
                else -> KeyAction.DelegateToSystem
            }
            UiLayer.COMMENT_DRAWER -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> KeyAction.CloseOverlay
                else -> KeyAction.DelegateToSystem
            }
            UiLayer.QUICK_MENU -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> KeyAction.CloseOverlay
                else -> KeyAction.DelegateToSystem
            }
            UiLayer.QR_LOGIN -> KeyAction.DelegateToSystem
            UiLayer.UPDATE_DIALOG -> KeyAction.DelegateToSystem
            UiLayer.SCRUB_BAR -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> KeyAction.SeekBackward
                KeyEvent.KEYCODE_DPAD_RIGHT -> KeyAction.SeekForward
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> KeyAction.CloseOverlay
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> KeyAction.TogglePlayPause
                else -> KeyAction.None
            }
            UiLayer.WEB_FALLBACK -> KeyAction.ForwardToWeb(keyCode)
        }
    }

    private fun routeFeedLayer(
        keyCode: Int,
        itemType: AwemeType,
        currentSlideIndex: Int,
        totalSlides: Int,
        isLongPress: Boolean
    ): KeyAction {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> KeyAction.NextItem
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> KeyAction.PrevItem
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (isLongPress) KeyAction.QuickLike else KeyAction.TogglePlayPause
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (itemType == AwemeType.VIDEO && isLongPress) {
                    KeyAction.SeekBackward
                } else if (itemType == AwemeType.IMAGE_POST && currentSlideIndex > 0) {
                    KeyAction.PrevImageSlide
                } else {
                    KeyAction.OpenNavDrawer
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (itemType == AwemeType.VIDEO && isLongPress) {
                    KeyAction.SeekForward
                } else if (itemType == AwemeType.IMAGE_POST && totalSlides > 1 && currentSlideIndex < totalSlides - 1) {
                    KeyAction.NextImageSlide
                } else {
                    KeyAction.FocusActionRail
                }
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (itemType == AwemeType.VIDEO) KeyAction.SeekForward else KeyAction.None
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (itemType == AwemeType.VIDEO) KeyAction.SeekBackward else KeyAction.None
            }
            else -> KeyAction.None
        }
    }
}
