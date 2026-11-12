package androidx.recyclerview.widget
import android.content.Context
import android.view.View
import android.view.ViewGroup
open class RecyclerView(context: Context) : View(context) {
    open class ViewHolder(val itemView: View)
    abstract class Adapter<VH : ViewHolder> {
        abstract fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH
        abstract fun onBindViewHolder(holder: VH, position: Int)
        abstract fun getItemCount(): Int
        open fun getItemViewType(position: Int): Int = 0
        fun notifyDataSetChanged() {}
    }
    open class LayoutManager
    var layoutManager: LayoutManager? = null
    var adapter: Adapter<*>? = null
}
class LinearLayoutManager(context: Context) : RecyclerView.LayoutManager()
object DiffUtil {
    abstract class ItemCallback<T> {
        abstract fun areItemsTheSame(oldItem: T, newItem: T): Boolean
        abstract fun areContentsTheSame(oldItem: T, newItem: T): Boolean
    }
}
abstract class ListAdapter<T, VH : RecyclerView.ViewHolder>(
    diffCallback: DiffUtil.ItemCallback<T>
) : RecyclerView.Adapter<VH>() {
    @Suppress("UNCHECKED_CAST")
    fun getItem(position: Int): T = null as T
    fun submitList(list: List<T>?) {}
    override fun getItemCount(): Int = 0
}
