package com.douyintv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.douyintv.databinding.ItemCommentBinding
import com.douyintv.model.CommentItem
import com.douyintv.model.FormatUtils

class CommentAdapter(
    private val onExpandReplies: (Int, CommentItem) -> Unit,
    private val onNearBottom: () -> Unit = {}
) : RecyclerView.Adapter<CommentAdapter.Holder>() {

    private val items = mutableListOf<CommentItem>()
    private val loadingPositions = hashSetOf<Int>()
    private val expandedPositions = hashSetOf<Int>()
    private val emptyHintPositions = hashSetOf<Int>()

    fun submitList(newItems: List<CommentItem>) {
        items.clear()
        items.addAll(newItems)
        loadingPositions.clear()
        expandedPositions.clear()
        emptyHintPositions.clear()
        notifyDataSetChanged()
    }

    fun appendComments(newItems: List<CommentItem>) {
        if (newItems.isEmpty()) return
        val existingIds = items.map { it.cid }.toHashSet()
        val fresh = newItems.filter { it.cid !in existingIds }
        if (fresh.isEmpty()) return
        val start = items.size
        items.addAll(fresh)
        notifyItemRangeInserted(start, fresh.size)
    }

    fun markLoadingReplies(position: Int) {
        if (position !in items.indices) return
        loadingPositions.add(position)
        emptyHintPositions.remove(position)
        notifyItemChanged(position)
    }

    fun updateReplies(position: Int, replies: List<CommentItem>) {
        if (position !in items.indices) return
        loadingPositions.remove(position)
        if (replies.isEmpty()) {
            emptyHintPositions.add(position)
        } else {
            emptyHintPositions.remove(position)
            expandedPositions.add(position)
            items[position] = items[position].copy(replies = replies)
        }
        notifyItemChanged(position)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemCommentBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        binding.root.isFocusable = true
        binding.root.isClickable = true
        TvFocusEffects.attachButtonFocus(binding.root, scale = 1.02f)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        if (items.size >= 5 && position >= items.size - 3) {
            onNearBottom()
        }
        val comment = items[position]
        val locationSuffix = if (comment.ipLabel.isNotBlank()) " · ${comment.ipLabel}" else ""
        holder.binding.tvCommentAuthor.text = "${comment.userName}$locationSuffix"
        holder.binding.tvCommentLikes.text = "${FormatUtils.formatCount(comment.diggCount)} 赞"
        holder.binding.tvCommentText.text = comment.text

        when {
            position in loadingPositions -> {
                holder.binding.tvCommentReplies.visibility = View.VISIBLE
                holder.binding.tvCommentReplies.text = "正在展开回复..."
            }
            position in expandedPositions && comment.replies.isNotEmpty() -> {
                val replyText = comment.replies.joinToString("\n") { r ->
                    "${r.userName}：${r.text}"
                }
                holder.binding.tvCommentReplies.visibility = View.VISIBLE
                holder.binding.tvCommentReplies.text = "$replyText\n（按确认键收起回复）"
            }
            position in emptyHintPositions -> {
                holder.binding.tvCommentReplies.visibility = View.VISIBLE
                holder.binding.tvCommentReplies.text = "暂未拉取到二级回复（扫码登录后可完整查看）"
            }
            comment.replyTotal > 0 -> {
                holder.binding.tvCommentReplies.visibility = View.VISIBLE
                holder.binding.tvCommentReplies.text = "按确认键展开 ${comment.replyTotal} 条回复"
            }
            else -> {
                holder.binding.tvCommentReplies.visibility = View.GONE
            }
        }

        holder.itemView.setOnClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos == RecyclerView.NO_POSITION) return@setOnClickListener
            val current = items[adapterPos]
            if (adapterPos in expandedPositions) {
                expandedPositions.remove(adapterPos)
                notifyItemChanged(adapterPos)
            } else if (current.replies.isNotEmpty()) {
                expandedPositions.add(adapterPos)
                notifyItemChanged(adapterPos)
            } else if (current.replyTotal > 0 && adapterPos !in loadingPositions) {
                markLoadingReplies(adapterPos)
                onExpandReplies(adapterPos, current)
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemCommentBinding) : RecyclerView.ViewHolder(binding.root)
}
