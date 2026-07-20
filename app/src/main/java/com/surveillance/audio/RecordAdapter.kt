package com.surveillance.audio
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
class RecordAdapter(private val onPlay: (File) -> Unit, private val onTranscribe: (File) -> Unit, private val onUpload: (File) -> Unit) : ListAdapter<File, RecordAdapter.VH>(Diff()) {
    class VH(v: View) : RecyclerView.ViewHolder(v) { val name: TextView = v.findViewById(R.id.tvFileName); val size: TextView = v.findViewById(R.id.tvFileSize); val date: TextView = v.findViewById(R.id.tvFileDate); val btnPlay: Button = v.findViewById(R.id.btnPlay); val btnTranscribe: Button = v.findViewById(R.id.btnTranscribe); val btnUpload: Button = v.findViewById(R.id.btnUpload) }
    override fun onCreateViewHolder(p: ViewGroup, t: Int) = VH(LayoutInflater.from(p.context).inflate(R.layout.item_record, p, false))
    override fun onBindViewHolder(h: VH, i: Int) {
        val f = getItem(i); val mb = f.length() / (1024.0 * 1024.0)
        h.name.text = f.name; h.size.text = String.format("%.2f MB", mb); h.date.text = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(f.lastModified()))
        h.btnPlay.setOnClickListener { onPlay(f) }; h.btnTranscribe.setOnClickListener { onTranscribe(f) }; h.btnUpload.setOnClickListener { onUpload(f) }
    }
    class Diff : DiffUtil.ItemCallback<File>() { override fun areItemsTheSame(a: File, b: File) = a.absolutePath == b.absolutePath; override fun areContentsTheSame(a: File, b: File) = a.length() == b.length() && a.lastModified() == b.lastModified() }
}