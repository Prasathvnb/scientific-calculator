package com.sci.calc.vault

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.sci.calc.data.VaultFile
import com.sci.calc.security.AppLock
import java.io.File
import kotlin.concurrent.thread

/**
 * Shares a locked-folder file with another app (WhatsApp, Drive, Bluetooth…).
 * Encrypted files can't be read by other apps, so a temporary normal copy is made in the
 * app's private cache and handed over through a content link. Old copies are removed
 * automatically (on next share and when the app starts).
 */
object VaultShare {
    private const val DIR = "share"
    private const val KEEP_MS = 6L * 60 * 60 * 1000 // keep a shared copy for 6 hours

    fun share(activity: Activity, f: VaultFile) {
        cleanup(activity, KEEP_MS)
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val label = TextView(activity).apply { text = "Preparing \"${f.name}\"…" }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
            addView(label); addView(bar)
        }
        var cancelled = false
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Share")
            .setView(box)
            .setNegativeButton("Cancel") { _, _ -> cancelled = true }
            .setCancelable(false)
            .show()

        thread(name = "share-copy") {
            val dir = File(activity.cacheDir, DIR).apply { mkdirs() }
            val out = File(dir, Storage.safeName(f.name))
            val ok = runCatching {
                VaultActivity.openPlain(activity, f).use { input ->
                    out.outputStream().use { o ->
                        val buf = ByteArray(256 * 1024)
                        var done = 0L
                        var lastPct = -1
                        while (true) {
                            if (cancelled) throw InterruptedException()
                            val r = input.read(buf)
                            if (r < 0) break
                            o.write(buf, 0, r)
                            done += r
                            val pct = if (f.size > 0) (done * 100 / f.size).toInt().coerceIn(0, 100) else 0
                            if (pct != lastPct) { lastPct = pct; activity.runOnUiThread { bar.progress = pct } }
                        }
                    }
                }
            }.isSuccess
            activity.runOnUiThread {
                runCatching { dialog.dismiss() }
                if (cancelled || !ok) {
                    out.delete()
                    if (!cancelled) Toast.makeText(activity, "Couldn't prepare the file for sharing", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val uri = FileProvider.getUriForFile(activity, activity.packageName + ".files", out)
                val send = Intent(Intent.ACTION_SEND)
                    .setType(f.mime.ifBlank { "application/octet-stream" })
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                AppLock.allowOneExternalTrip = true
                activity.startActivity(Intent.createChooser(send, "Share \"${f.name}\""))
            }
        }
    }

    /** Deletes temporary share copies older than [olderThanMs] (0 = all). */
    fun cleanup(ctx: Context, olderThanMs: Long = KEEP_MS) {
        val dir = File(ctx.cacheDir, DIR)
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { if (now - it.lastModified() > olderThanMs) it.delete() }
    }
}
