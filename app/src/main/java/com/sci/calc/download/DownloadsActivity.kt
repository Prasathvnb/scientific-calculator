package com.sci.calc.download

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.sci.calc.security.SecureActivity
import com.sci.calc.vault.VaultActivity

/** Live list of this session's downloads, with cancel / retry. */
class DownloadsActivity : SecureActivity() {

    private lateinit var adapter: ArrayAdapter<DownloadTask>
    private lateinit var empty: TextView
    private lateinit var list: ListView
    private val listener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Downloads"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        empty = TextView(this).apply {
            text = "No downloads yet.\nFinished files are in the Locked folder."
            setPadding((24 * d).toInt(), (24 * d).toInt(), (24 * d).toInt(), (24 * d).toInt())
        }
        list = ListView(this)
        root.addView(empty)
        root.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(TextView(this).apply {
            text = "Tip: long-press a cancelled or finished download to remove it. \"Clear\" removes them all."
            textSize = 12f; alpha = 0.6f
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), (12 * d).toInt())
        })
        setContentView(root)

        adapter = object : ArrayAdapter<DownloadTask>(this, 0, ArrayList()) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val t = getItem(position)!!
                val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((20 * d).toInt(), (12 * d).toInt(), (20 * d).toInt(), (12 * d).toInt())
                    addView(TextView(context).apply { textSize = 15f; maxLines = 2; tag = "name" })
                    addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; tag = "bar" })
                    addView(TextView(context).apply { textSize = 12f; alpha = 0.7f; tag = "info" })
                }
                (row.findViewWithTag<TextView>("name")).text = t.name
                val bar = row.findViewWithTag<ProgressBar>("bar")
                bar.visibility = if (t.status == Status.RUNNING || t.status == Status.QUEUED || t.status == Status.PAUSED || (t.status == Status.FAILED && t.resumable)) View.VISIBLE else View.GONE
                bar.isIndeterminate = t.percent < 0
                if (t.percent >= 0) bar.progress = t.percent
                val size = Formatter.formatFileSize(context, t.bytes)
                row.findViewWithTag<TextView>("info").text = when (t.status) {
                    Status.QUEUED -> "Waiting…"
                    Status.RUNNING -> (t.error?.let { "$it · " } ?: "") + progressText(t, size)
                    Status.PAUSED -> "Paused · " + progressText(t, size) + " · tap to resume"
                    Status.DONE -> "Done · $size · in Locked folder"
                    Status.FAILED -> "Failed: ${t.error} · " + (if (t.resumable) "tap to resume (${t.percent.coerceAtLeast(0)}% saved)" else "tap to retry")
                    Status.CANCELLED -> "Cancelled · tap to restart"
                }
                return row
            }
        }
        list.adapter = adapter
        list.setOnItemLongClickListener { _, _, pos, _ ->
            val t = adapter.getItem(pos)!!
            if (t.status == Status.RUNNING || t.status == Status.QUEUED) false
            else { DownloadRegistry.remove(t); true }
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            val t = adapter.getItem(pos)!!
            val opts = when (t.status) {
                Status.RUNNING, Status.QUEUED -> arrayOf("Pause", "Cancel", "Copy link")
                Status.PAUSED, Status.FAILED -> arrayOf(if (t.resumable) "Resume" else "Retry", "Cancel", "Copy link")
                Status.DONE -> if (t.referer != null) arrayOf("Open source page", "Open Locked folder", "Copy link", "Remove from list")
                    else arrayOf("Open Locked folder", "Copy link", "Remove from list")
                Status.CANCELLED -> arrayOf("Restart", "Copy link", "Remove from list")
            }
            AlertDialog.Builder(this).setTitle(t.name).setItems(opts) { _, i ->
                when (opts[i]) {
                    "Pause" -> { t.pauseRequested = true }
                    "Cancel" -> AlertDialog.Builder(this).setMessage("Cancel and delete the partly downloaded file?")
                        .setPositiveButton("Cancel download") { _, _ ->
                            if (t.status == Status.RUNNING || t.status == Status.QUEUED) t.cancelRequested = true
                            else {
                                t.location?.let { com.sci.calc.vault.Storage.deleteLocation(this, it) }
                                t.location = null; t.committed = 0; t.segmentsDone = 0; t.done = 0; t.bytes = 0
                                t.status = Status.CANCELLED; DownloadRegistry.changed(true)
                            }
                            // Offer to clear it from the list right away.
                            com.google.android.material.snackbar.Snackbar
                                .make(list, "Download cancelled", com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                                .setAction("Remove from list") { DownloadRegistry.remove(t) }
                                .show()
                        }.setNegativeButton("Keep", null).show()
                    "Resume", "Retry", "Restart" -> DownloadService.start(this, t)
                    "Open Locked folder" -> startActivity(Intent(this, VaultActivity::class.java))
                    "Open source page" -> t.referer?.let { com.sci.calc.browser.BrowserActivity.openUrl(this, it) }
                    "Copy link" -> getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("link", t.url))
                    "Remove from list" -> DownloadRegistry.remove(t)
                }
            }.show()
        }
    }

    private fun progressText(t: DownloadTask, size: String): String {
        val base = if (t.isHls) "${t.done}/${t.total.coerceAtLeast(0)} parts · $size" + (if (t.percent >= 0) " · ${t.percent}%" else "")
        else "$size" + (if (t.total > 0) " of " + Formatter.formatFileSize(this, t.total) else "") +
            (if (t.percent >= 0) " · ${t.percent}%" else "")
        if (t.status != Status.RUNNING) return base
        val bps = speeds[t.id]?.bps ?: return "$base\nMeasuring speed…"
        return "$base\n⬇ " + Formatter.formatShortFileSize(this, bps.toLong()) + "/s" + (eta(t, bps)?.let { " · $it left" } ?: "")
    }

    // ---- per-download speed (measured from bytes received, smoothed) ----
    private class Speed(var lastBytes: Long, var lastTime: Long, var bps: Double? = null)
    private val speeds = HashMap<Long, Speed>()
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (DownloadRegistry.tasks.any { it.status == Status.RUNNING }) refresh()
            ticker.postDelayed(this, 1000)
        }
    }

    private fun sampleSpeeds() {
        val now = android.os.SystemClock.elapsedRealtime()
        for (t in DownloadRegistry.tasks) {
            if (t.status != Status.RUNNING) { speeds.remove(t.id); continue }
            val sp = speeds.getOrPut(t.id) { Speed(t.bytes, now) }
            val dt = now - sp.lastTime
            if (dt < 900) continue
            val db = (t.bytes - sp.lastBytes).coerceAtLeast(0)
            val instant = db * 1000.0 / dt
            // Smooth it so stream downloads (which arrive in chunks) don't jump around.
            sp.bps = sp.bps?.let { it * 0.7 + instant * 0.3 } ?: instant
            sp.lastBytes = t.bytes; sp.lastTime = now
        }
    }

    private fun eta(t: DownloadTask, bps: Double): String? {
        if (bps < 1) return null
        val remaining = when {
            t.isHls && t.done > 0 && t.total > 0 -> t.bytes.toDouble() / t.done * (t.total - t.done)
            !t.isHls && t.total > 0 -> (t.total - t.done).toDouble()
            else -> return null
        }
        val sec = (remaining / bps).toLong()
        return when {
            sec < 60 -> "${sec}s"
            sec < 3600 -> "${sec / 60} min"
            else -> "${sec / 3600} h ${(sec % 3600) / 60} min"
        }
    }

    override fun onStart() {
        super.onStart()
        DownloadRegistry.addListener(listener)
        refresh()
        ticker.post(tick)
    }

    override fun onStop() {
        DownloadRegistry.removeListener(listener)
        ticker.removeCallbacks(tick)
        super.onStop()
    }

    private fun refresh() {
        sampleSpeeds()
        adapter.clear()
        adapter.addAll(DownloadRegistry.tasks)
        empty.visibility = if (DownloadRegistry.tasks.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // "Clear" sits directly in the top bar.
        menu.add(0, 2, 0, "Clear").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 1, 1, "Locked folder")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> finish()
            1 -> startActivity(Intent(this, VaultActivity::class.java))
            2 -> {
                val n = DownloadRegistry.tasks.count { it.status == Status.DONE || it.status == Status.CANCELLED }
                if (n == 0) android.widget.Toast.makeText(this, "Nothing to clear. Only cancelled and completed downloads are removed.", android.widget.Toast.LENGTH_SHORT).show()
                else DownloadRegistry.clearFinished()
            }
        }
        return true
    }
}
