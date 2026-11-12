package com.surveillance.audio

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import com.surveillance.audio.storage.NameOrderModel
import com.surveillance.audio.storage.NameTemplate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「檔名順序」設定視窗（第二十輪）。
 *
 * 新錄音的檔名由「類型、日期、時間、場次碼、段號」加上選填的「自訂名稱」組成，這裡讓使用者決定它們的先後。
 * 一列一個項目，用 ↑ ↓ 調整；下方即時預覽環境錄音、通話、重點三種檔名實際會長什麼樣子。
 * 五個必備項目不能拿掉（它們讓每個檔名不重複，「通話」分頁也靠它們辨認類型）——畫面上本來就沒有刪除鈕，
 * 而且存下去的順序還會再經 [NameTemplate.normalizeOrder] 保證合法。
 *
 * 視窗用程式碼建構、整段包在 try/catch：就算建不起來，也只是設定頁少一個對話框，不影響錄音與其他設定。
 */
object NameOrderDialog {

    private const val TAG = "NameOrderDialog"

    fun show(activity: Activity, onSaved: () -> Unit = {}) {
        try {
            build(activity, onSaved)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "檔名順序視窗失敗", t)
            Toast.makeText(activity, "無法開啟檔名順序設定", Toast.LENGTH_SHORT).show()
        }
    }

    /** 設定頁摘要用：「目前：類型 → 日期 …」＋一個範例檔名。永遠不丟例外。 */
    fun summary(activity: Activity): String = try {
        val s = SettingsManager(activity)
        val m = NameOrderModel(s.nameOrder, s.nameLabel, s.nameSeqPad)
        val now = Date()
        val date = SimpleDateFormat("yyyyMMdd", Locale.US).format(now)
        val time = SimpleDateFormat("HHmmss", Locale.US).format(now)
        "目前：${m.describe()}\n範例：${m.preview("REC", date, time)}"
    } catch (_: Throwable) {
        "調整檔名裡日期、時間、類型等項目的先後，並可加上自訂名稱"
    }

    private class Row(val token: NameTemplate.Token, val view: LinearLayout, val index: TextView, val up: ImageButton, val down: ImageButton)

    private fun build(activity: Activity, onSaved: () -> Unit) {
        val settings = SettingsManager(activity)
        val model = NameOrderModel(settings.nameOrder, settings.nameLabel, settings.nameSeqPad)
        val now = Date()
        val date = SimpleDateFormat("yyyyMMdd", Locale.US).format(now)
        val time = SimpleDateFormat("HHmmss", Locale.US).format(now)
        fun dp(v: Int) = Ui.dp(activity, v)
        fun color(id: Int) = ContextCompat.getColor(activity, id)
        val cPrimary = color(R.color.text_primary)
        val cSecondary = color(R.color.text_secondary)
        val cTertiary = color(R.color.text_tertiary)
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val match = ViewGroup.LayoutParams.MATCH_PARENT

        fun text(t: String, sp: Float, c: Int, bold: Boolean = false) = TextView(activity).apply {
            text = t; textSize = sp; setTextColor(c); if (bold) setTypeface(typeface, Typeface.BOLD)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(8))
        }
        root.addView(text("用 ↑ ↓ 調整先後。類型、日期、時間、場次碼、段號不能拿掉：它們讓每個檔名不重複，「通話」分頁也靠它們辨認。", 12f, cSecondary))

        // 自訂名稱輸入框（常駐，上下移動時只是換位置，輸入的字不會掉）
        val etLabel = AppCompatEditText(activity).apply {
            hint = "例如：辦公室（選填）"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(NameTemplate.LABEL_MAX_CHARS))
            setTextColor(cPrimary); setHintTextColor(cTertiary)
            setText(model.label)
        }

        fun iconButton(res: Int, desc: String) = ImageButton(activity).apply {
            setImageResource(res)
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER
            val tv = TypedValue()
            if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) && tv.resourceId != 0) setBackgroundResource(tv.resourceId)
            else setBackgroundColor(Color.TRANSPARENT)
        }

        fun sample(t: NameTemplate.Token): String = when (t) {
            NameTemplate.Token.TYPE -> "REC（環境）／CALL（通話）／BOOKMARK（重點）"
            NameTemplate.Token.DATE -> date
            NameTemplate.Token.TIME -> time
            NameTemplate.Token.SESSION -> "ab12cd（同一次錄音共用）"
            NameTemplate.Token.SEQ -> "3（第幾段）"
            NameTemplate.Token.LABEL -> "選填，空白與底線會換成「-」"
        }

        val rows = LinkedHashMap<NameTemplate.Token, Row>()
        for (t in NameTemplate.Token.values()) {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
            val idx = text("", 13f, cTertiary).apply { gravity = Gravity.CENTER }
            val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            box.addView(text(t.label + if (t.required) "" else "（選填）", 15f, cPrimary, bold = true))
            box.addView(text(sample(t), 12f, cSecondary))
            if (t == NameTemplate.Token.LABEL) box.addView(etLabel, LinearLayout.LayoutParams(match, wrap))
            val up = iconButton(R.drawable.ic_arrow_up, "上移")
            val down = iconButton(R.drawable.ic_arrow_down, "下移")
            row.addView(idx, LinearLayout.LayoutParams(dp(28), wrap))
            row.addView(box, LinearLayout.LayoutParams(0, wrap, 1f))
            row.addView(up, LinearLayout.LayoutParams(dp(44), dp(44)))
            row.addView(down, LinearLayout.LayoutParams(dp(44), dp(44)))
            rows[t] = Row(t, row, idx, up, down)
        }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(8) })

        val cbPad = AppCompatCheckBox(activity).apply {
            text = "段號補零（001、002…），檔案總管依名稱排序時就是時間順序"
            setTextColor(cPrimary); textSize = 13f
            isChecked = model.padSeq
        }
        root.addView(cbPad, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(8) })

        root.addView(View(activity).apply { setBackgroundColor(color(R.color.card_stroke)) }, LinearLayout.LayoutParams(match, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(8) })
        root.addView(text("預覽（新錄音的檔名會是這樣）", 12f, cSecondary))
        fun previewView() = text("", 12f, cPrimary).apply { typeface = Typeface.MONOSPACE; setPadding(0, dp(4), 0, 0) }
        val pRec = previewView(); val pCall = previewView(); val pMark = previewView()
        root.addView(pRec); root.addView(pCall); root.addView(pMark)
        root.addView(text("已經錄好的檔案不會被改名；錄音進行中的這一場，要到下次開始錄音才會套用。", 11f, cTertiary).apply { setPadding(0, dp(10), 0, 0) })

        fun updatePreview() {
            pRec.text = "環境　" + model.preview("REC", date, time)
            pCall.text = "通話　" + model.preview("CALL", date, time)
            pMark.text = "重點　" + model.preview("BOOKMARK", date, time)
        }

        fun relayout() {
            list.removeAllViews()
            for (i in 0 until model.size) {
                val r = rows.getValue(model.tokenAt(i))
                r.index.text = "${i + 1}"
                r.up.isEnabled = model.canMoveUp(i); r.up.alpha = if (r.up.isEnabled) 1f else 0.25f
                r.down.isEnabled = model.canMoveDown(i); r.down.alpha = if (r.down.isEnabled) 1f else 0.25f
                r.up.setOnClickListener { model.moveUp(i); relayout(); updatePreview() }
                r.down.setOnClickListener { model.moveDown(i); relayout(); updatePreview() }
                list.addView(r.view)
            }
        }

        etLabel.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { model.label = s?.toString().orEmpty(); updatePreview() }
        })
        cbPad.setOnCheckedChangeListener { _, checked -> model.padSeq = checked; updatePreview() }
        relayout(); updatePreview()

        val dialog = AlertDialog.Builder(activity)
            .setTitle("檔名順序")
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton("儲存") { _, _ ->
                try {
                    settings.nameOrder = model.order()
                    settings.nameLabel = model.cleanLabel()
                    settings.nameSeqPad = model.padSeq
                    Toast.makeText(activity, "已儲存，下次開始錄音起套用", Toast.LENGTH_LONG).show()
                    onSaved()
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "儲存失敗", t)
                    Toast.makeText(activity, "儲存失敗：${t.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("還原預設", null)   // 點擊行為在 show() 之後接：還原後視窗不關閉，讓使用者看到結果
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            model.reset()
            etLabel.setText("")
            cbPad.isChecked = false
            relayout(); updatePreview()
        }
    }
}
