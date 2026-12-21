package com.freellmapi.multitab

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import java.util.concurrent.ExecutorService

/**
 * Port scanner dialog. Normal mode lists discovered services with an Add button;
 * replace mode (opened from a tab's error card) offers "Use URL" for one tab.
 *
 * Results come from the Rust scanner through [CoreBridge.scanPorts] (Kotlin socket
 * fallback), so the network work always runs on [executor], never the UI thread.
 */
class PortScannerDialog(
    private val activity: Activity,
    private val executor: ExecutorService,
    private val replaceTabId: String? = null,
    private val existingUrls: () -> JSONArray,
    private val isTabUrlAdded: (String) -> Boolean,
    private val onAdd: (PortScanner.Service) -> Boolean,
    private val onUseUrl: (tabId: String, url: String) -> Unit
) : GlassDialog(activity, R.layout.dialog_port_scanner) {

    // GlassDialog resolves nameInput/urlInput/emojiInput/btnConfirm/btnCancel/dialogTitle from
    // the shared ids; the scanner layout only has dialogTitle, so wire its views by their own ids.
    private val hostsInput: EditText? = findViewById(R.id.hostsInput)
    private val btnScanNow: Button? = findViewById(R.id.btn_scan_now)
    private val btnClose: Button? = findViewById(R.id.btn_scan_close)
    private val progress: ProgressBar? = findViewById(R.id.scan_progress)
    private val scanSummary: TextView? = findViewById(R.id.scan_summary)
    private val resultsList: RecyclerView? = findViewById(R.id.scan_results)
    private val adapter = PortScannerAdapter()
    private var scanning = false
    private var destroyed = false

    init {
        dialogTitle?.text = if (replaceTabId != null) "Pick a Service" else "Scan Ports"
        if (replaceTabId != null) {
            adapter.mode = Mode.REPLACE
        }
        hostsInput?.setText(PortScanner.DEFAULT_HOSTS)
        resultsList?.layoutManager = LinearLayoutManager(activity)
        resultsList?.adapter = adapter
        btnScanNow?.setOnClickListener { startScan() }
        btnClose?.setOnClickListener { dismiss() }
        window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        startScan()
    }

    private fun startScan() {
        if (scanning) return
        scanning = true
        setBusy(true)
        val hosts = PortScanner.parseHosts(hostsInput?.text?.toString() ?: "")
        if (hosts.isEmpty()) {
            scanning = false
            setBusy(false)
            scanSummary?.text = "Enter at least one host"
            return
        }
        val hostsJson = JSONArray().apply { hosts.forEach { put(it) } }.toString()
        val portsJson = PortScanner.portsJson()
        val existingJson = existingUrls().toString()
        executor.execute {
            val json = CoreBridge.scanPorts(hostsJson, portsJson, existingJson, SCAN_TIMEOUT_MS)
            val services = parse(json)
            activity.runOnUiThread {
                if (destroyed || !isShowing) return@runOnUiThread
                scanning = false
                setBusy(false)
                adapter.submit(services)
                scanSummary?.text = when {
                    services.isEmpty() -> "No services found on ${hosts.size} host(s)"
                    else -> "Found ${services.size} service(s)"
                }
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        progress?.visibility = if (busy) View.VISIBLE else View.GONE
        btnScanNow?.isEnabled = !busy
        btnScanNow?.text = if (busy) "Scanning…" else "Scan Now"
        hostsInput?.isEnabled = !busy
    }

    private fun parse(json: String): List<PortScanner.Service> {
        val out = mutableListOf<PortScanner.Service>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val svc = PortScanner.Service.fromJson(o)
                if (svc.url.isEmpty()) continue
                out.add(svc)
            }
        } catch (_: Throwable) {
            // Empty result on malformed output.
        }
        return out
    }

    override fun dismiss() {
        destroyed = true
        super.dismiss()
    }

    private inner class PortScannerAdapter : RecyclerView.Adapter<PortScannerAdapter.Holder>() {

        var mode: Mode = Mode.NORMAL
        private val items = mutableListOf<PortScanner.Service>()
        private val addedInSession = mutableSetOf<String>()

        fun submit(list: List<PortScanner.Service>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(activity.layoutInflater.inflate(R.layout.item_port_scanner, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

        override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty()) holder.bind(items[position]) else super.onBindViewHolder(holder, position, payloads)
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val emoji: TextView = view.findViewById(R.id.scan_item_emoji)
            private val name: TextView = view.findViewById(R.id.scan_item_name)
            private val url: TextView = view.findViewById(R.id.scan_item_url)
            private val meta: TextView = view.findViewById(R.id.scan_item_meta)
            private val action: Button = view.findViewById(R.id.scan_item_action)

            fun bind(svc: PortScanner.Service) {
                emoji.text = svc.emoji.ifEmpty { "🌐" }
                name.text = svc.name
                url.text = svc.url
                val latency = svc.latencyMs?.let { "${it}ms" } ?: "—"
                val status = svc.httpStatus?.let { "HTTP $it" } ?: "TCP"
                // Only append fields that actually have a value; a JSON null must never
                // render as the literal text "null".
                val server = svc.server?.takeIf { it.isNotBlank() }
                meta.text = buildString {
                    append(latency)
                    append(" · ")
                    append(status)
                    if (server != null) {
                        append(" · ")
                        append(server)
                    }
                }

                if (mode == Mode.REPLACE) {
                    action.text = "Use URL"
                    action.isEnabled = true
                    action.alpha = 1f
                    action.setOnClickListener {
                        replaceTabId?.let { onUseUrl(it, svc.url) }
                        dismiss()
                    }
                } else {
                    val already = svc.alreadyAdded || addedInSession.contains(svc.url) || isTabUrlAdded(svc.url)
                    action.text = if (already) "Added" else "Add"
                    action.isEnabled = !already
                    action.alpha = if (already) 0.5f else 1f
                    action.setOnClickListener {
                        if (onAdd(svc)) {
                            addedInSession.add(svc.url)
                            notifyItemChanged(adapterPosition)
                        }
                    }
                }
            }
        }
    }

    enum class Mode { NORMAL, REPLACE }

    private companion object {
        const val SCAN_TIMEOUT_MS = 400
    }
}