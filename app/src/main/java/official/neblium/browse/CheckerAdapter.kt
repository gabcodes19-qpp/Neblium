package official.neblium.browse

import android.content.res.ColorStateList
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton

sealed class CheckerItem {
    data class Active(val cookie: ActiveCookie) : CheckerItem()
    data class Result(val result: CheckResult) : CheckerItem()
    data class Empty(val platform: Platform) : CheckerItem()
}

class CheckerAdapter(
    private val onUse: (CheckResult) -> Unit,
    private val onDirect: (CheckResult) -> Unit,
    private val onCopy: (CheckResult) -> Unit,
    private val onOpenActive: (ActiveCookie) -> Unit,
    private val onClearActive: (ActiveCookie) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private companion object {
        const val TYPE_ACTIVE = 0
        const val TYPE_RESULT = 1
        const val TYPE_EMPTY = 2
    }

    private val items = mutableListOf<CheckerItem>()

    fun submit(newItems: List<CheckerItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is CheckerItem.Active -> TYPE_ACTIVE
        is CheckerItem.Result -> TYPE_RESULT
        is CheckerItem.Empty -> TYPE_EMPTY
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_ACTIVE -> ActiveHolder(inflater.inflate(R.layout.item_active, parent, false))
            TYPE_EMPTY -> EmptyHolder(inflater.inflate(R.layout.item_empty, parent, false))
            else -> ResultHolder(inflater.inflate(R.layout.item_result, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is CheckerItem.Active -> (holder as ActiveHolder).bind(item.cookie)
            is CheckerItem.Result -> (holder as ResultHolder).bind(item.result)
            is CheckerItem.Empty -> (holder as EmptyHolder).bind(item.platform)
        }
    }

    inner class ResultHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val statusBar: View = view.findViewById(R.id.statusBar)
        private val txtStatus: TextView = view.findViewById(R.id.txtStatus)
        private val txtPaid: TextView = view.findViewById(R.id.txtPaid)
        private val txtFile: TextView = view.findViewById(R.id.txtFile)
        private val txtTitle: TextView = view.findViewById(R.id.txtTitle)
        private val txtSubtitle: TextView = view.findViewById(R.id.txtSubtitle)
        private val txtDetails: TextView = view.findViewById(R.id.txtDetails)
        private val btnCopy: MaterialButton = view.findViewById(R.id.btnCopy)
        private val btnUse: MaterialButton = view.findViewById(R.id.btnUse)
        private val btnOpen: MaterialButton = view.findViewById(R.id.btnOpen)

        fun bind(result: CheckResult) {
            statusBar.backgroundTintList = ColorStateList.valueOf(result.status.color)
            txtStatus.text = result.status.label
            txtStatus.setTextColor(result.status.color)
            txtFile.text = result.file
            txtTitle.text = result.title.ifBlank { result.platform.label }
            txtSubtitle.text = result.subtitle
            txtSubtitle.visibility = if (result.subtitle.isBlank()) View.GONE else View.VISIBLE

            val lines: List<String> = buildList {
                result.details.forEach { (label, value) ->
                    if (value.isNotBlank()) add("• $label: $value")
                }
                if (result.note.isNotBlank()) add("• ${result.note}")
            }
            txtDetails.text = lines.joinToString("\n")
            txtDetails.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE

            txtPaid.visibility = if (result.paid) View.VISIBLE else View.GONE
            btnUse.visibility = if (result.isUsable) View.VISIBLE else View.GONE
            btnOpen.visibility = if (result.isUsable) View.VISIBLE else View.GONE

            btnCopy.setOnClickListener { onCopy(result) }
            btnUse.setOnClickListener { onUse(result) }
            btnOpen.setOnClickListener { onDirect(result) }
        }
    }

    inner class ActiveHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val txtPlatform: TextView = view.findViewById(R.id.txtActivePlatform)
        private val txtTitle: TextView = view.findViewById(R.id.txtActiveTitle)
        private val txtSubtitle: TextView = view.findViewById(R.id.txtActiveSubtitle)
        private val btnOpen: MaterialButton = view.findViewById(R.id.btnActiveOpen)
        private val btnClear: MaterialButton = view.findViewById(R.id.btnActiveClear)

        fun bind(cookie: ActiveCookie) {
            txtPlatform.text = cookie.platform.label
            txtTitle.text = cookie.title.ifBlank { cookie.platform.label }
            val pinned = DateUtils.getRelativeTimeSpanString(
                cookie.setAt,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS
            )
            txtSubtitle.text = listOf(
                cookie.subtitle.ifBlank { "Session pinned and ready to open." },
                "pinned $pinned"
            ).filter { it.isNotBlank() }.joinToString(" · ")
            btnOpen.setOnClickListener { onOpenActive(cookie) }
            btnClear.setOnClickListener { onClearActive(cookie) }
        }
    }

    inner class EmptyHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val txtTitle: TextView = view.findViewById(R.id.txtEmptyTitle)
        private val txtBody: TextView = view.findViewById(R.id.txtEmptyBody)

        fun bind(platform: Platform) {
            txtTitle.text = "No ${platform.label} checks yet"
            val hint = when (platform) {
                Platform.ROBLOX ->
                    "Roblox exports need the .ROBLOSECURITY cookie. Every .txt or .json file is checked on its own."
                Platform.CURSOR ->
                    "Cursor exports need WorkosCursorSessionToken. Imported files are checked one by one."
                Platform.NETFLIX ->
                    "Netflix exports need NetflixId and SecureNetflixId. Each file is checked separately."
                Platform.CLAUDE ->
                    "Claude exports need sessionKey. Each .txt or .json file is checked separately."
            }
            txtBody.text = "$hint\n\nTap ZIP, Files or Paste to start."
        }
    }
}
