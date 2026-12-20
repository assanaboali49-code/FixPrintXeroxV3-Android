package com.fixprint.plugin.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.fixprint.plugin.R
import com.fixprint.plugin.data.PrinterConfig

class PrinterAdapter(
    private var items: List<PrinterConfig>,
    private val onSetDefault: (PrinterConfig) -> Unit,
    private val onTest: (PrinterConfig) -> Unit,
    private val onSnmp: (PrinterConfig) -> Unit,
    private val onTestPage: (PrinterConfig) -> Unit,
    private val onEws: (PrinterConfig) -> Unit,
    private val onEdit: (PrinterConfig) -> Unit,
    private val onDelete: (PrinterConfig) -> Unit
) : RecyclerView.Adapter<PrinterAdapter.VH>() {

    fun update(newItems: List<PrinterConfig>) {
        items = newItems
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tvName)
        val tvDefaultBadge: TextView = view.findViewById(R.id.tvDefaultBadge)
        val tvDetails: TextView = view.findViewById(R.id.tvDetails)
        val btnSetDefault: Button = view.findViewById(R.id.btnSetDefault)
        val btnTest: Button = view.findViewById(R.id.btnTest)
        val btnSnmp: Button = view.findViewById(R.id.btnSnmp)
        val btnTestPage: Button = view.findViewById(R.id.btnTestPage)
        val btnEws: Button = view.findViewById(R.id.btnEws)
        val btnEdit: Button = view.findViewById(R.id.btnEdit)
        val btnDelete: Button = view.findViewById(R.id.btnDelete)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_printer, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val p = items[position]
        holder.tvName.text = p.name
        holder.tvDefaultBadge.visibility = if (p.isDefault) View.VISIBLE else View.GONE
        holder.btnSetDefault.visibility = if (p.isDefault) View.GONE else View.VISIBLE
        val codeHint = if (p.userCode.isNotBlank()) " • PIN محفوظ" else ""
        holder.tvDetails.text = "${p.profile.label}\n${p.ip}:${p.port} • ${p.protocol.label}$codeHint"

        holder.btnSetDefault.setOnClickListener { onSetDefault(p) }
        holder.btnTest.setOnClickListener { onTest(p) }
        holder.btnSnmp.setOnClickListener { onSnmp(p) }
        holder.btnTestPage.setOnClickListener { onTestPage(p) }
        holder.btnEws.setOnClickListener { onEws(p) }
        holder.btnEdit.setOnClickListener { onEdit(p) }
        holder.btnDelete.setOnClickListener { onDelete(p) }
    }
}
