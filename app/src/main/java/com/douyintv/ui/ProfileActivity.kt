package com.douyintv.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.douyintv.DtvApp
import com.douyintv.R
import com.douyintv.api.DouyinApi
import com.douyintv.data.SessionFeedBridge
import com.douyintv.databinding.ActivityProfileBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class ProfileActivity : AppCompatActivity() {

    private enum class Tab { HISTORY, LIKES, COLLECTIONS }

    private lateinit var binding: ActivityProfileBinding
    private var currentTab = Tab.HISTORY
    private var selfSecUid: String = ""
    private var tabLoadJob: Job? = null
    private var tabCursor: Long = 0L
    private var tabHasMore: Boolean = false
    private var isLoadingMore: Boolean = false
    private var clearConfirmDeadlineMs: Long = 0L

    private val adapter: MediaCardAdapter by lazy {
        MediaCardAdapter(
            onItemClick = { index, _ ->
                val items = adapter.currentItems()
                if (items.isNotEmpty()) {
                    val title = when (currentTab) {
                        Tab.HISTORY -> "观看历史"
                        Tab.LIKES -> "我的喜欢"
                        Tab.COLLECTIONS -> "我的收藏"
                    }
                    SessionFeedBridge.setPending(title, items, index)
                    finish()
                }
            },
            onNearBottom = { loadMoreCurrentTab() }
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rvMyItems.layoutManager = GridLayoutManager(this, 4)
        binding.rvMyItems.itemAnimator = null
        binding.rvMyItems.adapter = adapter
        listOf(binding.tabHistory, binding.tabLikes, binding.tabCollections, binding.btnClearHistory)
            .forEach { TvFocusEffects.attachButtonFocus(it) }

        binding.tabHistory.setOnClickListener { selectTab(Tab.HISTORY) }
        binding.tabLikes.setOnClickListener { selectTab(Tab.LIKES) }
        binding.tabCollections.setOnClickListener { selectTab(Tab.COLLECTIONS) }
        binding.btnClearHistory.setOnClickListener { handleClearHistoryClick() }

        val loggedIn = DouyinApi.isLoggedIn()
        binding.tvLoginStatus.text = if (loggedIn) "已登录" else "未登录（仅本地历史可用）"

        if (loggedIn) {
            lifecycleScope.launch {
                val self = DouyinApi.fetchSelfProfile()
                if (self != null) {
                    selfSecUid = self.secUid
                    binding.tvLoginStatus.text = "已登录：${self.nickname}"
                }
            }
        }

        selectTab(Tab.HISTORY)
        binding.tabHistory.requestFocus()
    }

    private fun handleClearHistoryClick() {
        val now = System.currentTimeMillis()
        if (now > clearConfirmDeadlineMs) {
            clearConfirmDeadlineMs = now + 4_000L
            binding.btnClearHistory.text = "确认清空?"
            Toast.makeText(this, "再按一次确认清空全部观看历史", Toast.LENGTH_SHORT).show()
            binding.btnClearHistory.postDelayed({
                if (System.currentTimeMillis() >= clearConfirmDeadlineMs) {
                    binding.btnClearHistory.text = "清空历史"
                }
            }, 4_100L)
            return
        }
        clearConfirmDeadlineMs = 0L
        binding.btnClearHistory.text = "清空历史"
        DtvApp.instance.historyStore.clear()
        if (currentTab == Tab.HISTORY) {
            showList(emptyList(), "已清空本地观看历史")
        }
        Toast.makeText(this, "已清空观看历史", Toast.LENGTH_SHORT).show()
    }

    private fun selectTab(tab: Tab) {
        tabLoadJob?.cancel()
        currentTab = tab
        tabCursor = 0L
        tabHasMore = false
        isLoadingMore = false
        clearConfirmDeadlineMs = 0L
        binding.btnClearHistory.text = "清空历史"

        binding.tabHistory.isSelected = tab == Tab.HISTORY
        binding.tabLikes.isSelected = tab == Tab.LIKES
        binding.tabCollections.isSelected = tab == Tab.COLLECTIONS

        val showClear = (tab == Tab.HISTORY)
        binding.btnClearHistory.visibility = if (showClear) View.VISIBLE else View.GONE
        binding.tabCollections.nextFocusRightId = if (showClear) R.id.btnClearHistory else R.id.tabCollections
        binding.rvMyItems.nextFocusUpId = when (tab) {
            Tab.HISTORY -> R.id.tabHistory
            Tab.LIKES -> R.id.tabLikes
            Tab.COLLECTIONS -> R.id.tabCollections
        }

        when (tab) {
            Tab.HISTORY -> {
                val items = DtvApp.instance.historyStore.loadAll().map { it.item }
                showList(items, "暂无本地观看历史")
            }
            Tab.LIKES -> {
                if (!DouyinApi.isLoggedIn()) {
                    showList(emptyList(), "请先在主界面左侧导航选择「扫码登录」")
                    return
                }
                showList(emptyList(), "正在加载我的喜欢...")
                tabLoadJob = lifecycleScope.launch {
                    if (selfSecUid.isBlank()) {
                        selfSecUid = DouyinApi.fetchSelfProfile()?.secUid.orEmpty()
                    }
                    val resp = if (selfSecUid.isNotBlank()) {
                        DouyinApi.fetchMyLikes(selfSecUid, maxCursor = 0L)
                    } else {
                        null
                    }
                    if (currentTab != Tab.LIKES) return@launch
                    tabCursor = resp?.maxCursor ?: 0L
                    tabHasMore = resp?.hasMore == true && !resp.items.isNullOrEmpty()
                    showList(resp?.items.orEmpty(), "暂无喜欢记录或未公开")
                }
            }
            Tab.COLLECTIONS -> {
                if (!DouyinApi.isLoggedIn()) {
                    showList(emptyList(), "请先在主界面左侧导航选择「扫码登录」")
                    return
                }
                showList(emptyList(), "正在加载我的收藏...")
                tabLoadJob = lifecycleScope.launch {
                    val resp = DouyinApi.fetchMyCollections(cursor = 0L)
                    if (currentTab != Tab.COLLECTIONS) return@launch
                    tabCursor = resp.maxCursor
                    tabHasMore = resp.hasMore && resp.items.isNotEmpty()
                    showList(resp.items, "暂无收藏记录")
                }
            }
        }
    }

    private fun loadMoreCurrentTab() {
        if (currentTab == Tab.HISTORY || isLoadingMore || !tabHasMore || tabCursor <= 0L) return
        val tab = currentTab
        isLoadingMore = true
        lifecycleScope.launch {
            val resp = when (tab) {
                Tab.LIKES -> if (selfSecUid.isNotBlank()) DouyinApi.fetchMyLikes(selfSecUid, maxCursor = tabCursor) else null
                Tab.COLLECTIONS -> DouyinApi.fetchMyCollections(cursor = tabCursor)
                Tab.HISTORY -> null
            }
            isLoadingMore = false
            if (currentTab != tab || resp == null) return@launch
            tabCursor = resp.maxCursor
            tabHasMore = resp.hasMore && resp.items.isNotEmpty()
            adapter.appendItems(resp.items)
        }
    }

    private fun showList(items: List<com.douyintv.model.AwemeItem>, emptyMessage: String) {
        adapter.submitList(items)
        if (items.isEmpty()) {
            binding.tvMyEmpty.visibility = View.VISIBLE
            binding.tvMyEmpty.text = emptyMessage
        } else {
            binding.tvMyEmpty.visibility = View.GONE
        }
    }

    override fun onDestroy() {
        tabLoadJob?.cancel()
        super.onDestroy()
    }
}
