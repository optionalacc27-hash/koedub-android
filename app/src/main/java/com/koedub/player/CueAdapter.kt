package com.koedub.player

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.koedub.player.databinding.ItemCueBinding

class CueAdapter(
    private val onClickCue: (SubtitleCue) -> Unit
) : RecyclerView.Adapter<CueAdapter.VH>() {

    private var items: List<SubtitleCue> = emptyList()
    private var activeId: String? = null

    fun submit(list: List<SubtitleCue>, currentActiveId: String?) {
        items = list
        activeId = currentActiveId
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemCueBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val cue = items[position]
        val ctx = holder.itemView.context
        val isActive = cue.id == activeId

        holder.binding.cueTime.text = "${formatTimeMs(cue.startMs)}  ·  ${"%.2f".format(cue.fitRate)}x  ·  ${cue.source.uppercase()}"
        holder.binding.cueEn.text = cue.enText
        holder.binding.cueHi.text = if (cue.hiText.isNotBlank()) cue.hiText else "Translating ahead…"

        val (statusText, colorRes) = when {
            isActive -> "Playing" to R.color.brand_primary
            cue.status == CueStatus.READY -> "0 ms Ready" to R.color.status_green
            cue.status == CueStatus.SYNTHESIZING -> "Caching WAV…" to R.color.status_amber
            cue.status == CueStatus.TRANSLATING -> "Translating…" to R.color.status_amber
            else -> "Queued" to R.color.text_muted
        }
        holder.binding.cueStatus.text = statusText
        holder.binding.cueStatus.setTextColor(ContextCompat.getColor(ctx, colorRes))
        holder.binding.cueCard.strokeColor = ContextCompat.getColor(
            ctx,
            if (isActive) R.color.brand_primary else R.color.surface_border
        )
        holder.binding.cueCard.setOnClickListener { onClickCue(cue) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemCueBinding) : RecyclerView.ViewHolder(binding.root)
}
