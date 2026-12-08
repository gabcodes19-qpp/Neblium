package official.neblium.browse

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

data class LiveRow(
    val session: Int,
    val file: String,
    var status: CheckStatus? = null,
    var title: String = ""
)

/** Compact, live list of every file currently being checked. */
class LiveAdapter : RecyclerView.Adapter<LiveAdapter.Holder>() {

    private val rows = mutableListOf<LiveRow>()

    fun submit(newRows: List<LiveRow>) {
        rows.clear()
        rows.addAll(newRows)
        notifyDataSetChanged()
    }

    fun update(session: Int, status: CheckStatus, title: String) {
        val index = rows.indexOfFirst { it.session == session }
        if (index < 0) return
        rows[index].status = status
        rows[index].title = title
        notifyItemChanged(index)
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_live, parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val txtSession: TextView = view.findViewById(R.id.txtLiveSession)
        private val txtFile: TextView = view.findViewById(R.id.txtLiveFile)
        private val txtTitle: TextView = view.findViewById(R.id.txtLiveTitle)
        private val liveDot: View = view.findViewById(R.id.liveDot)
        private val txtStatus: TextView = view.findViewById(R.id.txtLiveStatus)

        fun bind(row: LiveRow) {
            txtSession.text = "S${row.session}"
            txtFile.text = row.file
            val status = row.status
            txtStatus.text = status?.label ?: "CHECKING"
            val color = status?.color ?: 0xFF22D3EE.toInt()
            txtStatus.setTextColor(color)
            liveDot.backgroundTintList = ColorStateList.valueOf(color)
            txtFile.setTextColor(
                if (status == null) 0xFFCBD5E1.toInt() else 0xFFF8FAFC.toInt()
            )
            txtTitle.visibility =
                if (status == null || row.title.isBlank()) View.GONE else View.VISIBLE
            txtTitle.text = row.title
        }
    }
}
