package com.sofstos.sharecopy

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class RemoteEntryAdapter(
    private val items: MutableList<RcloneHelper.RemoteEntry>,
    private val onDirectoryClick: (String) -> Unit
) : RecyclerView.Adapter<RemoteEntryAdapter.VH>() {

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
        val item = items[position]
        holder.title.text = if (item.isDirectory) "📁 ${item.name}" else "📄 ${item.name}"
        holder.subtitle.text = if (item.isDirectory) "Папка" else formatBytes(item.size)
        holder.itemView.setOnClickListener {
            if (item.isDirectory) onDirectoryClick(item.name)
        }
    }

    override fun getItemCount(): Int = items.size

    fun updateItems(newItems: List<RcloneHelper.RemoteEntry>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    private fun formatBytes(value: Long): String {
        if (value <= 0L) return "Файл"
        val units = arrayOf("Б", "КБ", "МБ", "ГБ")
        var n = value.toDouble()
        var unit = 0
        while (n >= 1024 && unit < units.lastIndex) { n /= 1024; unit++ }
        return "%.1f %s".format(java.util.Locale.US, n, units[unit])
    }
}
