package com.douyintv.ui

import android.graphics.Outline
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import androidx.recyclerview.widget.RecyclerView

/**
 * Mature Android TV focus & visual helpers (Apple tvOS / Leanback style):
 * 1. Smooth micro-scale + elevation lift on focus without clipping.
 * 2. Hard Focus Traps (descendantFocusability) to prevent focus leaking to background layers.
 * 3. Hardware ViewOutlineProvider circle & rounded-rect clipping for avatars and media posters.
 * 4. Post-layout RecyclerView focus restoration so focus never drops silently.
 */
object TvFocusEffects {

    private val interpolator = DecelerateInterpolator()

    fun attachCardFocus(view: View, scale: Float = 1.06f) {
        view.setOnFocusChangeListener { v, hasFocus ->
            v.animate().cancel()
            v.animate()
                .scaleX(if (hasFocus) scale else 1.0f)
                .scaleY(if (hasFocus) scale else 1.0f)
                .translationZ(if (hasFocus) 12f else 0f)
                .setDuration(120L)
                .setInterpolator(interpolator)
                .start()
        }
    }

    fun attachButtonFocus(view: View, scale: Float = 1.04f) {
        view.setOnFocusChangeListener { v, hasFocus ->
            v.animate().cancel()
            v.animate()
                .scaleX(if (hasFocus) scale else 1.0f)
                .scaleY(if (hasFocus) scale else 1.0f)
                .setDuration(100L)
                .setInterpolator(interpolator)
                .start()
        }
    }

    fun applyCircleClip(view: View) {
        view.clipToOutline = true
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                val size = minOf(v.width, v.height)
                if (size > 0) {
                    val left = (v.width - size) / 2
                    val top = (v.height - size) / 2
                    outline.setOval(left, top, left + size, top + size)
                }
            }
        }
    }

    fun applyRoundedClip(view: View, radiusDp: Float = 10f) {
        val radiusPx = radiusDp * view.resources.displayMetrics.density
        view.clipToOutline = true
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                if (v.width > 0 && v.height > 0) {
                    outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
                }
            }
        }
    }

    fun setFocusBlocked(group: ViewGroup, blocked: Boolean) {
        group.descendantFocusability = if (blocked) {
            ViewGroup.FOCUS_BLOCK_DESCENDANTS
        } else {
            ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        if (blocked) {
            group.clearFocus()
        }
    }

    fun focusRecyclerPosition(recyclerView: RecyclerView, position: Int) {
        val adapter = recyclerView.adapter ?: return
        if (adapter.itemCount == 0) return
        val safePos = position.coerceIn(0, adapter.itemCount - 1)
        recyclerView.scrollToPosition(safePos)
        recyclerView.post {
            val vh = recyclerView.findViewHolderForAdapterPosition(safePos)
            if (vh != null) {
                vh.itemView.requestFocus()
            } else {
                recyclerView.postDelayed({
                    recyclerView.findViewHolderForAdapterPosition(safePos)?.itemView?.requestFocus()
                        ?: recyclerView.requestFocus()
                }, 60L)
            }
        }
    }
}
