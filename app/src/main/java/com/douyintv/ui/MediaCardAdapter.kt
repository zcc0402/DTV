package com.douyintv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.douyintv.databinding.ItemMediaCardBinding
import com.douyintv.model.AuthorInfo
import com.douyintv.model.AwemeItem
import com.douyintv.model.AwemeType
import com.douyintv.model.FormatUtils

class MediaCardAdapter(
    private val onItemClick: (Int, AwemeItem) -> Unit
) : RecyclerView.Adapter<MediaCardAdapter.Holder>() {

    private val items = mutableListOf<AwemeItem>()

    fun submitList(newItems: List<AwemeItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun currentItems(): List<AwemeItem> = items.toList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemMediaCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        TvFocusEffects.attachCardFocus(binding.root)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.bind(item)
        holder.itemView.setOnClickListener { onItemClick(position, item) }
    }

    override fun getItemCount(): Int = items.size

    class Holder(private val binding: ItemMediaCardBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: AwemeItem) {
            binding.ivCardCover.load(item.displayCoverUrl)
            binding.tvCardTitle.text = item.desc.ifBlank { item.author.nickname }
            binding.tvCardMeta.text = when (item.type) {
                AwemeType.LIVE -> "${item.author.nickname} · ${FormatUtils.formatCount(item.liveRoom?.userCount ?: 0L)} 在看"
                else -> "${item.author.nickname} · ${FormatUtils.formatCount(item.stats.diggCount)} 赞"
            }
            when (item.type) {
                AwemeType.IMAGE_POST -> {
                    binding.tvCardBadge.visibility = View.VISIBLE
                    binding.tvCardBadge.text = "图文 ${item.images.size}图"
                }
                AwemeType.LIVE -> {
                    binding.tvCardBadge.visibility = View.VISIBLE
                    binding.tvCardBadge.text = "LIVE"
                }
                AwemeType.VIDEO -> {
                    if (item.video.durationMs > 0L) {
                        binding.tvCardBadge.visibility = View.VISIBLE
                        binding.tvCardBadge.text = FormatUtils.formatDuration(item.video.durationMs)
                    } else {
                        binding.tvCardBadge.visibility = View.GONE
                    }
                }
            }
        }
    }
}

class AuthorCardAdapter(
    private val onAuthorClick: (AuthorInfo) -> Unit
) : RecyclerView.Adapter<AuthorCardAdapter.Holder>() {

    private val users = mutableListOf<AuthorInfo>()

    fun submitList(newUsers: List<AuthorInfo>) {
        users.clear()
        users.addAll(newUsers)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemMediaCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        TvFocusEffects.attachCardFocus(binding.root)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val user = users[position]
        holder.bind(user)
        holder.itemView.setOnClickListener { onAuthorClick(user) }
    }

    override fun getItemCount(): Int = users.size

    class Holder(private val binding: ItemMediaCardBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(user: AuthorInfo) {
            binding.ivCardCover.load(user.avatarUrl)
            binding.tvCardTitle.text = user.nickname
            binding.tvCardMeta.text = "粉丝 ${FormatUtils.formatCount(user.followerCount)}"
            binding.tvCardBadge.visibility = View.VISIBLE
            binding.tvCardBadge.text = "博主"
        }
    }
}
