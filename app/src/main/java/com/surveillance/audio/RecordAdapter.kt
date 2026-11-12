package com.surveillance.audio

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.surveillance.audio.callrec.CallMetaCodec
import com.surveillance.audio.storage.NameTemplate
import com.surveillance.audio.storage.RecordingEntry
import java.text.SimpleDateFormat
import java.util.*

class RecordAdapter(
    private val onPlay: (RecordingEntry) -> Unit,
    private val onShare: (RecordingEntry) -> Unit,
    private val onUpload: (RecordingEntry) -> Unit,
    private val onDelete: (RecordingEntry) -> Unit,
    private val onRename: (RecordingEntry) -> Unit = {}
) : ListAdapter<RecordingEntry, RecordAdapter.VH>(Diff()) {

    /** 通話檔附註（涵蓋範圍），由 Activity 在背景載入後設定。 */
    private var callMeta: Map<String, CallMetaCodec.Meta> = emptyMap()

    /**
     * 是否為通話檔：檔名看得出是通話（舊格式以 CALL_ 開頭；新格式不論使用者把順序排成什麼樣子，
     * 名稱裡都有日期、時間與 CALL 字樣，見 [NameTemplate.kindOf]），或在附註表中（使用者改名後仍歸在通話）。
     */
    fun isCall(entry: RecordingEntry): Boolean = NameTemplate.isCall(entry.name) || callMeta.containsKey(entry.name)

    fun setCallMeta(meta: Map<String, CallMetaCodec.Meta>) { callMeta = meta; notifyDataSetChanged() }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.tvFileName)
        val size: TextView = view.findViewById(R.id.tvFileSize)
        val date: TextView = view.findViewById(R.id.tvFileDate)
        val btnPlay: Button = view.findViewById(R.id.btnPlay)
        val btnShare: Button = view.findViewById(R.id.btnTranscribe)
        val btnUpload: Button = view.findViewById(R.id.btnUpload)
        val kind: TextView = view.findViewById(R.id.tvKind)
        val badge: TextView = view.findViewById(R.id.tvBadge)
        val btnRename: ImageButton = view.findViewById(R.id.btnRename)
        val btnMore: ImageButton = view.findViewById(R.id.btnMore)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_record, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = getItem(position)
        val call = isCall(entry)
        holder.name.text = entry.name
        holder.size.text = String.format(Locale.getDefault(), "%.2f MB", entry.sizeMb)
        holder.date.text = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault())
            .format(Date(entry.lastModified))
        // 類型標籤與「待發布」標記只是顯示用，不寫進檔名（檔名本身可能含任何字，不能拿來判斷狀態）。
        // 這段純裝飾：出任何差錯都不該連累列表與按鈕。
        try { bindChips(holder, entry, call) } catch (_: Throwable) {}
        holder.btnPlay.setOnClickListener { onPlay(entry) }
        holder.btnShare.setOnClickListener { onShare(entry) }
        holder.btnUpload.setOnClickListener { onUpload(entry) }
        holder.btnRename.setOnClickListener { onRename(entry) }
        holder.btnMore.setOnClickListener { showMenu(it, entry) }
        // 長按也叫出同一個選單（舊版唯一的入口，保留）
        holder.itemView.setOnLongClickListener { v -> showMenu(v, entry); true }
    }

    private fun bindChips(holder: VH, entry: RecordingEntry, call: Boolean) {
        val ctx = holder.itemView.context
        val kind = if (call) NameTemplate.Kind.CALL else NameTemplate.kindOf(entry.name)
        val cover = if (call) callMeta[entry.name]?.let { CallMetaCodec.label(it.coverage) }.orEmpty() else ""
        when (kind) {
            NameTemplate.Kind.CALL -> {
                holder.kind.text = if (cover.isNotEmpty()) "通話 · $cover" else "通話"
                holder.kind.setTextColor(ContextCompat.getColor(ctx, R.color.teal_200))
            }
            NameTemplate.Kind.BOOKMARK -> {
                holder.kind.text = "重點"
                holder.kind.setTextColor(ContextCompat.getColor(ctx, R.color.purple_200))
            }
            NameTemplate.Kind.REC -> {
                holder.kind.text = "環境"
                holder.kind.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }
            NameTemplate.Kind.OTHER -> {
                holder.kind.text = "錄音"
                holder.kind.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }
        }
        holder.badge.visibility = if (entry.pending) View.VISIBLE else View.GONE
    }

    /** 重新命名／刪除的選單：⋮ 按鈕與長按共用。 */
    private fun showMenu(anchor: View, entry: RecordingEntry) {
        android.widget.PopupMenu(anchor.context, anchor).apply {
            menuInflater.inflate(R.menu.menu_record_item, menu)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_rename -> { onRename(entry); true }
                    R.id.action_delete -> { onDelete(entry); true }
                    else -> false
                }
            }
        }.show()
    }

    class Diff : DiffUtil.ItemCallback<RecordingEntry>() {
        override fun areItemsTheSame(oldItem: RecordingEntry, newItem: RecordingEntry) =
            oldItem.name == newItem.name && oldItem.pending == newItem.pending
        override fun areContentsTheSame(oldItem: RecordingEntry, newItem: RecordingEntry) =
            oldItem == newItem
    }
}
