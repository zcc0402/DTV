package com.douyintv.ui

import android.content.Intent
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.animation.DecelerateInterpolator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.imageLoader
import coil.load
import coil.request.ImageRequest
import com.douyintv.BuildConfig
import com.douyintv.DtvApp
import com.douyintv.R
import com.douyintv.api.DouyinApi
import com.douyintv.data.AppUpdater
import com.douyintv.api.DouyinApiCore
import com.douyintv.api.DouyinWebEngine
import com.douyintv.data.DtvPrefs
import com.douyintv.data.FeedReturnStack
import com.douyintv.data.SessionFeedBridge
import com.douyintv.databinding.ActivityMainBinding
import com.douyintv.model.AwemeItem
import com.douyintv.model.AwemeType
import com.douyintv.model.ChannelTab
import com.douyintv.model.DouyinJsonParser
import com.douyintv.model.FormatUtils
import com.douyintv.player.EndAction
import com.douyintv.player.FeedKeyRouter
import com.douyintv.player.KeyAction
import com.douyintv.player.MediaHeaderFactory
import com.douyintv.player.PlaybackPolicy
import com.douyintv.player.PlayerPool
import com.douyintv.player.UiLayer
import com.douyintv.player.VideoPreloadCache
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var webEngine: DouyinWebEngine
    private lateinit var playerPool: PlayerPool
    private val player: ExoPlayer get() = playerPool.activePlayer
    private lateinit var navAdapter: NavDrawerAdapter
    private lateinit var commentAdapter: CommentAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val feedItems = mutableListOf<AwemeItem>()
    private var currentIndex: Int = -1
    private var currentStagePortrait: Boolean? = null
    private var currentTab: ChannelTab = ChannelTab.RECOMMEND
    private var currentSlideIndex: Int = 0
    private var currentLiveQualityIdx: Int = 0
    private var liveReconnectAttempts: Int = 0
    private var currentCursor: Long = 0L
    private var isLoadingMore: Boolean = false
    private var isCustomPlaylist: Boolean = false
    private var activeLayer: UiLayer = UiLayer.FEED
    private var lastBackPressMs: Long = 0L
    // 0 = off, 30 = 30m, 60 = 60m, -1 = after current video
    private var sleepTimerMode: Int = 0
    private var okLongPressHandled: Boolean = false
    private var okDownInFeed: Boolean = false
    private var commentLoadJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var audioFadeAnimator: ValueAnimator? = null
    private var pendingAudioFadeIn: Boolean = false
    private val feedReturnStack = FeedReturnStack()
    private var currentVideoUrlIndex: Int = 0
    private var currentActiveVideoUrl: String = ""
    private val detailRefreshedIds = hashSetOf<String>()
    private var pendingSeekTargetMs: Long = -1L
    private var pendingSeekDeltaSec: Int = 0
    private var imageAutoPlayPaused: Boolean = false
    private var qrLoginJob: Job? = null
    private var loadChannelJob: Job? = null
    private var awaitingPassiveRefresh: Boolean = false
    private val recentShownIds = LinkedHashSet<String>()
    private var deferredSideJob: Job? = null
    private var pendingReleaseInfo: AppUpdater.ReleaseInfo? = null
    private var isUpdatingApp: Boolean = false
    private var lastUpdateCheckMs: Long = 0L
    private var commentAwemeId: String = ""
    private var commentCursor: Long = 0L
    private var commentHasMore: Boolean = false
    private var isLoadingMoreComments: Boolean = false
    private var webCursorX: Float = 640f
    private var webCursorY: Float = 360f

    private val deferredPreloadRunnable = Runnable {
        if (currentIndex in feedItems.indices) {
            preloadNextItem(currentIndex)
        }
    }

    private val deferredHousekeepingRunnable = Runnable {
        val item = currentItem() ?: return@Runnable
        DtvApp.instance.historyStore.record(item)
        webEngine.freezeBackgroundMedia()
    }

    private val bufferingWatchdogRunnable = Runnable {
        val item = currentItem() ?: return@Runnable
        if (activeLayer != UiLayer.FEED || item.type != AwemeType.VIDEO) return@Runnable
        if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) return@Runnable
        if (currentActiveVideoUrl.isNotBlank()) {
            MediaHeaderFactory.reportHostSlowOrFailed(currentActiveVideoUrl)
        }
        val ranked = MediaHeaderFactory.rankUrlsByHostSpeed(item.video.playUrls)
        val nextUrlIdx = PlaybackPolicy.nextFallbackUrlIndex(currentVideoUrlIndex, ranked.size)
        if (nextUrlIdx != null) {
            currentVideoUrlIndex = nextUrlIdx
            val nextUrl = ranked[nextUrlIdx]
            currentActiveVideoUrl = nextUrl
            playerPool.playVod(
                url = nextUrl,
                cacheKey = VideoPreloadCache.cacheKeyFor(item.awemeId, nextUrlIdx),
                resumePosMs = 0L
            )
        } else if (item.awemeId !in detailRefreshedIds) {
            detailRefreshedIds.add(item.awemeId)
            val stalledId = item.awemeId
            val stalledIdx = currentIndex
            lifecycleScope.launch {
                val fresh = DouyinApi.fetchAwemeDetail(stalledId)
                if (fresh != null && fresh.video.primaryPlayUrl.isNotBlank() &&
                    stalledIdx in feedItems.indices && feedItems[stalledIdx].awemeId == stalledId
                ) {
                    feedItems[stalledIdx] = fresh
                    currentVideoUrlIndex = 0
                    playerPool.playVod(
                        url = fresh.video.primaryPlayUrl,
                        cacheKey = VideoPreloadCache.cacheKeyFor(fresh.awemeId, 0),
                        resumePosMs = 0L
                    )
                }
            }
        }
    }

    private val commitSeekRunnable = Runnable {
        commitPendingSeek()
    }

    private val imageAutoSlideRunnable = object : Runnable {
        override fun run() {
            val item = currentItem() ?: return
            if (item.type != AwemeType.IMAGE_POST || imageAutoPlayPaused || activeLayer != UiLayer.FEED) return
            if (item.images.size > 1) {
                currentSlideIndex = (currentSlideIndex + 1) % item.images.size
                showCurrentImageSlide(item)
                mainHandler.postDelayed(this, PlaybackPolicy.IMAGE_AUTO_SLIDE_MS)
            }
        }
    }

    private val hideQuickLikeRunnable = Runnable {
        binding.ivQuickLikeHeart.visibility = View.GONE
    }

    private val sleepTimerRunnable = Runnable {
        Toast.makeText(this, "定时休眠时间到，DTV 已自动退出", Toast.LENGTH_LONG).show()
        finish()
    }

    private val hideHudRunnable = Runnable {
        if (activeLayer == UiLayer.FEED &&
            DtvApp.instance.prefs.autoHideHud &&
            !DtvApp.instance.prefs.clearScreenMode &&
            player.isPlaying
        ) {
            setHudVisible(false)
        }
    }

    private val hideSeekHudRunnable = Runnable {
        binding.tvSeekHud.visibility = View.GONE
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            updateProgressUi()
            binding.tvClock.text = clockFormat.format(Date())
            mainHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        currentTab = DtvApp.instance.prefs.lastChannel
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            binding.ambientBackdrop.setRenderEffect(
                RenderEffect.createBlurEffect(68f, 68f, Shader.TileMode.CLAMP)
            )
        }
        setupPlayer()
        setupNavDrawer()
        setupWebEngine()
        setupCommentDrawer()
        setupActionRail()
        setupQuickMenu()
        setupQrLoginModal()
        setupUpdateModal()
        applyVisualPreferences()
        syncFocusTraps()
        mainHandler.postDelayed({ checkForAppUpdate(silent = true) }, 5_000L)
        if (!DtvApp.instance.prefs.hasSeenOnboarding) {
            binding.onboardingOverlay.visibility = View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        val pushedUrl = SessionFeedBridge.consumePendingUrl()
        if (!pushedUrl.isNullOrBlank()) {
            Toast.makeText(this, "正在打开手机推送的抖音链接...", Toast.LENGTH_SHORT).show()
            enterWebFallback(pushedUrl)
            mainHandler.post(progressTicker)
            return
        }
        val pending = SessionFeedBridge.consumePending()
        if (pending != null && pending.items.isNotEmpty()) {
            pushMainFeedSnapshotIfNeeded()
            isCustomPlaylist = true
            binding.tvChannelTitle.text = pending.title
            feedItems.clear()
            feedItems.addAll(pending.items)
            currentIndex = -1
            playAt(pending.startIndex)
        } else if (activeLayer != UiLayer.WEB_FALLBACK && currentIndex in feedItems.indices) {
            player.playWhenReady = true
        }
        mainHandler.post(progressTicker)
        if (System.currentTimeMillis() - lastUpdateCheckMs >= UPDATE_CHECK_INTERVAL_MS) {
            checkForAppUpdate(silent = true)
        }
    }

    override fun onPause() {
        commitPendingSeek()
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.removeCallbacks(imageAutoSlideRunnable)
        mainHandler.removeCallbacks(bufferingWatchdogRunnable)
        saveCurrentResumePosition()
        playerPool.pauseAll()
        updateKeepScreenOn(false)
        super.onPause()
    }

    override fun onDestroy() {
        qrLoginJob?.cancel()
        loadChannelJob?.cancel()
        commentLoadJob?.cancel()
        updateDownloadJob?.cancel()
        deferredSideJob?.cancel()
        audioFadeAnimator?.cancel()
        VideoPreloadCache.cancelActivePreload()
        mainHandler.removeCallbacksAndMessages(null)
        DouyinApiCore.detachEngine(webEngine)
        binding.webQrLogin.destroy()
        webEngine.destroy()
        playerPool.release()
        super.onDestroy()
    }

    @OptIn(UnstableApi::class)
    private fun setupPlayer() {
        playerPool = PlayerPool(this)
        binding.playerView.player = player
        player.playbackParameters = PlaybackParameters(DtvApp.instance.prefs.playbackSpeed)

        playerPool.attachListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val item = currentItem() ?: return
                if (videoSize.width <= 0 || videoSize.height <= 0) return
                val decodedPortrait = videoSize.height > videoSize.width
                applyPortraitStageLayout(decodedPortrait)
                val prefs = DtvApp.instance.prefs
                if (prefs.ambientGlowEnabled && decodedPortrait) {
                    val cover = if (item.type == AwemeType.LIVE) {
                        item.liveRoom?.coverUrl.orEmpty()
                    } else {
                        item.displayCoverUrl
                    }
                    if (cover.isNotBlank()) binding.ambientBackdrop.load(cover)
                } else if (!decodedPortrait) {
                    binding.ambientBackdrop.setImageDrawable(null)
                }
                if (item.type == AwemeType.VIDEO &&
                    prefs.splitCompanionMode &&
                    !prefs.clearScreenMode &&
                    prefs.autoPortraitCompanion
                ) {
                    val currentlyVisible = binding.companionPanel.visibility == View.VISIBLE
                    if (decodedPortrait != currentlyVisible) {
                        binding.companionPanel.visibility = if (decodedPortrait) View.VISIBLE else View.GONE
                    }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updateKeepScreenOn(isPlaying)
                if (isPlaying) {
                    scheduleHudAutoHide()
                } else {
                    mainHandler.removeCallbacks(hideHudRunnable)
                    if (!DtvApp.instance.prefs.clearScreenMode) setHudVisible(true)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (currentItem()?.type != AwemeType.IMAGE_POST) {
                            binding.progressLoading.visibility = View.VISIBLE
                        }
                        if (currentItem()?.type == AwemeType.VIDEO) {
                            mainHandler.removeCallbacks(bufferingWatchdogRunnable)
                            mainHandler.postDelayed(bufferingWatchdogRunnable, 1_800L)
                        }
                    }
                    Player.STATE_READY -> {
                        mainHandler.removeCallbacks(bufferingWatchdogRunnable)
                        liveReconnectAttempts = 0
                        binding.centerStatusBox.visibility = View.GONE
                        binding.progressLoading.visibility = View.GONE
                        if (binding.ivVideoCoverPlaceholder.visibility == View.VISIBLE) {
                            fadeOutCoverPlaceholder()
                        }
                        mainHandler.removeCallbacks(deferredPreloadRunnable)
                        mainHandler.post(deferredPreloadRunnable)
                        if (pendingAudioFadeIn) {
                            pendingAudioFadeIn = false
                            startAudioSoftFadeIn()
                        }
                    }
                    Player.STATE_ENDED -> {
                        if (sleepTimerMode == -1) {
                            Toast.makeText(this@MainActivity, "当前视频播完，已自动退出", Toast.LENGTH_SHORT).show()
                            finish()
                            return
                        }
                        val item = currentItem() ?: return
                        when (
                            PlaybackPolicy.onMediaEnded(
                                itemType = item.type,
                                autoPlayNext = DtvApp.instance.prefs.autoPlayNext,
                                hasNextItem = currentIndex + 1 < feedItems.size
                            )
                        ) {
                            EndAction.LOOP_CURRENT -> {
                                player.seekTo(0L)
                                player.playWhenReady = true
                            }
                            EndAction.ADVANCE_NEXT -> playAt(currentIndex + 1)
                            EndAction.STAY_IDLE -> Unit
                        }
                    }
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onRenderedFirstFrame() {
                fadeOutCoverPlaceholder()
                mainHandler.removeCallbacks(bufferingWatchdogRunnable)
                if (currentActiveVideoUrl.isNotBlank()) {
                    MediaHeaderFactory.reportHostFast(currentActiveVideoUrl)
                }
                mainHandler.removeCallbacks(deferredPreloadRunnable)
                mainHandler.postDelayed(deferredPreloadRunnable, 150L)
            }

            override fun onPlayerError(error: PlaybackException) {
                val item = currentItem() ?: return
                if (item.type == AwemeType.LIVE && item.liveRoom != null) {
                    if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        player.seekToDefaultPosition()
                        player.prepare()
                        player.playWhenReady = true
                        return
                    }
                    val qualities = item.liveRoom.qualities
                    if (qualities.size > 1 && currentLiveQualityIdx + 1 < qualities.size) {
                        currentLiveQualityIdx++
                        val nextQ = qualities[currentLiveQualityIdx]
                        Toast.makeText(
                            this@MainActivity,
                            "当前清晰度波动，自动切换「${nextQ.label}」...",
                            Toast.LENGTH_SHORT
                        ).show()
                        playerPool.playLive(nextQ.url)
                    } else if (liveReconnectAttempts < MAX_LIVE_RECONNECT) {
                        liveReconnectAttempts++
                        Toast.makeText(
                            this@MainActivity,
                            "直播流波动，正在第 $liveReconnectAttempts 次重连...",
                            Toast.LENGTH_SHORT
                        ).show()
                        val url = resolveCurrentLiveUrl(item)
                        mainHandler.postDelayed({
                            if (currentItem()?.awemeId == item.awemeId && url.isNotBlank()) {
                                playerPool.playLive(url)
                            }
                        }, 1200L * liveReconnectAttempts)
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "原生直播流暂不可用，按确认键进入网页直播间",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else if (item.type == AwemeType.VIDEO) {
                    if (currentActiveVideoUrl.isNotBlank()) {
                        MediaHeaderFactory.reportHostSlowOrFailed(currentActiveVideoUrl)
                    }
                    val ranked = MediaHeaderFactory.rankUrlsByHostSpeed(item.video.playUrls)
                    val nextUrlIdx = PlaybackPolicy.nextFallbackUrlIndex(
                        currentVideoUrlIndex,
                        ranked.size
                    )
                    if (nextUrlIdx != null) {
                        currentVideoUrlIndex = nextUrlIdx
                        val fallbackUrl = ranked[nextUrlIdx]
                        currentActiveVideoUrl = fallbackUrl
                        playerPool.playVod(
                            url = fallbackUrl,
                            cacheKey = VideoPreloadCache.cacheKeyFor(item.awemeId, nextUrlIdx),
                            resumePosMs = 0L
                        )
                    } else if (item.awemeId !in detailRefreshedIds) {
                        detailRefreshedIds.add(item.awemeId)
                        val failedId = item.awemeId
                        val failedIdx = currentIndex
                        lifecycleScope.launch {
                            val fresh = DouyinApi.fetchAwemeDetail(failedId)
                            if (fresh != null && fresh.video.primaryPlayUrl.isNotBlank() &&
                                failedIdx in feedItems.indices && feedItems[failedIdx].awemeId == failedId
                            ) {
                                feedItems[failedIdx] = fresh
                                currentVideoUrlIndex = 0
                                playerPool.playVod(
                                    url = fresh.video.primaryPlayUrl,
                                    cacheKey = VideoPreloadCache.cacheKeyFor(fresh.awemeId, 0),
                                    resumePosMs = 0L
                                )
                            } else if (currentItem()?.awemeId == failedId) {
                                Toast.makeText(this@MainActivity, "当前视频源暂时失效，即将自动跳过...", Toast.LENGTH_SHORT).show()
                                mainHandler.postDelayed({
                                    if (currentItem()?.awemeId == failedId) {
                                        if (currentIndex + 1 < feedItems.size) playAt(currentIndex + 1) else loadMoreIfNeeded()
                                    }
                                }, 1200L)
                            }
                        }
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "当前视频源暂时失效，即将自动跳过...",
                            Toast.LENGTH_SHORT
                        ).show()
                        val failedId = item.awemeId
                        mainHandler.postDelayed({
                            if (currentItem()?.awemeId == failedId) {
                                if (currentIndex + 1 < feedItems.size) {
                                    playAt(currentIndex + 1)
                                } else {
                                    loadMoreIfNeeded()
                                }
                            }
                        }, 1500L)
                    }
                }
            }
        })
    }

    private fun setupWebEngine() {
        webEngine = DouyinWebEngine(
            webView = binding.webEngineView,
            onReadyChanged = { ready ->
                runOnUiThread {
                    if (ready) {
                        binding.tvEngineStatus.text = getString(R.string.engine_ready)
                        if (feedItems.isEmpty() && !isCustomPlaylist && loadChannelJob?.isActive != true) {
                            loadChannel(currentTab)
                        }
                    } else {
                        binding.tvEngineStatus.text = "同步账号中..."
                    }
                }
            },
            onPassiveFeedCaptured = cb@{ url, body ->
                if (isCustomPlaylist) return@cb
                val parsed = if (url.contains("webcast")) {
                    DouyinJsonParser.parseLiveFeedResponse(body)
                } else {
                    DouyinJsonParser.parseFeedResponse(body)
                }
                if (parsed.items.isNotEmpty()) {
                    runOnUiThread {
                        val acceptRecommend = currentTab == ChannelTab.RECOMMEND && !url.contains("webcast")
                        val acceptFollowing = currentTab == ChannelTab.FOLLOWING && url.contains("/follow/feed")
                        if ((feedItems.isEmpty() || awaitingPassiveRefresh) && (acceptRecommend || acceptFollowing)) {
                            val fresh = parsed.items.filter { it.awemeId !in recentShownIds }
                            val chosen = if (fresh.isNotEmpty()) fresh else parsed.items
                            val wasRefresh = awaitingPassiveRefresh
                            awaitingPassiveRefresh = false
                            loadChannelJob?.cancel()
                            feedItems.clear()
                            feedItems.addAll(chosen)
                            currentIndex = -1
                            playAt(0)
                            if (wasRefresh) {
                                Toast.makeText(
                                    this,
                                    "已刷新「${currentTab.title}」${chosen.size} 条新视频",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
            },
            onCaptchaDetected = {
                runOnUiThread {
                    if (activeLayer != UiLayer.WEB_FALLBACK) {
                        Toast.makeText(
                            this,
                            "触发抖音风控验证，已切到网页层处理，完成后按返回键恢复",
                            Toast.LENGTH_LONG
                        ).show()
                        enterWebFallback(null)
                    }
                }
            },
            onLoginStateChanged = { loggedIn ->
                runOnUiThread {
                    navAdapter.updateEntries(currentTab, loggedIn)
                }
            }
        )
        DouyinApiCore.attachEngine(webEngine)
        webEngine.initialize()
    }

    private fun setupNavDrawer() {
        navAdapter = NavDrawerAdapter { entry ->
            when (entry) {
                is NavEntry.Channel -> {
                    val isSameTab = !isCustomPlaylist && currentTab == entry.tab
                    feedReturnStack.clear()
                    isCustomPlaylist = false
                    currentTab = entry.tab
                    DtvApp.instance.prefs.lastChannel = entry.tab
                    closeOverlay()
                    loadChannel(entry.tab, isRefresh = isSameTab)
                }
                NavEntry.Refresh -> {
                    feedReturnStack.clear()
                    isCustomPlaylist = false
                    closeOverlay()
                    loadChannel(currentTab, isRefresh = true)
                }
                NavEntry.Search -> {
                    closeOverlay()
                    startActivity(Intent(this, SearchActivity::class.java))
                }
                NavEntry.Profile -> {
                    closeOverlay()
                    startActivity(Intent(this, ProfileActivity::class.java))
                }
                is NavEntry.Login -> {
                    closeOverlay()
                    openQrLoginModal()
                }
                NavEntry.WebFallback -> {
                    closeOverlay()
                    enterWebFallback(null)
                }
            }
        }
        binding.rvNavItems.layoutManager = LinearLayoutManager(this)
        binding.rvNavItems.itemAnimator = null
        binding.rvNavItems.adapter = navAdapter
        navAdapter.updateEntries(currentTab, DouyinApi.isLoggedIn())
    }

    private fun setupCommentDrawer() {
        commentAdapter = CommentAdapter(
            onExpandReplies = { pos, comment ->
                val awemeId = currentItem()?.awemeId ?: return@CommentAdapter
                lifecycleScope.launch {
                    val resp = DouyinApi.fetchCommentReplies(awemeId, comment.cid)
                    commentAdapter.updateReplies(pos, resp.comments)
                }
            },
            onNearBottom = { loadMoreComments() }
        )
        val lm = LinearLayoutManager(this)
        binding.rvComments.layoutManager = lm
        binding.rvComments.itemAnimator = null
        binding.rvComments.adapter = commentAdapter
        binding.rvComments.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || !commentHasMore || isLoadingMoreComments) return
                val total = lm.itemCount
                val lastVisible = lm.findLastVisibleItemPosition()
                if (total > 0 && lastVisible >= total - 4) {
                    loadMoreComments()
                }
            }
        })
    }

    private fun setupActionRail() {
        TvFocusEffects.applyCircleClip(binding.ivAuthorAvatar)
        listOf(binding.btnAuthor, binding.btnLike, binding.btnComment, binding.btnCollect, binding.btnWebMode)
            .forEach { TvFocusEffects.attachButtonFocus(it, scale = 1.08f) }
        binding.btnAuthor.setOnClickListener {
            val item = currentItem() ?: return@setOnClickListener
            if (item.author.secUid.isBlank()) return@setOnClickListener
            val intent = Intent(this, AuthorActivity::class.java).apply {
                putExtra(AuthorActivity.EXTRA_SEC_UID, item.author.secUid)
                putExtra(AuthorActivity.EXTRA_UID, item.author.uid)
                putExtra(AuthorActivity.EXTRA_NICKNAME, item.author.nickname)
            }
            startActivity(intent)
        }

        binding.btnLike.setOnClickListener {
            toggleLikeCurrentItem(showCenterFeedback = false)
        }

        binding.btnComment.setOnClickListener {
            val item = currentItem() ?: return@setOnClickListener
            if (item.type == AwemeType.LIVE) {
                enterWebFallback(item.liveRoom?.webRoomUrl)
                return@setOnClickListener
            }
            openCommentDrawer(item)
        }

        binding.btnCollect.setOnClickListener {
            val idx = currentIndex
            val item = currentItem() ?: return@setOnClickListener
            val nextCollected = !item.userCollected
            lifecycleScope.launch {
                val ok = DouyinApi.setCollect(item.awemeId, nextCollected)
                if (ok && idx in feedItems.indices) {
                    val delta = if (nextCollected) 1L else -1L
                    feedItems[idx] = item.copy(
                        userCollected = nextCollected,
                        stats = item.stats.copy(collectCount = (item.stats.collectCount + delta).coerceAtLeast(0L))
                    )
                    updateItemOverlay(feedItems[idx])
                } else {
                    val msg = if (DouyinApi.isLoggedIn()) "收藏暂未生效，可能触发风控，请稍后再试" else "收藏需要先扫码登录"
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnWebMode.setOnClickListener {
            val item = currentItem()
            val url = if (item?.type == AwemeType.LIVE) item.liveRoom?.webRoomUrl else null
            enterWebFallback(url)
        }
    }

    private fun setupQuickMenu() {
        listOf(binding.menuMixSeries, binding.menuLiveQuality, binding.menuCompanionMode,
            binding.menuAutoPortraitCompanion, binding.menuCompanionFont, binding.menuAudioFade, binding.menuAspectMode, binding.menuSpeed,
            binding.menuAutoPlay, binding.menuSleepTimer, binding.menuAutoHideHud, binding.menuAmbient,
            binding.menuClearScreen, binding.menuScrub, binding.menuCheckUpdate, binding.menuWebFallback)
            .forEach { TvFocusEffects.attachButtonFocus(it, scale = 1.03f) }

        binding.menuCompanionMode.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.splitCompanionMode = !prefs.splitCompanionMode
            applyCompanionTypography()
            currentItem()?.let { updateCompanionPanel(it) }
            refreshQuickMenuLabels()
        }

        binding.menuAutoPortraitCompanion.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.autoPortraitCompanion = !prefs.autoPortraitCompanion
            currentItem()?.let { updateCompanionPanel(it) }
            refreshQuickMenuLabels()
        }

        binding.menuCompanionFont.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.companionLargeText = !prefs.companionLargeText
            applyCompanionTypography()
            refreshQuickMenuLabels()
        }

        binding.menuAudioFade.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.audioSoftFadeEnabled = !prefs.audioSoftFadeEnabled
            if (!prefs.audioSoftFadeEnabled) {
                audioFadeAnimator?.cancel()
                player.volume = 1.0f
            }
            refreshQuickMenuLabels()
        }

        binding.menuAspectMode.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.videoAspectMode = prefs.videoAspectMode.next()
            currentItem()?.let { applyVideoAspectMode(it) }
            refreshQuickMenuLabels()
        }

        binding.menuSleepTimer.setOnClickListener {
            val modes = listOf(0, 30, 60, -1)
            sleepTimerMode = modes[(modes.indexOf(sleepTimerMode) + 1) % modes.size]
            mainHandler.removeCallbacks(sleepTimerRunnable)
            if (sleepTimerMode > 0) {
                mainHandler.postDelayed(sleepTimerRunnable, sleepTimerMode * 60_000L)
            }
            refreshQuickMenuLabels()
        }
        binding.menuMixSeries.setOnClickListener {
            val mix = currentItem()?.mixInfo ?: return@setOnClickListener
            closeOverlay()
            loadMixPlaylist(mix.mixId, mix.mixName)
        }

        binding.menuLiveQuality.setOnClickListener {
            val item = currentItem() ?: return@setOnClickListener
            val qualities = item.liveRoom?.qualities.orEmpty()
            if (qualities.size > 1) {
                currentLiveQualityIdx = (currentLiveQualityIdx + 1) % qualities.size
                val chosen = qualities[currentLiveQualityIdx]
                playerPool.playLive(chosen.url)
                refreshQuickMenuLabels()
                Toast.makeText(this, "已切换直播清晰度：${chosen.label}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.menuSpeed.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            val speeds = DtvPrefs.SPEED_OPTIONS
            val nextIdx = (speeds.indexOf(prefs.playbackSpeed) + 1) % speeds.size
            val nextSpeed = speeds[nextIdx]
            prefs.playbackSpeed = nextSpeed
            player.playbackParameters = PlaybackParameters(nextSpeed)
            refreshQuickMenuLabels()
        }

        binding.menuAutoPlay.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.autoPlayNext = !prefs.autoPlayNext
            refreshQuickMenuLabels()
        }

        binding.menuAutoHideHud.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.autoHideHud = !prefs.autoHideHud
            if (!prefs.autoHideHud && !prefs.clearScreenMode) setHudVisible(true)
            refreshQuickMenuLabels()
        }

        binding.menuAmbient.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.ambientGlowEnabled = !prefs.ambientGlowEnabled
            applyVisualPreferences()
            refreshQuickMenuLabels()
        }

        binding.menuClearScreen.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.clearScreenMode = !prefs.clearScreenMode
            applyVisualPreferences()
            refreshQuickMenuLabels()
            closeOverlay()
        }

        binding.menuScrub.setOnClickListener {
            closeOverlay()
            activeLayer = UiLayer.SCRUB_BAR
            setHudVisible(true)
            Toast.makeText(this, "左右键快进/快退 10 秒，返回键退出进度调节", Toast.LENGTH_SHORT).show()
        }

        binding.menuCheckUpdate.setOnClickListener {
            val pending = pendingReleaseInfo
            if (pending != null) {
                openUpdateModal(pending)
            } else {
                checkForAppUpdate(silent = false)
            }
        }

        binding.menuWebFallback.setOnClickListener {
            closeOverlay()
            val item = currentItem()
            val url = if (item?.type == AwemeType.LIVE) item.liveRoom?.webRoomUrl else null
            enterWebFallback(url)
        }
    }

    private fun loadMixPlaylist(mixId: String, mixName: String) {
        Toast.makeText(this, "正在加载合集「$mixName」...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val resp = DouyinApi.fetchMixVideos(mixId)
            if (resp.items.isNotEmpty()) {
                pushMainFeedSnapshotIfNeeded()
                isCustomPlaylist = true
                binding.tvChannelTitle.text = "合集：$mixName"
                feedItems.clear()
                feedItems.addAll(resp.items)
                currentIndex = -1
                playAt(0)
            } else {
                Toast.makeText(this@MainActivity, "未获取到合集列表", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshQuickMenuLabels() {
        val prefs = DtvApp.instance.prefs
        val item = currentItem()

        if (item?.mixInfo != null) {
            binding.menuMixSeries.visibility = View.VISIBLE
            binding.tvValMixSeries.text = item.mixInfo.mixName.take(8)
        } else {
            binding.menuMixSeries.visibility = View.GONE
        }

        val qualities = item?.liveRoom?.qualities.orEmpty()
        if (item?.type == AwemeType.LIVE && qualities.size > 1) {
            binding.menuLiveQuality.visibility = View.VISIBLE
            binding.tvValLiveQuality.text =
                qualities.getOrNull(currentLiveQualityIdx)?.label ?: qualities.first().label
        } else {
            binding.menuLiveQuality.visibility = View.GONE
        }

        binding.tvValCompanionMode.text = if (prefs.splitCompanionMode) "鲜时光风" else "居中沉浸"
        binding.tvValAutoPortrait.text = if (prefs.autoPortraitCompanion) "已开启" else "已关闭"
        binding.tvValCompanionFont.text = if (prefs.companionLargeText) "大字" else "标准"
        binding.tvValAudioFade.text = if (prefs.audioSoftFadeEnabled) "已开启" else "已关闭"
        binding.tvValAspectMode.text = prefs.videoAspectMode.label
        binding.tvValSleepTimer.text = when (sleepTimerMode) {
            30 -> "30 分钟"
            60 -> "60 分钟"
            -1 -> "播完本条"
            else -> "关闭"
        }
        binding.tvValSpeed.text = "${prefs.playbackSpeed}x"
        binding.tvValAutoPlay.text = if (prefs.autoPlayNext) "已开启" else "单条循环"
        binding.tvValAutoHideHud.text = if (prefs.autoHideHud) "已开启" else "常驻"
        binding.tvValAmbient.text = if (prefs.ambientGlowEnabled) "环境光" else "纯净黑"
        binding.tvValClearScreen.text = if (prefs.clearScreenMode) "已开启" else "已关闭"
        if (!isUpdatingApp) {
            val rel = pendingReleaseInfo
            binding.tvValCheckUpdate.text = if (rel != null) "更新 ${rel.tagName}" else "v${BuildConfig.VERSION_NAME}"
        }
    }

    private fun applyVisualPreferences() {
        val prefs = DtvApp.instance.prefs
        val showAmbient = prefs.ambientGlowEnabled
        binding.ambientBackdrop.visibility = if (showAmbient) View.VISIBLE else View.GONE
        binding.ambientScrim.visibility = if (showAmbient) View.VISIBLE else View.GONE
        setHudVisible(!prefs.clearScreenMode)
        currentItem()?.let { updateCompanionPanel(it) }
    }

    private fun setHudVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        binding.topStatusBar.visibility = v
        binding.tvClock.visibility = v
        binding.bottomHudContainer.visibility = v
        binding.actionRail.visibility = v
        binding.miniProgressLine.visibility =
            if (!visible && currentItem()?.type == AwemeType.VIDEO) View.VISIBLE else View.GONE
    }

    private fun wakeHudAndScheduleHide() {
        if (!DtvApp.instance.prefs.clearScreenMode) {
            setHudVisible(true)
            scheduleHudAutoHide()
        }
    }

    private fun scheduleHudAutoHide() {
        mainHandler.removeCallbacks(hideHudRunnable)
        if (DtvApp.instance.prefs.autoHideHud && activeLayer == UiLayer.FEED) {
            mainHandler.postDelayed(hideHudRunnable, HUD_AUTO_HIDE_DELAY_MS)
        }
    }

    private fun updateKeepScreenOn(keepOn: Boolean) {
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun recordRecentShown(items: List<AwemeItem>) {
        for (item in items) {
            if (item.awemeId.isNotBlank()) {
                recentShownIds.add(item.awemeId)
            }
        }
        while (recentShownIds.size > 80) {
            val first = recentShownIds.firstOrNull() ?: break
            recentShownIds.remove(first)
        }
    }

    private fun loadChannel(tab: ChannelTab, isRefresh: Boolean = false) {
        loadChannelJob?.cancel()
        if (isRefresh && feedItems.isNotEmpty()) {
            recordRecentShown(feedItems)
        }
        VideoPreloadCache.cancelActivePreload()
        mainHandler.removeCallbacks(deferredPreloadRunnable)
        playerPool.clearPrewarm()
        player.playWhenReady = false
        player.stop()
        player.clearMediaItems()

        binding.tvChannelTitle.text = tab.title
        binding.centerStatusBox.visibility = View.VISIBLE
        binding.progressLoading.visibility = View.VISIBLE
        binding.tvCenterStatus.text = if (isRefresh) "正在刷新「${tab.title}」..." else getString(R.string.feed_loading)
        feedItems.clear()
        currentIndex = -1
        currentCursor = 0L
        awaitingPassiveRefresh = false

        loadChannelJob = lifecycleScope.launch {
            val resp = DouyinApi.fetchFeed(tab, cursor = 0L, isRefresh = isRefresh)
            currentCursor = resp.maxCursor
            val fresh = if (isRefresh) resp.items.filter { it.awemeId !in recentShownIds } else resp.items
            if (fresh.isNotEmpty()) {
                feedItems.addAll(fresh)
                playAt(0)
                if (isRefresh) {
                    Toast.makeText(
                        this@MainActivity,
                        "已刷新「${tab.title}」${fresh.size} 条新视频",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else if (tab == ChannelTab.RECOMMEND) {
                // Active fetch returned empty or only previously shown items: trigger native page reload
                // so Douyin's own signed feed request delivers a genuinely fresh batch.
                awaitingPassiveRefresh = true
                binding.tvCenterStatus.text = "正在同步抖音新推荐流..."
                webEngine.reloadForSession()
                delay(9_000L)
                if (awaitingPassiveRefresh && feedItems.isEmpty()) {
                    awaitingPassiveRefresh = false
                    if (resp.items.isNotEmpty()) {
                        feedItems.addAll(resp.items)
                        playAt(0)
                    } else {
                        binding.progressLoading.visibility = View.GONE
                        binding.tvCenterStatus.text = getString(R.string.feed_empty)
                    }
                }
            } else if (resp.items.isNotEmpty()) {
                feedItems.addAll(resp.items)
                playAt(0)
                if (isRefresh) {
                    Toast.makeText(this@MainActivity, "已刷新「${tab.title}」", Toast.LENGTH_SHORT).show()
                }
            } else {
                binding.progressLoading.visibility = View.GONE
                binding.tvCenterStatus.text = getString(R.string.feed_empty)
            }
        }
    }

    private fun loadMoreIfNeeded() {
        if (isLoadingMore || isCustomPlaylist) return
        if (feedItems.size - currentIndex > 6) return
        isLoadingMore = true
        lifecycleScope.launch {
            val resp = DouyinApi.fetchFeed(currentTab, cursor = currentCursor)
            currentCursor = resp.maxCursor
            val existingIds = feedItems.map { it.awemeId }.toHashSet()
            val fresh = resp.items.filter { it.awemeId !in existingIds }
            feedItems.addAll(fresh)
            isLoadingMore = false
            if (fresh.isNotEmpty() && currentIndex in feedItems.indices) {
                preloadNextItem(currentIndex)
            }
        }
    }

    private fun playAt(index: Int, overrideResumePosMs: Long = -1L) {
        if (index !in feedItems.indices) return
        VideoPreloadCache.pauseAll()
        mainHandler.removeCallbacks(deferredPreloadRunnable)
        saveCurrentResumePosition()
        mainHandler.removeCallbacks(commitSeekRunnable)
        mainHandler.removeCallbacks(imageAutoSlideRunnable)
        pendingSeekTargetMs = -1L
        pendingSeekDeltaSec = 0

        val previousIndexForAnim = currentIndex
        currentIndex = index
        currentSlideIndex = 0
        currentVideoUrlIndex = 0
        currentLiveQualityIdx = 0
        liveReconnectAttempts = 0
        imageAutoPlayPaused = false
        val item = feedItems[index]

        val direction = if (index > previousIndexForAnim) 1f else -1f
        if (previousIndexForAnim >= 0 && index != previousIndexForAnim) {
            binding.mediaStageFrame.animate().cancel()
            binding.mediaStageFrame.translationY = direction * 28f
            binding.mediaStageFrame.alpha = 0.86f
            binding.mediaStageFrame.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(120L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
        mainHandler.removeCallbacks(deferredHousekeepingRunnable)
        mainHandler.postDelayed(deferredHousekeepingRunnable, 450L)
        binding.centerStatusBox.visibility = View.GONE
        binding.ivPauseIndicator.visibility = View.GONE
        binding.tvNextUpPill.visibility = View.GONE
        updateItemOverlay(item)
        updateCompanionPanel(item)
        wakeHudAndScheduleHide()
        loadMoreIfNeeded()
        if (DtvApp.instance.prefs.audioSoftFadeEnabled) {
            audioFadeAnimator?.cancel()
            player.volume = 0.08f
            pendingAudioFadeIn = true
        } else {
            player.volume = 1.0f
            pendingAudioFadeIn = false
        }
        when (item.type) {
            AwemeType.VIDEO -> renderVideoItem(item, overrideResumePosMs)
            AwemeType.IMAGE_POST -> renderImagePostItem(item)
            AwemeType.LIVE -> renderLiveItem(item)
        }
    }

    @OptIn(UnstableApi::class)
    private fun renderVideoItem(item: AwemeItem, overrideResumePosMs: Long = -1L) {
        binding.imagePostContainer.visibility = View.GONE
        binding.playerView.visibility = View.VISIBLE
        binding.tvLiveBadge.visibility = View.GONE
        binding.progressRow.visibility = View.VISIBLE
        binding.tvKeyHint.text = getString(R.string.hint_remote_keys)

        applyPortraitStageLayout(!item.video.isLandscape)
        applyVideoAspectMode(item)
        showCoverPlaceholder(item.displayCoverUrl)

        if (DtvApp.instance.prefs.ambientGlowEnabled && !item.video.isLandscape) {
            binding.ambientBackdrop.load(item.displayCoverUrl)
        } else {
            binding.ambientBackdrop.setImageDrawable(null)
        }

        val rankedUrls = MediaHeaderFactory.rankUrlsByHostSpeed(item.video.playUrls)
        val playUrl = rankedUrls.firstOrNull().orEmpty()
        currentActiveVideoUrl = playUrl
        if (playUrl.isNotBlank()) {
            val resumePos = if (overrideResumePosMs > 0L) {
                overrideResumePosMs
            } else {
                val saved = DtvApp.instance.historyStore.getResumePosition(item.awemeId)
                PlaybackPolicy.computeResumePosition(item.video.durationMs, saved)
            }
            val swapped = playerPool.trySwapToPrewarmed(
                awemeId = item.awemeId,
                speed = DtvApp.instance.prefs.playbackSpeed,
                seekToMs = resumePos
            )
            if (swapped) {
                binding.playerView.player = player
                if (DtvApp.instance.prefs.audioSoftFadeEnabled) {
                    player.volume = 0.08f
                    pendingAudioFadeIn = false
                    startAudioSoftFadeIn()
                } else {
                    player.volume = 1.0f
                }
                player.playWhenReady = true
                if (player.playbackState == Player.STATE_READY) {
                    binding.progressLoading.visibility = View.GONE
                    fadeOutCoverPlaceholder()
                    MediaHeaderFactory.reportHostFast(playUrl)
                    mainHandler.removeCallbacks(deferredPreloadRunnable)
                    mainHandler.postDelayed(deferredPreloadRunnable, 150L)
                }
            } else {
                playerPool.playVod(
                    url = playUrl,
                    cacheKey = VideoPreloadCache.cacheKeyFor(item.awemeId, 0),
                    resumePosMs = resumePos
                )
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun applyVideoAspectMode(item: AwemeItem) {
        val zoom = PlaybackPolicy.shouldZoomFill(
            DtvApp.instance.prefs.videoAspectMode,
            item.video.isLandscape
        )
        binding.playerView.resizeMode = if (zoom) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        binding.ivVideoCoverPlaceholder.scaleType = if (zoom) {
            ImageView.ScaleType.CENTER_CROP
        } else {
            ImageView.ScaleType.FIT_CENTER
        }
    }

    private fun showCoverPlaceholder(coverUrl: String) {
        if (coverUrl.isBlank()) {
            binding.ivVideoCoverPlaceholder.visibility = View.GONE
            return
        }
        binding.ivVideoCoverPlaceholder.animate().cancel()
        binding.ivVideoCoverPlaceholder.alpha = 1f
        binding.ivVideoCoverPlaceholder.visibility = View.VISIBLE
        binding.ivVideoCoverPlaceholder.load(coverUrl)
    }

    private fun fadeOutCoverPlaceholder() {
        if (binding.ivVideoCoverPlaceholder.visibility != View.VISIBLE) return
        binding.ivVideoCoverPlaceholder.animate()
            .alpha(0f)
            .setDuration(80L)
            .withEndAction {
                binding.ivVideoCoverPlaceholder.visibility = View.GONE
                binding.ivVideoCoverPlaceholder.alpha = 1f
            }
            .start()
    }

    private fun renderImagePostItem(item: AwemeItem) {
        applyPortraitStageLayout(true)
        binding.ivVideoCoverPlaceholder.visibility = View.GONE
        binding.playerView.visibility = View.INVISIBLE
        binding.imagePostContainer.visibility = View.VISIBLE
        binding.tvLiveBadge.visibility = View.GONE
        binding.progressRow.visibility = View.GONE
        binding.miniProgressLine.visibility = View.GONE
        binding.tvKeyHint.text = getString(R.string.hint_image_keys)

        showCurrentImageSlide(item)
        if (item.images.size > 1) {
            mainHandler.removeCallbacks(imageAutoSlideRunnable)
            mainHandler.postDelayed(imageAutoSlideRunnable, PlaybackPolicy.IMAGE_AUTO_SLIDE_MS)
        }

        if (item.music.playUrl.isNotBlank()) {
            player.setMediaItem(MediaItem.fromUri(item.music.playUrl))
            player.prepare()
            player.playWhenReady = true
        } else {
            player.stop()
        }
    }

    private fun showCurrentImageSlide(item: AwemeItem) {
        if (item.images.isEmpty()) return
        val safeIdx = currentSlideIndex.coerceIn(0, item.images.lastIndex)
        currentSlideIndex = safeIdx
        val slide = item.images[safeIdx]
        binding.imagePostView.load(slide.url)
        if (DtvApp.instance.prefs.ambientGlowEnabled) {
            binding.ambientBackdrop.load(slide.url)
        }
        val modeTag = if (imageAutoPlayPaused || item.images.size <= 1) "" else " · 自动轮播"
        binding.tvSlideCounter.text = "图文 ${safeIdx + 1} / ${item.images.size}$modeTag"
        renderImageSegmentBar(item.images.size, safeIdx)
    }

    private fun renderImageSegmentBar(total: Int, currentIdx: Int) {
        val bar = binding.imageSegmentBar
        bar.removeAllViews()
        if (total <= 1) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val gapPx = (4 * density).toInt()
        for (i in 0 until total) {
            val seg = View(this)
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            if (i > 0) lp.marginStart = gapPx
            seg.layoutParams = lp
            seg.setBackgroundColor(
                if (i <= currentIdx) Color.WHITE else Color.parseColor("#44FFFFFF")
            )
            bar.addView(seg)
        }
    }

    @OptIn(UnstableApi::class)
    private fun renderLiveItem(item: AwemeItem) {
        val room = item.liveRoom ?: return
        applyPortraitStageLayout(false)
        binding.companionPanel.visibility = View.GONE
        binding.imagePostContainer.visibility = View.GONE
        binding.playerView.visibility = View.VISIBLE
        binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        binding.tvLiveBadge.visibility = View.VISIBLE
        binding.tvLiveBadge.text = "LIVE · ${FormatUtils.formatCount(room.userCount)} 在看"
        binding.progressRow.visibility = View.GONE
        binding.miniProgressLine.visibility = View.GONE
        binding.tvKeyHint.text = getString(R.string.hint_live_keys)

        binding.ivVideoCoverPlaceholder.scaleType = ImageView.ScaleType.FIT_CENTER
        showCoverPlaceholder(room.coverUrl)
        if (DtvApp.instance.prefs.ambientGlowEnabled) {
            binding.ambientBackdrop.load(room.coverUrl)
        }

        val streamUrl = resolveCurrentLiveUrl(item)
        if (streamUrl.isNotBlank() && streamUrl.contains(".m3u8", ignoreCase = true)) {
            playerPool.playLive(streamUrl)
        } else {
            Toast.makeText(this, "该直播间仅支持网页播放，正在切换网页直播间", Toast.LENGTH_SHORT).show()
            enterWebFallback(room.webRoomUrl)
        }
    }

    private fun resolveCurrentLiveUrl(item: AwemeItem): String {
        val room = item.liveRoom ?: return ""
        return room.qualities.getOrNull(currentLiveQualityIdx)?.url ?: room.bestPlayUrl
    }

    private fun updateItemOverlay(item: AwemeItem) {
        if (item.mixInfo != null) {
            val ep = if (item.mixInfo.currentEpisode > 0) " · 第${item.mixInfo.currentEpisode}集" else ""
            binding.tvMixBadge.visibility = View.VISIBLE
            binding.tvMixBadge.text = "合集 · ${item.mixInfo.mixName}$ep（菜单键可连播）"
        } else {
            binding.tvMixBadge.visibility = View.GONE
        }

        binding.tvAuthorName.text = "@${item.author.nickname}"
        binding.tvVideoDesc.text = item.desc.ifBlank {
            if (item.type == AwemeType.LIVE) item.liveRoom?.title.orEmpty() else "暂无文案"
        }
        binding.tvMusicInfo.text = when {
            item.type == AwemeType.LIVE -> "直播间 · ${item.liveRoom?.roomId.orEmpty()}"
            item.music.title.isNotBlank() -> "原声：${item.music.title}"
            else -> ""
        }

        if (item.author.avatarUrl.isNotBlank()) {
            binding.ivAuthorAvatar.load(item.author.avatarUrl)
        } else {
            binding.ivAuthorAvatar.setImageResource(R.drawable.ic_user)
        }
        binding.tvFollowLabel.text = if (item.author.isFollowed) "已关注" else "主页"
        binding.tvLikeCount.text = FormatUtils.formatCount(item.stats.diggCount)
        binding.tvCommentCount.text = if (item.type == AwemeType.LIVE) {
            "进直播"
        } else {
            FormatUtils.formatCount(item.stats.commentCount)
        }
        binding.tvCollectCount.text = FormatUtils.formatCount(item.stats.collectCount)

        binding.ivLikeIcon.setColorFilter(
            if (item.userDigged) Color.parseColor("#FF2D55") else Color.WHITE
        )
        binding.ivCollectIcon.setColorFilter(
            if (item.userCollected) Color.parseColor("#FFD60A") else Color.WHITE
        )
    }


    private fun updateCompanionPanel(item: AwemeItem) {
        val prefs = DtvApp.instance.prefs
        val shouldShow = prefs.splitCompanionMode &&
            prefs.autoPortraitCompanion &&
            !prefs.clearScreenMode &&
            ((item.type == AwemeType.VIDEO && !item.video.isLandscape) || item.type == AwemeType.IMAGE_POST)

        if (!shouldShow) {
            binding.companionPanel.visibility = View.GONE
            return
        }

        binding.companionPanel.visibility = View.VISIBLE
        binding.companionScrollView.scrollTo(0, 0)
        applyCompanionTypography()
        binding.tvCompanionComments.text = "正在加载热评..."

        val targetId = item.awemeId
        deferredSideJob?.cancel()
        deferredSideJob = lifecycleScope.launch {
            delay(450L)
            if (currentItem()?.awemeId != targetId) return@launch
            val resp = DouyinApi.fetchComments(targetId, count = 6)
            if (currentItem()?.awemeId != targetId) return@launch
            if (resp.comments.isEmpty()) {
                binding.tvCompanionComments.text = "暂无热评，按右键可查看互动"
            } else {
                val preview = resp.comments.take(5).joinToString("\n\n") { c ->
                    "${c.userName}：${c.text}"
                }
                binding.tvCompanionComments.text = preview
            }
        }
    }

    private fun preloadNextItem(index: Int) {
        val targets = mutableListOf<VideoPreloadCache.PreloadTarget>()
        for (offset in 1..3) {
            val targetItem = feedItems.getOrNull(index + offset) ?: break
            val cover = targetItem.displayCoverUrl
            if (cover.isNotBlank()) {
                val req = ImageRequest.Builder(this).data(cover).build()
                imageLoader.enqueue(req)
            }
            if (targetItem.type == AwemeType.VIDEO) {
                val bestUrl = MediaHeaderFactory.rankUrlsByHostSpeed(targetItem.video.playUrls)
                    .firstOrNull().orEmpty()
                if (bestUrl.isBlank()) continue
                val cacheKey = VideoPreloadCache.cacheKeyFor(targetItem.awemeId, 0)
                if (offset == 1) {
                    // N+1 is pre-parsed & pre-decoded directly by standbyPlayer into SimpleCache (<50ms swap!)
                    playerPool.prewarmNext(targetItem.awemeId, bestUrl, cacheKey)
                } else {
                    // N+2 and N+3 preload head bytes into SimpleCache with zero lock contention on N+1
                    val preloadBytes = if (offset == 2) {
                        VideoPreloadCache.PRIMARY_PRELOAD_BYTES
                    } else {
                        VideoPreloadCache.SECONDARY_PRELOAD_BYTES
                    }
                    targets.add(VideoPreloadCache.PreloadTarget(cacheKey, bestUrl, preloadBytes))
                }
            }
        }
        if (targets.isNotEmpty()) {
            VideoPreloadCache.preloadTargets(this, targets)
        }
    }

    private fun startAudioSoftFadeIn() {
        if (!DtvApp.instance.prefs.audioSoftFadeEnabled) {
            player.volume = 1.0f
            return
        }
        audioFadeAnimator?.cancel()
        audioFadeAnimator = ValueAnimator.ofFloat(0.08f, 1.0f).apply {
            duration = AUDIO_FADE_IN_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                player.volume = anim.animatedValue as Float
            }
            start()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Mature TV portrait layout (YouTube Shorts TV + Xianshiguang TV hybrid):
     * - Portrait videos keep the 9:16 video dead-center over a GPU-blurred ambient glow,
     *   moving title/caption/progress cleanly into the left empty wing so burned-in subtitles
     *   at the bottom of the video are 100% unobstructed.
     * - Landscape videos & live streams restore full-width cinema bottom HUD.
     */
    private fun applyPortraitStageLayout(isPortrait: Boolean) {
        if (currentStagePortrait == isPortrait) return
        currentStagePortrait = isPortrait
        val lp = binding.bottomHudContainer.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        if (isPortrait) {
            lp.width = dp(296)
            lp.height = FrameLayout.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.BOTTOM or Gravity.START
            binding.bottomHudContainer.layoutParams = lp
            binding.bottomHudContainer.background = null
            binding.bottomHudContainer.setPadding(dp(32), dp(16), dp(16), dp(28))
            binding.tvVideoDesc.maxLines = 4
        } else {
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = FrameLayout.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.BOTTOM
            binding.bottomHudContainer.layoutParams = lp
            binding.bottomHudContainer.setBackgroundResource(R.drawable.bg_bottom_scrim)
            binding.bottomHudContainer.setPadding(dp(40), dp(40), dp(140), dp(24))
            binding.tvVideoDesc.maxLines = 2
        }
    }

    private fun applyCompanionTypography() {
        val large = DtvApp.instance.prefs.companionLargeText
        binding.tvCompanionComments.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (large) 17f else 13f)
    }

    private fun toggleLikeCurrentItem(showCenterFeedback: Boolean) {
        val idx = currentIndex
        val item = currentItem() ?: return
        val nextLiked = !item.userDigged
        if (showCenterFeedback) {
            binding.ivQuickLikeHeart.setColorFilter(
                if (nextLiked) Color.parseColor("#FF2D55") else Color.WHITE
            )
            binding.ivQuickLikeHeart.visibility = View.VISIBLE
            mainHandler.removeCallbacks(hideQuickLikeRunnable)
            mainHandler.postDelayed(hideQuickLikeRunnable, 750L)
        }
        lifecycleScope.launch {
            val ok = DouyinApi.setDigg(item.awemeId, nextLiked)
            if (ok && idx in feedItems.indices) {
                val delta = if (nextLiked) 1L else -1L
                feedItems[idx] = item.copy(
                    userDigged = nextLiked,
                    stats = item.stats.copy(diggCount = (item.stats.diggCount + delta).coerceAtLeast(0L))
                )
                updateItemOverlay(feedItems[idx])
                if (showCenterFeedback) {
                    Toast.makeText(
                        this@MainActivity,
                        if (nextLiked) "已点赞" else "已取消点赞",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                val msg = if (DouyinApi.isLoggedIn()) "点赞暂未生效，可能触发风控，请稍后再试" else "点赞需要先扫码登录"
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveCurrentResumePosition() {
        val item = currentItem() ?: return
        if (item.type == AwemeType.VIDEO && player.duration >= PlaybackPolicy.LONG_VIDEO_THRESHOLD_MS) {
            DtvApp.instance.historyStore.updatePosition(item.awemeId, player.currentPosition)
        }
    }

    private fun updateProgressUi() {
        if (pendingSeekTargetMs >= 0L) return
        val item = currentItem() ?: return
        if (item.type != AwemeType.VIDEO) return
        val duration = player.duration.coerceAtLeast(0L)
        val pos = player.currentPosition.coerceAtLeast(0L)
        if (duration > 0L) {
            val progress = ((pos * 1000L) / duration).toInt().coerceIn(0, 1000)
            binding.videoProgressBar.progress = progress
            binding.miniProgressLine.progress = progress
            binding.tvTimeDisplay.text =
                "${FormatUtils.formatDuration(pos)} / ${FormatUtils.formatDuration(duration)}"
            val remaining = duration - pos
            val nextItem = feedItems.getOrNull(currentIndex + 1)
            if (DtvApp.instance.prefs.autoPlayNext && remaining in 1L..3500L && nextItem != null && activeLayer == UiLayer.FEED) {
                val snippet = nextItem.desc.ifBlank { nextItem.author.nickname }.take(18)
                binding.tvNextUpPill.text = "即将播放：@${nextItem.author.nickname} · $snippet"
                binding.tvNextUpPill.visibility = View.VISIBLE
            } else {
                binding.tvNextUpPill.visibility = View.GONE
            }
        }
    }

    private fun showSeekHud(targetPosMs: Long, deltaSec: Int) {
        val dur = player.duration.coerceAtLeast(0L)
        val prefix = if (deltaSec > 0) "+${deltaSec}s" else "${deltaSec}s"
        binding.tvSeekHud.text =
            "$prefix  ${FormatUtils.formatDuration(targetPosMs)} / ${FormatUtils.formatDuration(dur)}"
        binding.tvSeekHud.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideSeekHudRunnable)
        mainHandler.postDelayed(hideSeekHudRunnable, 1800L)
    }

    private fun pushMainFeedSnapshotIfNeeded() {
        if (!isCustomPlaylist && feedItems.isNotEmpty() && currentIndex in feedItems.indices) {
            feedReturnStack.push(
                FeedReturnStack.FeedSnapshot(
                    tab = currentTab,
                    title = binding.tvChannelTitle.text?.toString().orEmpty().ifBlank { currentTab.title },
                    items = feedItems.toList(),
                    index = currentIndex,
                    cursor = currentCursor,
                    resumePosMs = player.currentPosition.coerceAtLeast(0L)
                )
            )
        }
    }

    private fun popReturnStackAndRestore(): Boolean {
        val snap = feedReturnStack.pop() ?: return false
        isCustomPlaylist = false
        currentTab = snap.tab
        currentCursor = snap.cursor
        binding.tvChannelTitle.text = snap.title
        feedItems.clear()
        feedItems.addAll(snap.items)
        currentIndex = -1
        playAt(snap.index, overrideResumePosMs = snap.resumePosMs)
        Toast.makeText(this, "已返回「${snap.title}」", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun previewSeek(signedStepMs: Long) {
        val dur = player.duration.coerceAtLeast(0L)
        if (dur <= 0L) return
        val basePos = if (pendingSeekTargetMs >= 0L) pendingSeekTargetMs else player.currentPosition.coerceAtLeast(0L)
        val target = (basePos + signedStepMs).coerceIn(0L, dur)
        pendingSeekTargetMs = target
        pendingSeekDeltaSec += (signedStepMs / 1000L).toInt()

        val progress = ((target * 1000L) / dur).toInt().coerceIn(0, 1000)
        binding.videoProgressBar.progress = progress
        binding.miniProgressLine.progress = progress
        binding.tvTimeDisplay.text =
            "${FormatUtils.formatDuration(target)} / ${FormatUtils.formatDuration(dur)}"
        showSeekHud(target, pendingSeekDeltaSec)

        mainHandler.removeCallbacks(commitSeekRunnable)
        mainHandler.postDelayed(commitSeekRunnable, PlaybackPolicy.SEEK_DEBOUNCE_MS)
    }

    private fun commitPendingSeek() {
        mainHandler.removeCallbacks(commitSeekRunnable)
        val target = pendingSeekTargetMs
        if (target >= 0L) {
            pendingSeekTargetMs = -1L
            pendingSeekDeltaSec = 0
            player.seekTo(target)
            updateProgressUi()
        }
    }

    private fun syncFocusTraps() {
        val isWeb = activeLayer == UiLayer.WEB_FALLBACK
        binding.webEngineView.isFocusable = isWeb
        binding.webEngineView.isFocusableInTouchMode = isWeb
        TvFocusEffects.setFocusBlocked(binding.webEngineView, !isWeb)

        TvFocusEffects.setFocusBlocked(binding.companionPanel, activeLayer != UiLayer.COMPANION_PANEL)
        TvFocusEffects.setFocusBlocked(binding.actionRail, activeLayer != UiLayer.ACTION_RAIL)
        TvFocusEffects.setFocusBlocked(binding.navDrawer, activeLayer != UiLayer.NAV_DRAWER)
        TvFocusEffects.setFocusBlocked(binding.commentDrawer, activeLayer != UiLayer.COMMENT_DRAWER)
        TvFocusEffects.setFocusBlocked(binding.quickMenuOverlay, activeLayer != UiLayer.QUICK_MENU)
        TvFocusEffects.setFocusBlocked(binding.qrLoginOverlay, activeLayer != UiLayer.QR_LOGIN)
        TvFocusEffects.setFocusBlocked(binding.updateOverlay, activeLayer != UiLayer.UPDATE_DIALOG)

        if (activeLayer == UiLayer.FEED || activeLayer == UiLayer.SCRUB_BAR) {
            currentFocus?.clearFocus()
        }
    }

    private fun openNavDrawer() {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.NAV_DRAWER
        navAdapter.updateEntries(currentTab, DouyinApi.isLoggedIn())
        binding.navDrawer.visibility = View.VISIBLE
        syncFocusTraps()
        // Focus memory: jump directly to currently active channel row
        TvFocusEffects.focusRecyclerPosition(binding.rvNavItems, navAdapter.activeChannelPosition())
    }

    private fun focusActionRail() {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.ACTION_RAIL
        setHudVisible(true)
        syncFocusTraps()
        binding.btnLike.requestFocus()
    }

    private fun focusCompanionPanel() {
        if (binding.companionPanel.visibility != View.VISIBLE) {
            closeOverlay()
            return
        }
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.COMPANION_PANEL
        syncFocusTraps()
        binding.companionScrollView.requestFocus()
    }

    private fun openCommentDrawer(item: AwemeItem) {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.COMMENT_DRAWER
        binding.commentDrawer.visibility = View.VISIBLE
        syncFocusTraps()
        binding.tvCommentHeader.text = "评论 (${FormatUtils.formatCount(item.stats.commentCount)})"
        binding.tvCommentEmpty.visibility = View.VISIBLE
        binding.tvCommentEmpty.text = "正在加载评论..."
        commentAdapter.submitList(emptyList())

        commentAwemeId = item.awemeId
        commentCursor = 0L
        commentHasMore = false
        isLoadingMoreComments = true

        commentLoadJob?.cancel()
        commentLoadJob = lifecycleScope.launch {
            val resp = DouyinApi.fetchComments(item.awemeId, cursor = 0L)
            isLoadingMoreComments = false
            if (commentAwemeId != item.awemeId) return@launch
            commentCursor = resp.cursor
            commentHasMore = resp.hasMore
            commentAdapter.submitList(resp.comments)
            if (resp.comments.isEmpty()) {
                binding.tvCommentEmpty.visibility = View.VISIBLE
                binding.tvCommentEmpty.text = "暂无评论"
            } else {
                binding.tvCommentEmpty.visibility = View.GONE
                TvFocusEffects.focusRecyclerPosition(binding.rvComments, 0)
            }
        }
    }

    private fun loadMoreComments() {
        val awemeId = commentAwemeId
        if (awemeId.isBlank() || !commentHasMore || isLoadingMoreComments) return
        isLoadingMoreComments = true
        lifecycleScope.launch {
            val resp = DouyinApi.fetchComments(awemeId, cursor = commentCursor)
            isLoadingMoreComments = false
            if (commentAwemeId != awemeId) return@launch
            commentCursor = resp.cursor
            commentHasMore = resp.hasMore
            commentAdapter.appendComments(resp.comments)
        }
    }

    private fun openQuickMenu() {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.QUICK_MENU
        refreshQuickMenuLabels()
        binding.quickMenuOverlay.visibility = View.VISIBLE
        binding.quickMenuOverlay.translationX = 90f
        binding.quickMenuOverlay.alpha = 0f
        binding.quickMenuOverlay.animate().translationX(0f).alpha(1f).setDuration(180L).start()
        syncFocusTraps()
        val firstVisible = when {
            binding.menuMixSeries.visibility == View.VISIBLE -> binding.menuMixSeries
            binding.menuLiveQuality.visibility == View.VISIBLE -> binding.menuLiveQuality
            else -> binding.menuSpeed
        }
        binding.menuMixSeries.nextFocusUpId = View.NO_ID
        binding.menuLiveQuality.nextFocusUpId = View.NO_ID
        binding.menuSpeed.nextFocusUpId = View.NO_ID
        firstVisible.nextFocusUpId = firstVisible.id
        firstVisible.requestFocus()
    }

    private fun enterWebFallback(targetUrl: String?) {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.WEB_FALLBACK
        player.playWhenReady = false
        binding.nativeStageContainer.visibility = View.GONE
        binding.webFallbackBanner.visibility = View.VISIBLE
        initWebCursor()
        syncFocusTraps()
        webEngine.setFallbackMode(true, targetUrl)
    }

    private fun closeOverlay() {
        when (activeLayer) {
            UiLayer.NAV_DRAWER -> binding.navDrawer.visibility = View.GONE
            UiLayer.COMMENT_DRAWER -> binding.commentDrawer.visibility = View.GONE
            UiLayer.QUICK_MENU -> binding.quickMenuOverlay.visibility = View.GONE
            UiLayer.QR_LOGIN -> {
                qrLoginJob?.cancel()
                binding.webQrLogin.stopLoading()
                binding.webQrLogin.loadUrl("about:blank")
                binding.qrLoginOverlay.visibility = View.GONE
            }
            UiLayer.UPDATE_DIALOG -> {
                binding.updateOverlay.visibility = View.GONE
            }
            UiLayer.WEB_FALLBACK -> {
                webEngine.setFallbackMode(false)
                webEngine.checkLoginCookie()
                binding.ivWebCursor.visibility = View.GONE
                binding.webFallbackBanner.visibility = View.GONE
                binding.nativeStageContainer.visibility = View.VISIBLE
                if (currentIndex in feedItems.indices) {
                    player.playWhenReady = true
                }
            }
            UiLayer.COMPANION_PANEL, UiLayer.ACTION_RAIL, UiLayer.SCRUB_BAR, UiLayer.FEED -> Unit
        }
        activeLayer = UiLayer.FEED
        syncFocusTraps()
        applyVisualPreferences()
        scheduleHudAutoHide()
    }

    private fun currentItem(): AwemeItem? =
        if (currentIndex in feedItems.indices) feedItems[currentIndex] else null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
                val shouldToggle = okDownInFeed && !okLongPressHandled && activeLayer == UiLayer.FEED
                okDownInFeed = false
                okLongPressHandled = false
                if (shouldToggle) {
                    val active = currentItem()
                    if (active?.type == AwemeType.LIVE) {
                        enterWebFallback(active.liveRoom?.webRoomUrl)
                        return true
                    }
                    val nextPlay = !player.playWhenReady
                    player.playWhenReady = nextPlay
                    binding.ivPauseIndicator.visibility = if (nextPlay) View.GONE else View.VISIBLE
                    return true
                }
            }
            if (pendingSeekTargetMs >= 0L && (
                    event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                    event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                    event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                    event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND
                )
            ) {
                commitPendingSeek()
            }
        }
        if (event.action != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event)
        }
        if (binding.onboardingOverlay.visibility == View.VISIBLE) {
            binding.onboardingOverlay.visibility = View.GONE
            DtvApp.instance.prefs.hasSeenOnboarding = true
            return true
        }
        if (activeLayer == UiLayer.FEED) {
            wakeHudAndScheduleHide()
        }
        val item = currentItem()
        if (activeLayer == UiLayer.FEED &&
            item?.type == AwemeType.VIDEO &&
            !player.playWhenReady &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1L else -1L
            previewSeek(dir * PlaybackPolicy.computeSeekStepMs(event.repeatCount))
            return true
        }
        val action = FeedKeyRouter.route(
            keyCode = event.keyCode,
            layer = activeLayer,
            itemType = item?.type ?: AwemeType.VIDEO,
            currentSlideIndex = currentSlideIndex,
            totalSlides = item?.images?.size ?: 0,
            isLongPress = event.isLongPress || event.repeatCount >= 3,
            hasCompanionPanel = binding.companionPanel.visibility == View.VISIBLE
        )

        return when (action) {
            KeyAction.DelegateToSystem -> super.dispatchKeyEvent(event)
            KeyAction.None -> true
            KeyAction.NextItem -> {
                if (currentIndex + 1 < feedItems.size) {
                    playAt(currentIndex + 1)
                } else {
                    loadMoreIfNeeded()
                }
                true
            }
            KeyAction.PrevItem -> {
                if (currentIndex > 0) {
                    playAt(currentIndex - 1)
                }
                true
            }
            KeyAction.TogglePlayPause -> {
                if (activeLayer == UiLayer.FEED &&
                    (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)
                ) {
                    if (event.repeatCount == 0) {
                        okDownInFeed = true
                        okLongPressHandled = false
                    }
                    true
                } else {
                    val nextPlay = !player.playWhenReady
                    player.playWhenReady = nextPlay
                    binding.ivPauseIndicator.visibility = if (nextPlay) View.GONE else View.VISIBLE
                    true
                }
            }
            KeyAction.QuickLike -> {
                if (!okLongPressHandled) {
                    okLongPressHandled = true
                    toggleLikeCurrentItem(showCenterFeedback = true)
                }
                true
            }
            KeyAction.OpenQuickMenu -> {
                openQuickMenu()
                true
            }
            KeyAction.OpenNavDrawer -> {
                openNavDrawer()
                true
            }
            KeyAction.FocusActionRail -> {
                focusActionRail()
                true
            }
            KeyAction.FocusCompanionPanel -> {
                focusCompanionPanel()
                true
            }
            KeyAction.CloseOverlay -> {
                closeOverlay()
                true
            }
            KeyAction.ExitAppPrompt -> {
                if (isCustomPlaylist && popReturnStackAndRestore()) {
                    return true
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(this, getString(R.string.press_back_again), Toast.LENGTH_SHORT).show()
                }
                true
            }
            KeyAction.PrevImageSlide -> {
                if (item != null && currentSlideIndex > 0) {
                    imageAutoPlayPaused = true
                    mainHandler.removeCallbacks(imageAutoSlideRunnable)
                    currentSlideIndex--
                    showCurrentImageSlide(item)
                }
                true
            }
            KeyAction.NextImageSlide -> {
                if (item != null && currentSlideIndex < item.images.lastIndex) {
                    imageAutoPlayPaused = true
                    mainHandler.removeCallbacks(imageAutoSlideRunnable)
                    currentSlideIndex++
                    showCurrentImageSlide(item)
                }
                true
            }
            KeyAction.SeekForward -> {
                previewSeek(PlaybackPolicy.computeSeekStepMs(event.repeatCount))
                true
            }
            KeyAction.SeekBackward -> {
                previewSeek(-PlaybackPolicy.computeSeekStepMs(event.repeatCount))
                true
            }
            KeyAction.FocusScrubBar -> {
                activeLayer = UiLayer.SCRUB_BAR
                true
            }
            is KeyAction.ForwardToWeb -> {
                handleWebCursorKey(action.keyCode, event.repeatCount)
                true
            }
        }
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun setupQrLoginModal() {
        listOf(binding.btnQrRefresh, binding.btnQrWebFallback)
            .forEach { TvFocusEffects.attachButtonFocus(it, scale = 1.04f) }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(binding.webQrLogin, true)
        binding.webQrLogin.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = DouyinApiCore.DESKTOP_USER_AGENT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = false
            loadWithOverviewMode = false
        }
        binding.webQrLogin.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (activeLayer == UiLayer.QR_LOGIN && newProgress in 1..99) {
                    binding.tvQrLoginStatus.text = "正在加载抖音官方扫码页（$newProgress%）..."
                }
            }
        }
        binding.webQrLogin.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val focusQrJs = """
                    (function() {
                        if (!document.getElementById('dtv-qr-style')) {
                            var st = document.createElement('style');
                            st.id = 'dtv-qr-style';
                            st.textContent = 'video,header,nav{display:none!important;} body{overflow:hidden!important;background:#fff!important;}';
                            (document.head || document.documentElement).appendChild(st);
                        }
                        function ensureQrVisible() {
                            var loginBtn = document.querySelector('[data-e2e="login-button"], button[class*="login"]');
                            var modal = document.querySelector('#login-pannel, [class*="web-login"], [class*="login-guide"], [class*="dy-account"]');
                            if (!modal && loginBtn) {
                                loginBtn.click();
                            }
                            var qrSwitch = document.querySelector('[class*="qrcode-tab"], [class*="scan-code"], [data-e2e*="qrcode"]');
                            if (!qrSwitch) {
                                var els = document.querySelectorAll('span, div, button, a');
                                for (var i = 0; i < els.length; i++) {
                                    var t = (els[i].innerText || '').trim();
                                    if (t === '扫码登录' || t === '二维码登录') { qrSwitch = els[i]; break; }
                                }
                            }
                            if (qrSwitch) qrSwitch.click();
                            modal = document.querySelector('#login-pannel, [class*="web-login"], [class*="login-guide"], [class*="dy-account"]');
                            if (modal) {
                                modal.style.position = 'fixed';
                                modal.style.top = '50%';
                                modal.style.left = '50%';
                                modal.style.transform = 'translate(-50%, -50%) scale(0.88)';
                                modal.style.zIndex = '999999';
                                modal.style.margin = '0';
                            }
                        }
                        ensureQrVisible();
                        setTimeout(ensureQrVisible, 800);
                        setTimeout(ensureQrVisible, 2000);
                        setTimeout(ensureQrVisible, 4000);
                    })();
                """.trimIndent()
                view?.evaluateJavascript(focusQrJs, null)
                binding.tvQrLoginStatus.text = "请打开手机抖音扫一扫下方二维码（扫码确认后自动登录）"
            }
        }

        binding.btnQrRefresh.setOnClickListener {
            if (DouyinApi.isLoggedIn()) {
                CookieManager.getInstance().removeAllCookies(null)
                DouyinApiCore.invalidateCookieCache()
                CookieManager.getInstance().flush()
                navAdapter.updateEntries(currentTab, false)
                binding.btnQrRefresh.text = "刷新二维码"
                Toast.makeText(this, "已退出当前账号，请用手机抖音重新扫码", Toast.LENGTH_SHORT).show()
            }
            startQrLoginPolling()
        }
        binding.btnQrWebFallback.setOnClickListener {
            closeOverlay()
            enterWebFallback("https://www.douyin.com/user/self")
            Toast.makeText(this, "已开启网页虚拟光标：方向键移动圆点，确认键点击", Toast.LENGTH_LONG).show()
        }
    }

    private fun openQrLoginModal() {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.QR_LOGIN
        binding.qrLoginOverlay.visibility = View.VISIBLE
        syncFocusTraps()
        binding.btnQrRefresh.text = if (DouyinApi.isLoggedIn()) "切换账号" else "刷新二维码"
        binding.btnQrRefresh.requestFocus()
        if (DouyinApi.isLoggedIn()) {
            binding.tvQrLoginStatus.text = "当前已登录抖音账号，按「切换账号」可退出并重新扫码"
        } else {
            startQrLoginPolling()
        }
    }

    private fun startQrLoginPolling() {
        qrLoginJob?.cancel()
        binding.tvQrLoginStatus.text = "正在加载抖音官方扫码页（0%）..."
        binding.webQrLogin.onResume()
        binding.webQrLogin.loadUrl("https://www.douyin.com/user/self")

        qrLoginJob = lifecycleScope.launch {
            while (isActive && activeLayer == UiLayer.QR_LOGIN) {
                delay(1_500L)
                if (DouyinApi.isLoggedIn()) {
                    CookieManager.getInstance().flush()
                    binding.tvQrLoginStatus.text = "登录成功，正在同步推荐与关注..."
                    binding.webQrLogin.stopLoading()
                    binding.webQrLogin.loadUrl("about:blank")
                    if (feedItems.isNotEmpty()) {
                        recordRecentShown(feedItems)
                    }
                    navAdapter.updateEntries(currentTab, true)
                    closeOverlay()
                    webEngine.reloadForSession()
                    loadChannel(currentTab, isRefresh = true)
                    if (currentTab == ChannelTab.RECOMMEND) {
                        awaitingPassiveRefresh = true
                    }
                    Toast.makeText(this@MainActivity, "抖音扫码登录成功，正在同步新推荐", Toast.LENGTH_SHORT).show()
                    break
                }
            }
        }
    }

    private fun initWebCursor() {
        val w = binding.rootContainer.width.coerceAtLeast(1280)
        val h = binding.rootContainer.height.coerceAtLeast(720)
        webCursorX = w * 0.5f
        webCursorY = h * 0.5f
        binding.ivWebCursor.visibility = View.VISIBLE
        binding.ivWebCursor.x = webCursorX - binding.ivWebCursor.width / 2f
        binding.ivWebCursor.y = webCursorY - binding.ivWebCursor.height / 2f
    }

    private fun handleWebCursorKey(keyCode: Int, repeatCount: Int) {
        val w = binding.rootContainer.width.coerceAtLeast(1280).toFloat()
        val h = binding.rootContainer.height.coerceAtLeast(720).toFloat()
        val step = if (repeatCount >= 4) 68f else 36f
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                webCursorY = (webCursorY - step).coerceAtLeast(16f)
                if (webCursorY <= 56f) webEngine.scrollWebBy(0, -280)
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                webCursorY = (webCursorY + step).coerceAtMost(h - 16f)
                if (webCursorY >= h - 56f) webEngine.scrollWebBy(0, 280)
            }
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                webEngine.scrollWebBy(0, -420)
                return
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                webEngine.scrollWebBy(0, 420)
                return
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                webCursorX = (webCursorX - step).coerceAtLeast(16f)
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                webCursorX = (webCursorX + step).coerceAtMost(w - 16f)
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                webEngine.dispatchVirtualClick(webCursorX, webCursorY)
                return
            }
            else -> return
        }
        binding.ivWebCursor.x = webCursorX - binding.ivWebCursor.width / 2f
        binding.ivWebCursor.y = webCursorY - binding.ivWebCursor.height / 2f
    }

    private fun setupUpdateModal() {
        listOf(binding.btnUpdateNow, binding.btnUpdateLater, binding.btnUpdateSkip)
            .forEach { TvFocusEffects.attachButtonFocus(it, scale = 1.04f) }

        binding.btnUpdateNow.setOnClickListener {
            val rel = pendingReleaseInfo ?: return@setOnClickListener
            val readyApk = AppUpdater.getReadyApk(this, rel.versionName)
            if (readyApk != null) {
                launchApkInstaller(readyApk)
                return@setOnClickListener
            }
            if (isUpdatingApp) {
                Toast.makeText(this, "正在 4 线程极速下载中，可按「后台下载」继续看视频", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startApkDownloadAndInstall(rel, autoInstallOnFinish = true, openModalWhenReady = false)
        }
        binding.btnUpdateLater.setOnClickListener {
            closeOverlay()
        }
        binding.btnUpdateSkip.setOnClickListener {
            val rel = pendingReleaseInfo
            if (rel != null) {
                DtvApp.instance.prefs.skippedUpdateVersion = rel.versionName
                Toast.makeText(this, "已跳过 ${rel.tagName} 自动提醒", Toast.LENGTH_SHORT).show()
            }
            closeOverlay()
        }
    }

    private fun launchApkInstaller(apk: java.io.File) {
        if (AppUpdater.needsInstallPermission(this)) {
            binding.updateProgressContainer.visibility = View.VISIBLE
            binding.pbUpdateDownload.progress = 100
            binding.tvUpdateProgressLabel.text = "已下载完成，请允许安装未知应用后再次点击"
            binding.btnUpdateNow.text = "继续安装"
            binding.tvValCheckUpdate.text = "待授权"
            AppUpdater.openInstallPermissionSettings(this)
        } else {
            binding.updateProgressContainer.visibility = View.VISIBLE
            binding.pbUpdateDownload.progress = 100
            binding.tvUpdateProgressLabel.text = "安装包已就绪，正在拉起系统安装器..."
            binding.btnUpdateNow.text = "立即安装"
            binding.tvValCheckUpdate.text = "安装中"
            val launched = AppUpdater.installApk(this, apk)
            if (!launched) {
                Toast.makeText(this, "调起系统安装器失败，请检查未知来源安装权限", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openUpdateModal(release: AppUpdater.ReleaseInfo) {
        if (isFinishing || isDestroyed) return
        if (activeLayer != UiLayer.FEED && activeLayer != UiLayer.QUICK_MENU && activeLayer != UiLayer.UPDATE_DIALOG) {
            return
        }
        if (activeLayer == UiLayer.QUICK_MENU) {
            binding.quickMenuOverlay.visibility = View.GONE
        }
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.UPDATE_DIALOG
        val readyApk = AppUpdater.getReadyApk(this, release.versionName)
        binding.tvUpdateTitle.text = if (readyApk != null) {
            "新版本 ${release.tagName} 已就绪"
        } else {
            "发现新版本 ${release.tagName}"
        }
        binding.tvUpdateVersions.text = "当前版本 v${BuildConfig.VERSION_NAME}  ->  最新版本 ${release.tagName}"
        val cleanNotes = release.releaseNotes
            .replace(Regex("(?m)^#{1,6}\\s*"), "")
            .replace("**", "")
            .replace(Regex("(?m)^-\\s+"), "• ")
            .trim()
        binding.tvUpdateNotes.text = cleanNotes.ifBlank { "包含性能优化与问题修复，建议立即升级。" }
        when {
            readyApk != null -> {
                binding.updateProgressContainer.visibility = View.VISIBLE
                binding.pbUpdateDownload.progress = 100
                binding.tvUpdateProgressLabel.text = "100% · ${AppUpdater.formatMb(readyApk.length())} · 已后台预下载完成，点击秒装"
                binding.btnUpdateNow.text = "立即安装"
                binding.btnUpdateLater.text = "稍后再说"
            }
            isUpdatingApp -> {
                binding.updateProgressContainer.visibility = View.VISIBLE
                binding.btnUpdateNow.text = "下载中..."
                binding.btnUpdateLater.text = "后台下载"
            }
            else -> {
                binding.updateProgressContainer.visibility = View.GONE
                binding.pbUpdateDownload.progress = 0
                binding.btnUpdateNow.text = "立即更新"
                binding.btnUpdateLater.text = "稍后再说"
            }
        }
        binding.updateOverlay.visibility = View.VISIBLE
        syncFocusTraps()
        binding.btnUpdateNow.requestFocus()
    }

    private fun checkForAppUpdate(silent: Boolean) {
        if (isUpdatingApp) {
            if (!silent) {
                pendingReleaseInfo?.let { openUpdateModal(it) }
            }
            return
        }
        lastUpdateCheckMs = System.currentTimeMillis()
        if (!silent) {
            binding.tvValCheckUpdate.text = "检查中..."
        }
        lifecycleScope.launch {
            val latest = AppUpdater.checkLatestRelease(BuildConfig.VERSION_NAME)
            if (latest != null) {
                pendingReleaseInfo = latest
                val skipped = DtvApp.instance.prefs.skippedUpdateVersion
                if (silent && skipped == latest.versionName) {
                    binding.tvValCheckUpdate.text = "更新 ${latest.tagName}"
                    return@launch
                }
                val readyApk = AppUpdater.getReadyApk(this@MainActivity, latest.versionName)
                if (readyApk != null) {
                    binding.tvValCheckUpdate.text = "安装 ${latest.tagName}"
                    openUpdateModal(latest)
                } else if (silent) {
                    // Silent background pre-download: never block watching with a 0% spinner!
                    binding.tvValCheckUpdate.text = "预载 ${latest.tagName}"
                    startApkDownloadAndInstall(
                        release = latest,
                        autoInstallOnFinish = false,
                        openModalWhenReady = true
                    )
                } else {
                    binding.tvValCheckUpdate.text = "更新 ${latest.tagName}"
                    openUpdateModal(latest)
                }
            } else {
                if (!silent) {
                    binding.tvValCheckUpdate.text = "已最新"
                    Toast.makeText(this@MainActivity, "当前已是最新版本 v${BuildConfig.VERSION_NAME}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun startApkDownloadAndInstall(
        release: AppUpdater.ReleaseInfo,
        autoInstallOnFinish: Boolean,
        openModalWhenReady: Boolean
    ) {
        if (isUpdatingApp) return
        isUpdatingApp = true
        if (activeLayer == UiLayer.UPDATE_DIALOG) {
            binding.updateProgressContainer.visibility = View.VISIBLE
            binding.pbUpdateDownload.progress = 0
            binding.tvUpdateProgressLabel.text = "正在 4 线程测速并并发下载..."
            binding.btnUpdateNow.text = "下载中..."
            binding.btnUpdateLater.text = "后台下载"
        }
        binding.tvValCheckUpdate.text = "下载 0%"

        updateDownloadJob?.cancel()
        updateDownloadJob = lifecycleScope.launch {
            val apk = AppUpdater.downloadApk(this@MainActivity, release) { p ->
                runOnUiThread {
                    binding.pbUpdateDownload.progress = p.percent
                    val sizePart = if (p.totalBytes > 0L) {
                        "${AppUpdater.formatMb(p.downloadedBytes)} / ${AppUpdater.formatMb(p.totalBytes)} · "
                    } else {
                        ""
                    }
                    binding.tvUpdateProgressLabel.text =
                        "${p.percent}% · $sizePart${AppUpdater.formatSpeed(p.speedBytesPerSec)} · ${p.mirrorLabel}"
                    binding.tvValCheckUpdate.text = "下载 ${p.percent}%"
                }
            }
            isUpdatingApp = false
            if (apk != null) {
                binding.pbUpdateDownload.progress = 100
                binding.tvValCheckUpdate.text = "安装 ${release.tagName}"
                if (autoInstallOnFinish || activeLayer == UiLayer.UPDATE_DIALOG) {
                    launchApkInstaller(apk)
                } else if (openModalWhenReady && activeLayer == UiLayer.FEED) {
                    openUpdateModal(release)
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "新版本 ${release.tagName} 已后台下载就绪，菜单键可立即安装",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else {
                if (activeLayer == UiLayer.UPDATE_DIALOG) {
                    binding.tvUpdateProgressLabel.text = "下载失败，请检查网络后点击重试"
                    binding.btnUpdateNow.text = "重试下载"
                    binding.btnUpdateLater.text = "稍后再说"
                }
                binding.tvValCheckUpdate.text = "重试 ${release.tagName}"
            }
        }
    }

    companion object {
        private const val HUD_AUTO_HIDE_DELAY_MS = 4_000L
        private const val MAX_LIVE_RECONNECT = 3
        private const val AUDIO_FADE_IN_MS = 220L
        private const val UPDATE_CHECK_INTERVAL_MS = 15L * 60L * 1000L
    }
}
