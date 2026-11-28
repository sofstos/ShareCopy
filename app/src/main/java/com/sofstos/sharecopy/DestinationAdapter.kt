package com.sofstos.sharecopy

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class DestinationAdapter(
    private val items: MutableList<Destination>,
    private val onClick: (Destination) -> Unit,
    private val onLongClick: ((Destination) -> Boolean)? = null
) : RecyclerView.Adapter<DestinationAdapter.VH>() {

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.textName)
        val subtitle: TextView = view.findViewById(R.id.textSubtitle)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_destination, parent, false)
        // Обязательно для навигации пультом Android TV
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.title.text = item.name
        holder.subtitle.text = when (item.type) {
            DestType.SAF -> "SAF: " + safDisplayPath(holder.itemView.context, item.treeUri)
            DestType.MANUAL -> if (item.useRoot) "Путь вручную (root): ${item.path}" else "Путь вручную: ${item.path}"
            DestType.SFTP -> {
                val routes = item.effectiveSftpRoutes()
                val routeNames = routes.joinToString(", ") { it.name }
                "SFTP: ${item.sftpUser} → ${item.sftpRemotePath} (${routes.size} маршрут${if (routes.size == 1) "" else "а"}: $routeNames)"
            }
            DestType.MEGA -> "Mega: ${item.megaUser} → ${item.megaRemotePath}"
        }
        holder.itemView.setOnClickListener { onClick(item) }
        onLongClick?.let { cb ->
            holder.itemView.setOnLongClickListener { cb(item) }
        }
    }

    override fun getItemCount(): Int = items.size

    fun updateItems(newItems: List<Destination>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    companion object {
        /** Превращает content:// tree URI в примерный человекочитаемый путь ("Внутренняя память/Download/Foo"). */
        fun safDisplayPath(context: Context, treeUriString: String?): String {
            if (treeUriString.isNullOrBlank()) return "?"
            return try {
                val uri = Uri.parse(treeUriString)
                val docId = DocumentsContract.getTreeDocumentId(uri)
                val parts = docId.split(":", limit = 2)
                val volume = when (parts.getOrNull(0)) {
                    "primary" -> context.getString(R.string.internal_storage)
                    else -> parts.getOrNull(0) ?: ""
                }
                val relPath = parts.getOrNull(1)?.trim('/') ?: ""
                if (relPath.isBlank()) "/$volume" else "$volume/$relPath"
            } catch (e: Exception) {
                treeUriString
            }
        }
    }
}
