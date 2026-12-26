package com.douyintv.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.douyintv.R
import com.douyintv.api.DouyinApi
import com.douyintv.data.DouyinLinkParser
import com.douyintv.data.LanSearchServer
import com.douyintv.data.SessionFeedBridge
import com.douyintv.databinding.ActivitySearchBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SearchActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySearchBinding
    private var lanServer: LanSearchServer? = null
    private var showingUsers: Boolean = false

    private val hotWordAdapter = HotWordAdapter { word ->
        binding.etSearchQuery.setText(word)
        binding.etSearchQuery.setSelection(word.length)
        runSearch()
    }

    private val videoAdapter: MediaCardAdapter by lazy {
        MediaCardAdapter { index, _ ->
            val items = videoAdapter.currentItems()
            if (items.isNotEmpty()) {
                val query = binding.etSearchQuery.text?.toString().orEmpty()
                SessionFeedBridge.setPending("搜索：$query", items, index)
                finish()
            }
        }
    }

    private val userAdapter = AuthorCardAdapter { author ->
        val intent = Intent(this, AuthorActivity::class.java).apply {
            putExtra(AuthorActivity.EXTRA_SEC_UID, author.secUid)
            putExtra(AuthorActivity.EXTRA_UID, author.uid)
            putExtra(AuthorActivity.EXTRA_NICKNAME, author.nickname)
        }
        startActivity(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rvHotSearch.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvHotSearch.itemAnimator = null
        binding.rvHotSearch.adapter = hotWordAdapter

        binding.rvSearchResults.layoutManager = GridLayoutManager(this, 3)
        binding.rvSearchResults.itemAnimator = null
        binding.rvSearchResults.adapter = videoAdapter

        listOf(binding.btnDoSearch, binding.btnClearSearch, binding.tabVideos, binding.tabUsers).forEach {
            TvFocusEffects.attachButtonFocus(it)
        }
        updateTabSelection()

        binding.btnDoSearch.setOnClickListener { runSearch() }
        binding.btnClearSearch.setOnClickListener {
            binding.etSearchQuery.setText("")
            videoAdapter.submitList(emptyList())
            userAdapter.submitList(emptyList())
            binding.tvSearchStatus.text = "已清空搜索词，可输入关键词或点选热搜"
            binding.etSearchQuery.requestFocus()
        }
        binding.etSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch()
                true
            } else {
                false
            }
        }

        binding.tabVideos.setOnClickListener {
            showingUsers = false
            updateTabSelection()
            binding.rvSearchResults.adapter = videoAdapter
            if (!binding.etSearchQuery.text.isNullOrBlank()) runSearch()
        }

        binding.tabUsers.setOnClickListener {
            showingUsers = true
            updateTabSelection()
            binding.rvSearchResults.adapter = userAdapter
            if (!binding.etSearchQuery.text.isNullOrBlank()) runSearch()
        }

        startLanQrServer()
        loadHotSearchWords()
        binding.btnDoSearch.requestFocus()
    }

    private fun loadHotSearchWords() {
        lifecycleScope.launch {
            val words = DouyinApi.fetchHotSearchList(12)
            if (words.isNotEmpty()) {
                hotWordAdapter.submit(words)
                binding.hotSearchContainer.visibility = View.VISIBLE
                binding.etSearchQuery.nextFocusDownId = R.id.rvHotSearch
                binding.btnDoSearch.nextFocusDownId = R.id.rvHotSearch
                binding.btnClearSearch.nextFocusDownId = R.id.rvHotSearch
                binding.tabVideos.nextFocusDownId = R.id.rvHotSearch
                binding.tabUsers.nextFocusDownId = R.id.rvHotSearch
                binding.rvSearchResults.nextFocusUpId = R.id.rvHotSearch
            }
        }
    }

    private fun startLanQrServer() {
        lanServer = LanSearchServer(
            onKeywordReceived = { keyword ->
                runOnUiThread {
                    binding.etSearchQuery.setText(keyword)
                    runSearch()
                }
            },
            onLinkPushed = { url ->
                runOnUiThread {
                    openPushedLink(url)
                }
            }
        )
        lifecycleScope.launch {
            val url = withContext(Dispatchers.IO) { lanServer?.start() }
            if (!url.isNullOrBlank()) {
                binding.tvLanUrl.text = url
                val bmp = withContext(Dispatchers.Default) { LanSearchServer.generateQrBitmap(url) }
                if (bmp != null) {
                    binding.ivLanQr.setImageBitmap(bmp)
                }
            } else {
                binding.tvLanUrl.text = "未检测到局域网 IP"
            }
        }
    }

    private fun openPushedLink(url: String) {
        Toast.makeText(this, "收到手机推送链接，正在打开播放...", Toast.LENGTH_SHORT).show()
        SessionFeedBridge.setPendingUrl(url)
        finish()
    }

    private fun updateTabSelection() {
        binding.tabVideos.isSelected = !showingUsers
        binding.tabUsers.isSelected = showingUsers
    }

    private fun runSearch() {
        val keyword = binding.etSearchQuery.text?.toString()?.trim().orEmpty()
        if (keyword.isBlank()) return
        val extractedUrl = DouyinLinkParser.extractDouyinUrl(keyword)
        if (extractedUrl != null) {
            openPushedLink(extractedUrl)
            return
        }
        binding.tvSearchStatus.text = "正在搜索「$keyword」..."

        lifecycleScope.launch {
            val result = if (showingUsers) {
                DouyinApi.searchUsers(keyword)
            } else {
                DouyinApi.searchVideos(keyword)
            }

            if (showingUsers) {
                userAdapter.submitList(result.users)
                binding.tvSearchStatus.text = if (result.users.isEmpty()) {
                    "未找到相关博主，可先扫码登录提升搜索成功率"
                } else {
                    "找到 ${result.users.size} 位博主"
                }
            } else {
                videoAdapter.submitList(result.videos)
                binding.tvSearchStatus.text = if (result.videos.isEmpty()) {
                    "未找到相关作品，可先扫码登录提升搜索成功率"
                } else {
                    "找到 ${result.videos.size} 条作品，按确认键直接播放"
                }
            }
        }
    }

    override fun onDestroy() {
        lanServer?.stop()
        lanServer = null
        super.onDestroy()
    }

    private class HotWordAdapter(
        private val onClickWord: (String) -> Unit
    ) : RecyclerView.Adapter<HotWordAdapter.ChipHolder>() {

        private val words = mutableListOf<String>()

        fun submit(list: List<String>) {
            words.clear()
            words.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChipHolder {
            val density = parent.resources.displayMetrics.density
            val tv = TextView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    (34 * density).toInt()
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
                setBackgroundResource(R.drawable.bg_focus_pill)
                setTextColor(ContextCompat.getColorStateList(context, R.color.color_pill_text))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding((14 * density).toInt(), 0, (14 * density).toInt(), 0)
                isFocusable = true
                isClickable = true
                TvFocusEffects.attachButtonFocus(this, scale = 1.05f)
            }
            return ChipHolder(tv)
        }

        override fun onBindViewHolder(holder: ChipHolder, position: Int) {
            val word = words[position]
            holder.tv.text = "${position + 1}. $word"
            holder.tv.setOnClickListener { onClickWord(word) }
        }

        override fun getItemCount(): Int = words.size

        class ChipHolder(val tv: TextView) : RecyclerView.ViewHolder(tv)
    }
}
