package com.mtcproxy.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

class ServerAdapter(
    private val onSelect: (ProxyServer) -> Unit,
    private val onDelete: (ProxyServer) -> Unit
) : RecyclerView.Adapter<ServerAdapter.VH>() {

    private var items: List<ProxyServer> = emptyList()
    private var selectedId: String? = null

    fun submit(list: List<ProxyServer>, selected: String?) {
        items = list
        selectedId = selected
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_server, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val isSelected = item.id == selectedId
        holder.bind(item, isSelected, onSelect, onDelete)
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val tvName: TextView = view.findViewById(R.id.tvServerName)
        private val tvDetails: TextView = view.findViewById(R.id.tvServerDetails)
        private val tvPing: TextView = view.findViewById(R.id.tvServerPing)
        private val btnDelete: ImageButton = view.findViewById(R.id.btnDeleteServer)
        private val indicator: View = view.findViewById(R.id.viewSelectedIndicator)

        fun bind(
            server: ProxyServer,
            selected: Boolean,
            onSelect: (ProxyServer) -> Unit,
            onDelete: (ProxyServer) -> Unit
        ) {
            tvName.text = server.name.ifBlank { server.host }
            val authTag = if (server.username.isNotBlank()) " • Auth" else ""
            tvDetails.text = "${server.host}:${server.port} • ${server.protocol.label}$authTag"
            tvPing.text = if (server.latencyMs >= 0) "${server.latencyMs} ms" else "—"

            val ctx = itemView.context
            indicator.setBackgroundColor(
                ContextCompat.getColor(
                    ctx,
                    if (selected) R.color.mtc_accent else android.R.color.transparent
                )
            )
            itemView.isSelected = selected
            itemView.setOnClickListener { onSelect(server) }
            btnDelete.setOnClickListener { onDelete(server) }
        }
    }
}
