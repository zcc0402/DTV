package com.douyintv.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import coil.load
import com.douyintv.api.DouyinApi
import com.douyintv.data.SessionFeedBridge
import com.douyintv.databinding.ActivityAuthorBinding
import com.douyintv.model.AuthorInfo
import com.douyintv.model.FormatUtils
import kotlinx.coroutines.launch

class AuthorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAuthorBinding
    private var secUid: String = ""
    private var uid: String = ""
    private var currentAuthor: AuthorInfo? = null
    private var worksCursor: Long = 0L
    private var worksHasMore: Boolean = false
    private var isLoadingMore: Boolean = false

    private val worksAdapter: MediaCardAdapter by lazy {
        MediaCardAdapter(
            onItemClick = { index, _ ->
                val items = worksAdapter.currentItems()
                if (items.isNotEmpty()) {
                    val title = currentAuthor?.nickname?.ifBlank { "博主作品" } ?: "博主作品"
                    SessionFeedBridge.setPending(title, items, index)
                    finish()
                }
            },
            onNearBottom = { loadMoreWorks() }
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAuthorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        secUid = intent.getStringExtra(EXTRA_SEC_UID).orEmpty()
        uid = intent.getStringExtra(EXTRA_UID).orEmpty()
        val initialName = intent.getStringExtra(EXTRA_NICKNAME).orEmpty()

        binding.tvProfileName.text = initialName.ifBlank { "博主主页" }
        TvFocusEffects.applyCircleClip(binding.ivProfileAvatar)
        binding.rvAuthorWorks.layoutManager = GridLayoutManager(this, 4)
        binding.rvAuthorWorks.itemAnimator = null
        binding.rvAuthorWorks.adapter = worksAdapter
        TvFocusEffects.attachButtonFocus(binding.btnProfileFollow)

        binding.btnProfileFollow.setOnClickListener { toggleFollow() }

        loadAuthorData()
    }

    private fun loadAuthorData() {
        if (secUid.isBlank()) {
            binding.tvAuthorEmpty.visibility = View.VISIBLE
            binding.tvAuthorEmpty.text = "缺少博主标识信息"
            return
        }
        binding.tvAuthorEmpty.visibility = View.VISIBLE
        binding.tvAuthorEmpty.text = "正在加载博主作品..."

        lifecycleScope.launch {
            val profile = DouyinApi.fetchAuthorProfile(secUid)
            if (profile != null) {
                currentAuthor = profile
                uid = profile.uid.ifBlank { uid }
                if (profile.avatarUrl.isNotBlank()) {
                    binding.ivProfileAvatar.load(profile.avatarUrl)
                }
                binding.tvProfileName.text = profile.nickname
                binding.tvProfileStats.text =
                    "粉丝 ${FormatUtils.formatCount(profile.followerCount)} · 获赞 ${FormatUtils.formatCount(profile.totalFavorited)} · 作品 ${profile.awemeCount}"
                binding.tvProfileBio.text = profile.signature.ifBlank { "暂无简介" }
                binding.btnProfileFollow.text = if (profile.isFollowed) "已关注" else "关注"
            }

            val works = DouyinApi.fetchAuthorPosts(secUid, maxCursor = 0L)
            worksCursor = works.maxCursor
            worksHasMore = works.hasMore && works.items.isNotEmpty()
            worksAdapter.submitList(works.items)
            if (works.items.isNotEmpty()) {
                binding.tvAuthorEmpty.visibility = View.GONE
                TvFocusEffects.focusRecyclerPosition(binding.rvAuthorWorks, 0)
            } else {
                binding.tvAuthorEmpty.visibility = View.VISIBLE
                binding.tvAuthorEmpty.text = "暂未获取到该博主公开作品（扫码登录后可查看更完整内容）"
                binding.btnProfileFollow.requestFocus()
            }
        }
    }

    private fun loadMoreWorks() {
        if (isLoadingMore || !worksHasMore || secUid.isBlank() || worksCursor <= 0L) return
        isLoadingMore = true
        lifecycleScope.launch {
            val works = DouyinApi.fetchAuthorPosts(secUid, maxCursor = worksCursor)
            isLoadingMore = false
            worksCursor = works.maxCursor
            worksHasMore = works.hasMore && works.items.isNotEmpty()
            worksAdapter.appendItems(works.items)
        }
    }

    private fun toggleFollow() {
        val author = currentAuthor ?: run {
            Toast.makeText(this, "正在加载博主信息，请稍后再试", Toast.LENGTH_SHORT).show()
            return
        }
        val nextState = !author.isFollowed
        lifecycleScope.launch {
            val ok = DouyinApi.setFollow(uid.ifBlank { author.uid }, secUid, nextState)
            if (ok) {
                currentAuthor = author.copy(isFollowed = nextState)
                binding.btnProfileFollow.text = if (nextState) "已关注" else "关注"
                Toast.makeText(this@AuthorActivity, if (nextState) "已关注" else "已取消关注", Toast.LENGTH_SHORT).show()
            } else {
                val msg = if (DouyinApi.isLoggedIn()) {
                    "关注操作暂未生效，请稍后再试"
                } else {
                    "关注需要先扫码登录"
                }
                Toast.makeText(this@AuthorActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        const val EXTRA_SEC_UID = "extra_sec_uid"
        const val EXTRA_UID = "extra_uid"
        const val EXTRA_NICKNAME = "extra_nickname"
    }
}
