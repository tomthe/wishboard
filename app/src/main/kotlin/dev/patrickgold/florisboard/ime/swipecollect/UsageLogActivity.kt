/*
 * Settings page of the opt-in usage log. Not part of upstream FlorisBoard.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.swipecollect

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.FileProvider
import dev.patrickgold.florisboard.R
import java.io.File

/** Switch the usage log on or off, see how much it holds, share it, delete it. */
class UsageLogActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var switchView: Switch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UsageLog.init(applicationContext)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        switchView.isChecked = UsageLog.isEnabled
        val f = UsageLog.dataFile()
        val size = if (f != null && f.exists()) f.length() else 0L
        statusView.text = getString(
            R.string.swipe_log_status,
            getString(if (UsageLog.isEnabled) R.string.swipe_log_recording else R.string.swipe_log_not_recording),
            UsageLog.swipeCount(), UsageLog.pickCount(), size / 1e6, f?.absolutePath ?: "-",
        )
    }

    private fun onShare() {
        try {
            // The app's FileProvider only exposes cache/backup-and-restore, so share a gzipped copy from there.
            val dir = File(cacheDir, "backup-and-restore")
            dir.listFiles()?.filter { it.name.startsWith("usage-") }?.forEach { it.delete() }
            val copy = UsageLog.exportCopy(dir)
            if (copy == null) {
                statusView.text = getString(R.string.swipe_log_nothing)
                return
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.provider.file", copy)
            val send = Intent(Intent.ACTION_SEND)
            send.type = "application/gzip"
            send.putExtra(Intent.EXTRA_STREAM, uri)
            send.putExtra(Intent.EXTRA_SUBJECT, copy.name)
            send.clipData = ClipData.newRawUri(copy.name, uri)
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, getString(R.string.swipe_log_share_chooser)))
        } catch (e: Throwable) {
            statusView.text = getString(R.string.swipe_log_share_failed, e.toString(), UsageLog.dataFile()?.absolutePath ?: "-")
        }
    }

    private fun onDelete() {
        AlertDialog.Builder(this)
            .setTitle(R.string.swipe_log_delete_title)
            .setMessage(R.string.swipe_log_delete_message)
            .setPositiveButton(R.string.swipe_log_delete_confirm) { _, _ ->
                val ok = UsageLog.deleteAll()
                updateStatus()
                if (!ok) statusView.append("\n" + getString(R.string.swipe_log_delete_partial))
            }
            .setNegativeButton(R.string.swipe_log_delete_cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ ui

    private fun buildUi(): View {
        val pad = dp(16)
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val title = label(22f, Color.BLACK)
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        title.text = getString(R.string.swipe_log_title)
        val info = label(14f, Color.DKGRAY)
        info.text = getString(R.string.swipe_log_info)
        info.setPadding(0, dp(8), 0, dp(8))

        switchView = Switch(this)
        switchView.text = getString(R.string.swipe_log_switch)
        switchView.textSize = 18f
        switchView.setTextColor(Color.BLACK)
        switchView.setPadding(0, dp(8), 0, dp(8))
        switchView.setOnCheckedChangeListener { _, checked ->
            if (checked != UsageLog.isEnabled) {
                UsageLog.setEnabled(checked)
                updateStatus()
            }
        }

        statusView = label(13f, Color.DKGRAY)
        statusView.setTextIsSelectable(true)
        statusView.setPadding(0, dp(8), 0, dp(8))

        val buttons = LinearLayout(this)
        buttons.orientation = LinearLayout.HORIZONTAL
        for (b in listOf(button(getString(R.string.swipe_log_share)) { onShare() }, button(getString(R.string.swipe_log_delete)) { onDelete() })) {
            buttons.addView(b, LinearLayout.LayoutParams(0, wrap, 1f))
        }

        column.addView(title, LinearLayout.LayoutParams(match, wrap))
        column.addView(info, LinearLayout.LayoutParams(match, wrap))
        column.addView(switchView, LinearLayout.LayoutParams(match, wrap))
        column.addView(statusView, LinearLayout.LayoutParams(match, wrap))
        column.addView(buttons, LinearLayout.LayoutParams(match, wrap))

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.WHITE)
        scroll.isFillViewport = true
        scroll.setPadding(pad, pad, pad, pad)
        scroll.addView(column, ViewGroup.LayoutParams(match, wrap))
        // Android 15+ draws apps edge to edge: keep the content clear of the system bars.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(pad + i.left, pad + i.top, pad + i.right, pad + i.bottom)
            }
            insets
        }
        return scroll
    }

    private fun label(sp: Float, color: Int): TextView {
        val t = TextView(this)
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        t.setTextColor(color)
        return t
    }

    private fun button(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
