package com.douyintv.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.douyintv.DtvApp
import com.douyintv.api.DouyinApi
import com.douyintv.data.SessionFeedBridge
import com.douyintv.databinding.ActivityProfileBinding
import kotlinx.coroutines.launch

class ProfileActivity : AppCompatActivity() {

    private enum class Tab { HISTORY, LIKES, COLLECTIONS }

    private lateinit var binding: ActivityProfileBinding
    private var currentTab = Tab.HISTORY
    private var selfSecUid: String = ""

    private val adapter: MediaCardAdapter by lazy { MediaCardAdapter { index, _ ->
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
    } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rvMyItems.layoutManager = GridLayoutManager(this, 4)
        binding.rvMyItems.itemAnimator = null
        binding.rvMyItems.adapter = adapter
        listOf(binding.tabHistory, binding.tabLikes, binding.tabCollections, binding.btnClearHistory).forEach { TvFocusEffects.attachButtonFocus(it) }

        binding.tabHistory.setOnClickListener { selectTab(Tab.HISTORY) }
        binding.tabLikes.setOnClickListener { selectTab(Tab.LIKES) }
        binding.tabCollections.setOnClickListener { selectTab(Tab.COLLECTIONS) }
        binding.btnClearHistory.setOnClickListener {
            DtvApp.instance.historyStore.clear()
            if (currentTab == Tab.HISTORY) {
                showList(emptyList(), "已清空本地观看历史")
            }
            Toast.makeText(this, "已清空观看历史", Toast.LENGTH_SHORT).show()
        }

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

    private fun selectTab(tab: Tab) {
        currentTab = tab
        binding.tabHistory.isSelected = tab == Tab.HISTORY
        binding.tabLikes.isSelected = tab == Tab.LIKES
        binding.tabCollections.isSelected = tab == Tab.COLLECTIONS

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
                lifecycleScope.launch {
                    if (selfSecUid.isBlank()) {
                        selfSecUid = DouyinApi.fetchSelfProfile()?.secUid.orEmpty()
                    }
                    val resp = if (selfSecUid.isNotBlank()) {
                        DouyinApi.fetchMyLikes(selfSecUid)
                    } else {
                        null
                    }
                    showList(resp?.items.orEmpty(), "暂无喜欢记录或未公开")
                }
            }
            Tab.COLLECTIONS -> {
                if (!DouyinApi.isLoggedIn()) {
                    showList(emptyList(), "请先在主界面左侧导航选择「扫码登录」")
                    return
                }
                lifecycleScope.launch {
                    val resp = DouyinApi.fetchMyCollections()
                    showList(resp.items, "暂无收藏记录")
                }
            }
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
}
