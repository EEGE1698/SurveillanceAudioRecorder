package com.surveillance.audio

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class RecordAdapter(
    private val onPlay: (File) -> Unit,
    private val onTranscribe: (File) -> Unit,
    private val onUpload: (File) -> Unit,
    private val onDelete: (File) -> Unit
) : ListAdapter<File, RecordAdapter.VH>(Diff()) {

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.tvFileName)
        val size: TextView = view.findViewById(R.id.tvFileSize)
        val date: TextView = view.findViewById(R.id.tvFileDate)
        val btnPlay: MaterialButton = view.findViewById(R.id.btnPlay)
        val btnMore: ImageButton = view.findViewById(R.id.btnMore)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_record, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val file = getItem(position)
        val mb = file.length() / (1024.0 * 1024.0)
        holder.name.text = file.name
        holder.size.text = String.format(Locale.getDefault(), "%.2f MB", mb)
        holder.date.text = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(file.lastModified()))
        holder.btnPlay.setOnClickListener { onPlay(file) }
        holder.btnMore.setOnClickListener { anchor ->
            val menu = PopupMenu(anchor.context, anchor)
            menu.menuInflater.inflate(R.menu.menu_record_item, menu.menu)
            menu.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_transcribe -> { onTranscribe(file); true }
                    R.id.action_upload -> { onUpload(file); true }
                    R.id.action_delete -> { onDelete(file); true }
                    else -> false
                }
            }
            menu.show()
        }
    }

    class Diff : DiffUtil.ItemCallback<File>() {
        override fun areItemsTheSame(oldItem: File, newItem: File) =
            oldItem.absolutePath == newItem.absolutePath
        override fun areContentsTheSame(oldItem: File, newItem: File) =
            oldItem.length() == newItem.length() && oldItem.lastModified() == newItem.lastModified()
    }
}
