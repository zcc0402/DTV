package com.douyintv.player

import android.view.KeyEvent
import com.douyintv.model.AwemeType
import org.junit.Assert.assertEquals
import org.junit.Test

class FeedKeyRouterTest {

    @Test
    fun videoFeed_routesUpDownLeftRightAndOk() {
        assertEquals(KeyAction.NextItem, FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_DOWN, UiLayer.FEED, AwemeType.VIDEO))
        assertEquals(KeyAction.PrevItem, FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_UP, UiLayer.FEED, AwemeType.VIDEO))
        assertEquals(KeyAction.NextItem, FeedKeyRouter.route(KeyEvent.KEYCODE_CHANNEL_DOWN, UiLayer.FEED, AwemeType.VIDEO))
        assertEquals(KeyAction.PrevItem, FeedKeyRouter.route(KeyEvent.KEYCODE_CHANNEL_UP, UiLayer.FEED, AwemeType.VIDEO))
        assertEquals(KeyAction.OpenNavDrawer, FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_LEFT, UiLayer.FEED, AwemeType.VIDEO))
        assertEquals(KeyAction.FocusActionRail, FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_RIGHT, UiLayer.FEED, AwemeType.VIDEO))
        assertEquals(KeyAction.TogglePlayPause, FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_CENTER, UiLayer.FEED, AwemeType.VIDEO))
        assertEquals(
            KeyAction.QuickLike,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_CENTER, UiLayer.FEED, AwemeType.VIDEO, isLongPress = true)
        )
    }

    @Test
    fun imagePost_flipsSlidesBeforeOpeningDrawers() {
        assertEquals(
            KeyAction.OpenNavDrawer,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_LEFT, UiLayer.FEED, AwemeType.IMAGE_POST, 0, 3)
        )
        assertEquals(
            KeyAction.NextImageSlide,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_RIGHT, UiLayer.FEED, AwemeType.IMAGE_POST, 0, 3)
        )
        assertEquals(
            KeyAction.PrevImageSlide,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_LEFT, UiLayer.FEED, AwemeType.IMAGE_POST, 1, 3)
        )
        assertEquals(
            KeyAction.NextImageSlide,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_RIGHT, UiLayer.FEED, AwemeType.IMAGE_POST, 1, 3)
        )
        assertEquals(
            KeyAction.FocusActionRail,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_RIGHT, UiLayer.FEED, AwemeType.IMAGE_POST, 2, 3)
        )
    }

    @Test
    fun webFallback_forwardsDpadAndExitsOnBack() {
        assertEquals(
            KeyAction.ForwardToWeb(KeyEvent.KEYCODE_DPAD_DOWN),
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_DOWN, UiLayer.WEB_FALLBACK, AwemeType.VIDEO)
        )
        assertEquals(
            KeyAction.CloseOverlay,
            FeedKeyRouter.route(KeyEvent.KEYCODE_BACK, UiLayer.WEB_FALLBACK, AwemeType.VIDEO)
        )
    }

    @Test
    fun scrubBar_seeksLeftAndRight() {
        assertEquals(
            KeyAction.SeekBackward,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_LEFT, UiLayer.SCRUB_BAR, AwemeType.VIDEO)
        )
        assertEquals(
            KeyAction.SeekForward,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_RIGHT, UiLayer.SCRUB_BAR, AwemeType.VIDEO)
        )
        assertEquals(
            KeyAction.CloseOverlay,
            FeedKeyRouter.route(KeyEvent.KEYCODE_BACK, UiLayer.SCRUB_BAR, AwemeType.VIDEO)
        )
    }

    @Test
    fun videoFeed_longPressLeftRightSeeksDirectly() {
        assertEquals(
            KeyAction.SeekBackward,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_LEFT, UiLayer.FEED, AwemeType.VIDEO, isLongPress = true)
        )
        assertEquals(
            KeyAction.SeekForward,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_RIGHT, UiLayer.FEED, AwemeType.VIDEO, isLongPress = true)
        )
    }

    @Test
    fun companionPanel_transitionsCleanlyBetweenActionRailAndFeed() {
        assertEquals(
            KeyAction.FocusCompanionPanel,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_LEFT, UiLayer.ACTION_RAIL, AwemeType.VIDEO, hasCompanionPanel = true)
        )
        assertEquals(
            KeyAction.CloseOverlay,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_LEFT, UiLayer.ACTION_RAIL, AwemeType.VIDEO, hasCompanionPanel = false)
        )
        assertEquals(
            KeyAction.DelegateToSystem,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_DOWN, UiLayer.COMPANION_PANEL, AwemeType.VIDEO)
        )
        assertEquals(
            KeyAction.FocusActionRail,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_RIGHT, UiLayer.COMPANION_PANEL, AwemeType.VIDEO)
        )
        assertEquals(
            KeyAction.CloseOverlay,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_LEFT, UiLayer.COMPANION_PANEL, AwemeType.VIDEO)
        )
    }

    @Test
    fun quickMenu_closesSymmetricallyOnLeftAndMenu() {
        assertEquals(
            KeyAction.CloseOverlay,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_LEFT, UiLayer.QUICK_MENU, AwemeType.VIDEO)
        )
        assertEquals(
            KeyAction.CloseOverlay,
            FeedKeyRouter.route(KeyEvent.KEYCODE_MENU, UiLayer.QUICK_MENU, AwemeType.VIDEO)
        )
        assertEquals(
            KeyAction.DelegateToSystem,
            FeedKeyRouter.route(KeyEvent.KEYCODE_DPAD_DOWN, UiLayer.QUICK_MENU, AwemeType.VIDEO)
        )
    }
}
