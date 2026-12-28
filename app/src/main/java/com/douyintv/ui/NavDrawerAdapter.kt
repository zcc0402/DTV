package com.douyintv.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.douyintv.databinding.ItemNavEntryBinding
import com.douyintv.model.ChannelTab

sealed class NavEntry(val label: String) {
    data class Channel(val tab: ChannelTab) : NavEntry(tab.title)
    data object Refresh : NavEntry("刷新当前频道")
    data object Search : NavEntry("搜索（支持手机扫码）")
    data object Profile : NavEntry("我的 · 历史与收藏")
    data class Login(val loggedIn: Boolean) : NavEntry(if (loggedIn) "账号（已登录）" else "扫码登录")
    data object WebFallback : NavEntry("网页遥控模式（兜底）")
}

class NavDrawerAdapter(
    private val onSelect: (NavEntry) -> Unit
) : RecyclerView.Adapter<NavDrawerAdapter.Holder>() {

    private val entries = mutableListOf<NavEntry>()
    private var activeTab: ChannelTab = ChannelTab.RECOMMEND

    fun updateEntries(currentTab: ChannelTab, loggedIn: Boolean) {
        activeTab = currentTab
        entries.clear()
        ChannelTab.entries.forEach { entries.add(NavEntry.Channel(it)) }
        entries.add(NavEntry.Refresh)
        entries.add(NavEntry.Search)
        entries.add(NavEntry.Profile)
        entries.add(NavEntry.Login(loggedIn))
        entries.add(NavEntry.WebFallback)
        notifyDataSetChanged()
    }

    fun activeChannelPosition(): Int {
        val idx = entries.indexOfFirst { it is NavEntry.Channel && it.tab == activeTab }
        return if (idx >= 0) idx else 0
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemNavEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        TvFocusEffects.attachButtonFocus(binding.tvNavLabel)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val entry = entries[position]
        holder.binding.tvNavLabel.text = entry.label
        holder.binding.tvNavLabel.isSelected = entry is NavEntry.Channel && entry.tab == activeTab
        holder.binding.tvNavLabel.setOnClickListener { onSelect(entry) }
    }

    override fun getItemCount(): Int = entries.size

    class Holder(val binding: ItemNavEntryBinding) : RecyclerView.ViewHolder(binding.root)
}
