package com.sofstos.sharecopy

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class InstanceAdapter(
    private val items: MutableList<DestinationInstance>,
    private val onClick: (DestinationInstance) -> Unit,
    private val onLongClick: ((DestinationInstance) -> Boolean)? = null
) : RecyclerView.Adapter<InstanceAdapter.VH>() {

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.textName)
        val subtitle: TextView = view.findViewById(R.id.textSubtitle)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_destination, parent, false).apply {
            isFocusable = true
            isFocusableInTouchMode = true
        })

    override fun onBindViewHolder(holder: VH, position: Int) {
        val instance = items[position]
        holder.title.text = instance.name
        val pathCount = instance.paths.size
        val kind = when (instance.type) {
            DestType.SFTP -> "SFTP"
            DestType.MEGA -> "Mega"
            DestType.SAF -> "SAF"
            DestType.MANUAL -> "Локальный путь"
        }
        holder.subtitle.text = "$kind · путей: $pathCount"
        holder.itemView.setOnClickListener { onClick(instance) }
        onLongClick?.let { callback ->
            holder.itemView.setOnLongClickListener { callback(instance) }
        }
    }

    override fun getItemCount(): Int = items.size

    fun updateItems(newItems: List<DestinationInstance>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }
}
