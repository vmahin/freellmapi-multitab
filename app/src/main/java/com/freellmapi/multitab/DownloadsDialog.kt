package com.freellmapi.multitab

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * In-app Downloads sheet: recent and failed downloads with Open/Share, plus a
 * Clear action that removes history entries only (never files on disk).
 */
class DownloadsDialog(
    private val activity: Activity,
    private val engine: DownloadEngine
) : GlassDialog(activity, R.layout.dialog_downloads) {

    private val list: RecyclerView? = findViewById(R.id.downloads_list)
    private val empty: TextView? = findViewById(R.id.downloads_empty)
    private val btnClear: Button? = findViewById(R.id.btn_downloads_clear)
    private val btnClose: Button? = findViewById(R.id.btn_downloads_close)
    private val adapter = Adapter()

    init {
        dialogTitle?.text = "Downloads"
        list?.layoutManager = LinearLayoutManager(activity)
        list?.adapter = adapter
        btnClose?.setOnClickListener { dismiss() }
        btnClear?.setOnClickListener {
            engine.clearHistory()
            refresh()
        }
        window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        refresh()
    }

    private fun refresh() {
        val entries = engine.historyEntries()
        adapter.submit(entries)
        empty?.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        list?.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        btnClear?.isEnabled = entries.isNotEmpty()
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        private val items = mutableListOf<DownloadHistory.Entry>()

        fun submit(list: List<DownloadHistory.Entry>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(activity.layoutInflater.inflate(R.layout.item_download, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val name: TextView = view.findViewById(R.id.download_item_name)
            private val meta: TextView = view.findViewById(R.id.download_item_meta)
            private val open: Button = view.findViewById(R.id.download_item_open)
            private val share: Button = view.findViewById(R.id.download_item_share)

            fun bind(entry: DownloadHistory.Entry) {
                name.text = entry.name
                val size = if (entry.bytes > 0) engine.formatBytes(entry.bytes) + " · " else ""
                meta.text = size + entry.status
                val hasFile = !entry.uri.isNullOrBlank() && entry.status == "Saved"
                open.visibility = if (hasFile) View.VISIBLE else View.GONE
                share.visibility = if (hasFile) View.VISIBLE else View.GONE
                open.setOnClickListener { engine.open(entry.uri, entry.mime) }
                share.setOnClickListener { engine.share(entry) }
            }
        }
    }
}