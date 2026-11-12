package com.surveillance.audio

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.surveillance.audio.callrec.CallMetaCodec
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

    /** 是否為通話檔：檔名以 CALL_ 開頭，或在附註表中（使用者改名後仍歸在通話）。 */
    fun isCall(entry: RecordingEntry): Boolean = entry.name.startsWith("CALL_") || callMeta.containsKey(entry.name)

    fun setCallMeta(meta: Map<String, CallMetaCodec.Meta>) { callMeta = meta; notifyDataSetChanged() }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.tvFileName)
        val size: TextView = view.findViewById(R.id.tvFileSize)
        val date: TextView = view.findViewById(R.id.tvFileDate)
        val btnPlay: Button = view.findViewById(R.id.btnPlay)
        val btnShare: Button = view.findViewById(R.id.btnTranscribe)
        val btnUpload: Button = view.findViewById(R.id.btnUpload)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_record, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = getItem(position)
        // 「待發布」只是顯示用的標記，不寫進檔名（檔名本身可能含任何字，不能拿來判斷狀態）
        val call = isCall(entry)
        val cover = if (call) callMeta[entry.name]?.let { CallMetaCodec.label(it.coverage) }.orEmpty() else ""
        holder.name.text = (if (call) "☎ " else "") + entry.name +
            (if (cover.isNotEmpty()) "　[$cover]" else "") +
            (if (entry.pending) "（待發布）" else "")
        holder.size.text = String.format(Locale.getDefault(), "%.2f MB", entry.sizeMb)
        holder.date.text = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault())
            .format(Date(entry.lastModified))
        holder.btnPlay.setOnClickListener { onPlay(entry) }
        holder.btnShare.setOnClickListener { onShare(entry) }
        holder.btnUpload.setOnClickListener { onUpload(entry) }
        // 長按叫出選單（重新命名／刪除）：不動既有三顆按鈕版面，又讓更名可被發現
        holder.itemView.setOnLongClickListener { v ->
            android.widget.PopupMenu(v.context, v).apply {
                menuInflater.inflate(R.menu.menu_record_item, menu)
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        R.id.action_rename -> { onRename(entry); true }
                        R.id.action_delete -> { onDelete(entry); true }
                        else -> false
                    }
                }
            }.show()
            true
        }
    }

    class Diff : DiffUtil.ItemCallback<RecordingEntry>() {
        override fun areItemsTheSame(oldItem: RecordingEntry, newItem: RecordingEntry) =
            oldItem.name == newItem.name && oldItem.pending == newItem.pending
        override fun areContentsTheSame(oldItem: RecordingEntry, newItem: RecordingEntry) =
            oldItem == newItem
    }
}
