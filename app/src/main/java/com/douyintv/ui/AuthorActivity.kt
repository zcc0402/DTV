package com.douyintv.ui

import android.os.Bundle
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

    private val worksAdapter: MediaCardAdapter by lazy { MediaCardAdapter { index, _ ->
        val items = worksAdapter.currentItems()
        if (items.isNotEmpty()) {
            val title = currentAuthor?.nickname?.ifBlank { "博主作品" } ?: "博主作品"
            SessionFeedBridge.setPending(title, items, index)
            finish()
        }
    } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAuthorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        secUid = intent.getStringExtra(EXTRA_SEC_UID).orEmpty()
        uid = intent.getStringExtra(EXTRA_UID).orEmpty()
        val initialName = intent.getStringExtra(EXTRA_NICKNAME).orEmpty()

        binding.tvProfileName.text = initialName.ifBlank { "博主主页" }
        binding.rvAuthorWorks.layoutManager = GridLayoutManager(this, 4)
        binding.rvAuthorWorks.itemAnimator = null
        binding.rvAuthorWorks.adapter = worksAdapter
        TvFocusEffects.attachButtonFocus(binding.btnProfileFollow)

        binding.btnProfileFollow.setOnClickListener { toggleFollow() }

        loadAuthorData()
    }

    private fun loadAuthorData() {
        if (secUid.isBlank()) return
        lifecycleScope.launch {
            val profile = DouyinApi.fetchAuthorProfile(secUid)
            if (profile != null) {
                currentAuthor = profile
                uid = profile.uid.ifBlank { uid }
                binding.ivProfileAvatar.load(profile.avatarUrl)
                binding.tvProfileName.text = profile.nickname
                binding.tvProfileStats.text =
                    "粉丝 ${FormatUtils.formatCount(profile.followerCount)} · 获赞 ${FormatUtils.formatCount(profile.totalFavorited)} · 作品 ${profile.awemeCount}"
                binding.tvProfileBio.text = profile.signature.ifBlank { "暂无简介" }
                binding.btnProfileFollow.text = if (profile.isFollowed) "已关注" else "关注"
            }

            val works = DouyinApi.fetchAuthorPosts(secUid)
            worksAdapter.submitList(works.items)
            if (works.items.isNotEmpty()) {
                TvFocusEffects.focusRecyclerPosition(binding.rvAuthorWorks, 0)
            } else {
                Toast.makeText(this@AuthorActivity, "暂未获取到该博主公开作品", Toast.LENGTH_SHORT).show()
                binding.btnProfileFollow.requestFocus()
            }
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
            } else {
                Toast.makeText(this@AuthorActivity, "操作失败，请先扫码登录", Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        const val EXTRA_SEC_UID = "extra_sec_uid"
        const val EXTRA_UID = "extra_uid"
        const val EXTRA_NICKNAME = "extra_nickname"
    }
}
