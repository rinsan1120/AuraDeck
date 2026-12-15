package jp.rin.auratabpanel

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.view.ContextThemeWrapper
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

// Receives a URL shared from another app (ACTION_SEND, text/plain) and adds
// it as a site to a preset the user picks. Deliberately separate from
// MainActivity so a share never creates or disturbs a browser window; it
// only edits the stored preset definitions and finishes.
class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val url = URL_REGEX.find(sharedText)?.value
        if (url == null) {
            Toast.makeText(this, "URL が見つかりませんでした", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val subject = intent?.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        val title = subject.ifBlank { url.substringAfter("://").substringBefore('/') }

        val store = PresetStore(this)
        val presets = store.loadPresets()
        if (presets.isEmpty()) {
            Toast.makeText(this, "プリセットがありません", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val presetGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        val presetButtons = presets.map { p ->
            RadioButton(this).apply {
                id = View.generateViewId()
                text = p.name
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            }.also { presetGroup.addView(it) }
        }
        presetGroup.check(presetButtons.first().id)

        val cbKeep = android.widget.CheckBox(this).apply {
            text = "バックグラウンドでも動作継続する"
            setTextColor(Color.BLACK)
            isChecked = false
        }

        fun label(text: String) = TextView(this).apply {
            this.text = text
            setTextColor(Color.GRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(14), 0, dp(2))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(label("追加先のプリセット"))
            addView(presetGroup)
            addView(cbKeep)
        }
        val scroll = ScrollView(this).apply { addView(box) }

        // This activity's translucent theme follows the device default (dark
        // on AURA), which made the dialog dark while the labels were set to
        // black text - invisible. Force the light dialog theme the rest of
        // the app uses, so black text sits on a light background.
        val dialogContext = ContextThemeWrapper(this, android.R.style.Theme_Material_Light_Dialog)
        AlertDialog.Builder(dialogContext)
            .setTitle("AuraDeck に追加：$title")
            .setView(scroll)
            .setPositiveButton("追加") { _, _ ->
                val idx = presetButtons.indexOfFirst { it.id == presetGroup.checkedRadioButtonId }
                val target = presets.getOrNull(idx) ?: presets.first()
                target.tabs.add(TabDef(title, url, pauseBg = !cbKeep.isChecked))
                store.savePresets(presets)
                Log.i(PresetStore.TAG, "Shared site added: '$title' -> preset '${target.name}'")
                Toast.makeText(
                    this, "「${target.name}」に「$title」を追加しました",
                    Toast.LENGTH_SHORT
                ).show()
                finish()
            }
            .setNegativeButton("キャンセル") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private val URL_REGEX = Regex("https?://[^\\s]+")
    }
}
