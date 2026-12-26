package com.douyintv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.douyintv.databinding.ItemCommentBinding
import com.douyintv.model.CommentItem
import com.douyintv.model.FormatUtils

class CommentAdapter(
    private val onExpandReplies: (Int, CommentItem) -> Unit
) : RecyclerView.Adapter<CommentAdapter.Holder>() {

    private val items = mutableListOf<CommentItem>()

    fun submitList(newItems: List<CommentItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun updateReplies(position: Int, replies: List<CommentItem>) {
        if (position !in items.indices) return
        items[position] = items[position].copy(replies = replies)
        notifyItemChanged(position)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemCommentBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        TvFocusEffects.attachButtonFocus(binding.root, scale = 1.02f)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val comment = items[position]
        val locationSuffix = if (comment.ipLabel.isNotBlank()) " · ${comment.ipLabel}" else ""
        holder.binding.tvCommentAuthor.text = "${comment.userName}$locationSuffix"
        holder.binding.tvCommentLikes.text = "${FormatUtils.formatCount(comment.diggCount)} 赞"
        holder.binding.tvCommentText.text = comment.text

        if (comment.replies.isNotEmpty()) {
            val replyText = comment.replies.joinToString("\n") { r ->
                "${r.userName}：${r.text}"
            }
            holder.binding.tvCommentReplies.visibility = View.VISIBLE
            holder.binding.tvCommentReplies.text = replyText
        } else if (comment.replyTotal > 0) {
            holder.binding.tvCommentReplies.visibility = View.VISIBLE
            holder.binding.tvCommentReplies.text = "按确认键展开 ${comment.replyTotal} 条回复"
        } else {
            holder.binding.tvCommentReplies.visibility = View.GONE
        }

        holder.itemView.setOnClickListener {
            if (comment.replyTotal > 0 && comment.replies.isEmpty()) {
                onExpandReplies(position, comment)
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemCommentBinding) : RecyclerView.ViewHolder(binding.root)
}
