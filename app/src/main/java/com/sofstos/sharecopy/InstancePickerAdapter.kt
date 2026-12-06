package com.sofstos.sharecopy

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import android.widget.TextView

class InstancePickerAdapter(
    private val instances: List<DestinationInstance>,
    private val onDestinationClick: (Destination) -> Unit
) : RecyclerView.Adapter<InstancePickerAdapter.VH>() {

    private sealed class Row {
        data class InstanceRow(val instance: DestinationInstance) : Row()
        data class PathRow(val instance: DestinationInstance, val destination: Destination, val isBase: Boolean) : Row()
    }

    private val expanded = mutableSetOf<String>()
    private var rows: List<Row> = flatten()

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.textName)
        val subtitle: TextView = view.findViewById(R.id.textSubtitle)
    }

    private fun flatten(): List<Row> = buildList {
        instances.forEach { instance ->
            add(Row.InstanceRow(instance))
            if (instance.id in expanded) {
                if (instance.type == DestType.SFTP || instance.type == DestType.MEGA) {
                    instance.basePath?.takeIf { it.isNotBlank() }?.let { base ->
                        add(Row.PathRow(instance, instance.primary.copy(
                            id = "${instance.id}-base",
                            name = "Начальная папка",
                            sftpRemotePath = if (instance.type == DestType.SFTP) base else instance.primary.sftpRemotePath,
                            megaRemotePath = if (instance.type == DestType.MEGA) base else instance.primary.megaRemotePath,
                            instanceId = instance.id
                        ), true))
                    }
                }
                instance.paths.forEach { path -> add(Row.PathRow(instance, path, false)) }
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_destination, parent, false).apply {
            isFocusable = true
            isFocusableInTouchMode = true
        })

    override fun onBindViewHolder(holder: VH, position: Int) {
        when (val row = rows[position]) {
            is Row.InstanceRow -> {
                holder.title.text = if (row.instance.id in expanded) "▼ ${row.instance.name}" else "▶ ${row.instance.name}"
                holder.subtitle.text = "${typeName(row.instance.type)} · путей: ${row.instance.paths.size}"
                holder.itemView.setOnClickListener {
                    if (row.instance.paths.size == 1 && row.instance.type != DestType.SFTP && row.instance.type != DestType.MEGA) {
                        onDestinationClick(row.instance.primary)
                    } else {
                        if (!expanded.add(row.instance.id)) expanded.remove(row.instance.id)
                        rows = flatten()
                        notifyDataSetChanged()
                    }
                }
            }
            is Row.PathRow -> {
                holder.title.text = "  ↳ ${row.destination.name}"
                holder.subtitle.text = pathLabel(row.destination, row.isBase, holder.itemView.context)
                holder.itemView.setOnClickListener { onDestinationClick(row.destination) }
            }
        }
    }

    override fun getItemCount(): Int = rows.size

    private fun typeName(type: DestType): String = when (type) {
        DestType.SFTP -> "SFTP"
        DestType.MEGA -> "Mega"
        DestType.SAF -> "SAF"
        DestType.MANUAL -> "Локальный путь"
    }

    private fun pathLabel(destination: Destination, isBase: Boolean, context: android.content.Context): String = when {
        isBase && destination.type == DestType.SFTP -> "Начальная папка браузера: ${destination.sftpRemotePath}"
        isBase && destination.type == DestType.MEGA -> "Начальная папка браузера: ${destination.megaRemotePath}"
        destination.type == DestType.SFTP -> destination.sftpRemotePath ?: "/"
        destination.type == DestType.MEGA -> destination.megaRemotePath ?: "/"
        destination.type == DestType.MANUAL -> destination.path ?: "?"
        else -> DestinationAdapter.safDisplayPath(context, destination.treeUri)
    }
}
