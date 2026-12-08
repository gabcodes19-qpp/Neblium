package official.neblium.browse

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

class CheckerActivity : AppCompatActivity() {

    private data class InputFile(val name: String, val text: String)

    private companion object {
        const val EXTRA_PLATFORM = "official.neblium.browse.CHECKER_PLATFORM"
        const val MAX_FILES = 500
        const val MAX_TEXT = 2 * 1024 * 1024
        const val MAX_NESTED_ZIP = 8 * 1024 * 1024
        const val PARALLEL = 4
        val COOKIE_EXTENSIONS = setOf("txt", "json", "cookies", "cookie", "text")
    }

    private var selected: Platform = Platform.ROBLOX
    private var checking = false
    private val resultsByPlatform = linkedMapOf<Platform, MutableList<CheckResult>>()

    private lateinit var platformTabs: TabLayout
    private lateinit var resultsList: RecyclerView
    private lateinit var progressBox: LinearLayout
    private lateinit var checkProgress: ProgressBar
    private lateinit var txtProgress: TextView
    private lateinit var txtSummary: TextView

    private lateinit var livePanel: View
    private lateinit var liveList: RecyclerView
    private lateinit var txtLiveCount: TextView
    private lateinit var txtLivePremium: TextView
    private lateinit var txtLiveFree: TextView
    private lateinit var txtLiveHits: TextView
    private lateinit var txtLiveInvalid: TextView
    private lateinit var txtLiveDead: TextView
    private lateinit var txtLiveErrors: TextView

    private val liveAdapter = LiveAdapter()

    private var livePremium = 0
    private var liveFree = 0
    private var liveHits = 0
    private var liveInvalid = 0
    private var liveDead = 0
    private var liveErrors = 0

    private val adapter = CheckerAdapter(
        onUse = { result -> activate(result) },
        onDirect = { result -> direct(result) },
        onCopy = { result -> copy(result) },
        onOpenActive = { active -> openActive(active) },
        onClearActive = { active -> clearActive(active) }
    )

    private val zipPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) loadZip(uri)
    }

    private val filesPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) loadFiles(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_checker)

        selected = Platform.of(intent.getStringExtra(EXTRA_PLATFORM))

        platformTabs = findViewById(R.id.platformTabs)
        resultsList = findViewById(R.id.resultsList)
        progressBox = findViewById(R.id.progressBox)
        checkProgress = findViewById(R.id.checkProgress)
        txtProgress = findViewById(R.id.txtProgress)
        txtSummary = findViewById(R.id.txtSummary)

        livePanel = findViewById(R.id.livePanel)
        liveList = findViewById(R.id.liveList)
        txtLiveCount = findViewById(R.id.txtLiveCount)
        txtLivePremium = findViewById(R.id.txtLivePremium)
        txtLiveFree = findViewById(R.id.txtLiveFree)
        txtLiveHits = findViewById(R.id.txtLiveHits)
        txtLiveInvalid = findViewById(R.id.txtLiveInvalid)
        txtLiveDead = findViewById(R.id.txtLiveDead)
        txtLiveErrors = findViewById(R.id.txtLiveErrors)

        resultsList.layoutManager = LinearLayoutManager(this)
        resultsList.adapter = adapter

        liveList.layoutManager = LinearLayoutManager(this)
        liveList.adapter = liveAdapter

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnClearResults).setOnClickListener { confirmClear() }

        findViewById<View>(R.id.btnZip).setOnClickListener {
            runCatching { zipPicker.launch(arrayOf("*/*")) }
                .onFailure { toast("No file picker available") }
        }
        findViewById<View>(R.id.btnFiles).setOnClickListener {
            runCatching { filesPicker.launch(arrayOf("*/*")) }
                .onFailure { toast("No file picker available") }
        }
        findViewById<View>(R.id.btnPaste).setOnClickListener { showPasteDialog() }

        loadSavedResults()
        setupTabs()
        rebuild()
    }

    private fun loadSavedResults() {
        CheckStore.load(this).forEach { result ->
            resultsByPlatform.getOrPut(result.platform) { mutableListOf() }.add(result)
        }
    }

    // ---------------------------------------------------------------- tabs

    private fun setupTabs() {
        platformTabs.removeAllTabs()
        Platform.entries.forEach { platform ->
            platformTabs.addTab(platformTabs.newTab().setText(platform.label))
        }
        platformTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                selected = Platform.entries[tab.position]
                rebuild()
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit

            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        platformTabs.getTabAt(Platform.entries.indexOf(selected))?.select()
    }

    private fun selectPlatform(platform: Platform) {
        val index = Platform.entries.indexOf(platform)
        val tab = platformTabs.getTabAt(index)
        if (tab != null && platformTabs.selectedTabPosition != index) {
            tab.select()
        } else {
            selected = platform
            rebuild()
        }
    }

    private fun rebuild() {
        val items = mutableListOf<CheckerItem>()

        CookieStore.active(this, selected)?.let { active ->
            items.add(CheckerItem.Active(active))
        }

        val results = resultsByPlatform[selected].orEmpty().sortedWith(
            compareBy<CheckResult>(
                { it.status.rank },
                { if (it.paid) 0 else 1 },
                { -it.checkedAt }
            )
        )
        results.forEach { items.add(CheckerItem.Result(it)) }
        if (results.isEmpty()) items.add(CheckerItem.Empty(selected))

        adapter.submit(items)

        val hits = results.count { it.status == CheckStatus.HIT }
        val free = results.count { it.status == CheckStatus.FREE }
        val premium = results.count { it.paid && it.isUsable }
        val dead = results.count { it.status == CheckStatus.DEAD }
        val empty = results.count { it.status == CheckStatus.EMPTY }
        txtSummary.text = when {
            results.isEmpty() -> "${selected.label} · ready"
            else -> buildString {
                append(selected.label)
                append(" · ").append(results.size)
                append(if (results.size == 1) " check" else " checks")
                if (premium > 0) append(" · ").append(premium).append(" premium")
                if (hits > 0) append(" · ").append(hits)
                    .append(if (hits == 1) " hit" else " hits")
                if (free > 0) append(" · ").append(free).append(" free")
                if (dead > 0) append(" · ").append(dead).append(" dead")
                if (empty > 0) append(" · ").append(empty).append(" invalid")
            }
        }
    }

    // ------------------------------------------------------------- imports

    private fun loadZip(uri: Uri) {
        if (checking) {
            toast("A check is already running")
            return
        }
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) {
                runCatching { readZip(uri) }.getOrElse { emptyList() }
            }
            if (files.isEmpty()) {
                toast("No .txt or .json cookie files found in that ZIP")
                return@launch
            }
            startCheck(files, includeEmpty = false, jumpToHit = false)
        }
    }

    private fun loadFiles(uris: List<Uri>) {
        if (checking) {
            toast("A check is already running")
            return
        }
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) { readFiles(uris) }
            if (files.isEmpty()) {
                toast("Those files were empty or unreadable")
                return@launch
            }
            startCheck(files, includeEmpty = true, jumpToHit = false)
        }
    }

    private fun readZip(uri: Uri): List<InputFile> {
        val out = mutableListOf<InputFile>()
        val stream = contentResolver.openInputStream(uri) ?: return emptyList()
        stream.use { collectZip(it, out, 0, "") }
        return out
    }

    private fun collectZip(
        stream: InputStream,
        out: MutableList<InputFile>,
        depth: Int,
        prefix: String
    ) {
        if (depth > 2 || out.size >= MAX_FILES) return
        ZipInputStream(BufferedInputStream(stream)).use { zip ->
            while (out.size < MAX_FILES) {
                val entry = zip.nextEntry ?: break
                try {
                    val name = prefix + entry.name.replace('\\', '/')
                    val base = name.substringAfterLast('/')
                    val lower = name.lowercase(Locale.US)

                    when {
                        entry.isDirectory -> Unit
                        name.contains("__MACOSX/") -> Unit
                        base.startsWith(".") -> Unit
                        lower.endsWith(".zip") -> {
                            if (depth < 2) {
                                val bytes = readBytes(zip, MAX_NESTED_ZIP)
                                if (bytes.isNotEmpty()) {
                                    collectZip(
                                        ByteArrayInputStream(bytes),
                                        out,
                                        depth + 1,
                                        name.substringBeforeLast('.', name) + "/"
                                    )
                                }
                            }
                        }
                        isCookieFile(name) -> {
                            val text = readText(zip, MAX_TEXT)
                            if (text.isNotBlank() && !text.contains('\u0000')) {
                                out.add(InputFile(name, text))
                            }
                        }
                    }
                } finally {
                    runCatching { zip.closeEntry() }
                }
            }
        }
    }

    private fun isCookieFile(name: String): Boolean {
        val base = name.substringAfterLast('/')
        if (base.isBlank() || base.startsWith(".") || base.startsWith("__")) return false
        val dot = base.lastIndexOf('.')
        if (dot < 0) return true
        return base.substring(dot + 1).lowercase(Locale.US) in COOKIE_EXTENSIONS
    }

    private fun readFiles(uris: List<Uri>): List<InputFile> {
        val out = mutableListOf<InputFile>()
        for (uri in uris.take(MAX_FILES)) {
            val text = runCatching {
                contentResolver.openInputStream(uri)?.use { readText(it, MAX_TEXT) }
            }.getOrNull()
            if (text.isNullOrBlank() || text.contains('\u0000')) continue
            val name = displayName(uri) ?: "cookie-${out.size + 1}.txt"
            out.add(InputFile(name, text))
        }
        return out
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index) else null
            } else {
                null
            }
        }
    }.getOrNull()

    private fun readText(stream: InputStream, limit: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (total < limit) {
            val read = stream.read(buffer, 0, minOf(buffer.size, limit - total))
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        return out.toString("UTF-8")
    }

    private fun readBytes(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (total < limit) {
            val read = stream.read(buffer, 0, minOf(buffer.size, limit - total))
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    // -------------------------------------------------------------- checks

    private fun startCheck(files: List<InputFile>, includeEmpty: Boolean, jumpToHit: Boolean) {
        if (checking) {
            toast("A check is already running")
            return
        }
        checking = true
        progressBox.visibility = View.VISIBLE
        livePanel.visibility = View.VISIBLE
        checkProgress.progress = 0
        txtProgress.text = "Checking 0 of ${files.size}…"
        txtLiveCount.text = "0 / ${files.size}"
        resetLiveCounters()

        // Every file gets a stable session number before checking starts so the
        // live list and the saved results share the same S1, S2, S3 labels.
        val firstSession = CheckStore.allocateSessions(this, files.size)
        val sessionByIndex = files.indices.associateWith { firstSession + it }

        liveAdapter.submit(
            files.mapIndexed { index, file -> LiveRow(sessionByIndex.getValue(index), file.name) }
        )

        val basePlatform = selected
        val done = AtomicInteger(0)
        val collected = Collections.synchronizedList(mutableListOf<CheckResult>())

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    files.withIndex().chunked(PARALLEL).forEach { chunk ->
                        chunk.map { (index, file) ->
                            async {
                                val session = sessionByIndex.getValue(index)
                                val results = checkFile(file, basePlatform, includeEmpty, session)
                                collected.addAll(results)
                                val count = done.incrementAndGet()
                                withContext(Dispatchers.Main) {
                                    onFileChecked(file, session, results, count, files.size)
                                }
                            }
                        }.awaitAll()
                    }
                }

                val snapshot = collected.toList()
                if (snapshot.isEmpty()) {
                    toast("No supported cookies found — nothing to check")
                    return@launch
                }
                for (result in snapshot) {
                    val bucket = resultsByPlatform
                        .getOrPut(result.platform) { mutableListOf() }
                    bucket.removeAll { it.file == result.file && it.platform == result.platform }
                    bucket.add(0, result)
                }
                persistResults()

                if (jumpToHit) {
                    snapshot.firstOrNull { it.isUsable }?.let { selectPlatform(it.platform) }
                } else if (snapshot.none { it.platform == selected }) {
                    selectPlatform(snapshot.first().platform)
                }

                rebuild()
                showDoneDialog(snapshot)
            } catch (e: Exception) {
                toast("Check failed: ${e.message}")
            } finally {
                checking = false
                progressBox.visibility = View.GONE
            }
        }
    }

    private fun checkFile(
        file: InputFile,
        basePlatform: Platform,
        includeEmpty: Boolean,
        session: Int
    ): List<CheckResult> {
        val matches = try {
            Platform.entries
                .map { platform -> CookieParser.parse(file.text, file.name, platform) }
                .filter { it.hasRequired() }
        } catch (_: Exception) {
            emptyList()
        }

        if (matches.isEmpty()) {
            if (!includeEmpty) return emptyList()
            val parsed = CookieParser.parse(file.text, file.name, basePlatform)
            return listOf(
                CheckResult(
                    platform = basePlatform,
                    file = file.name,
                    status = CheckStatus.EMPTY,
                    title = "No ${basePlatform.label} session cookie",
                    subtitle = "Expected ${basePlatform.tokenName} in this file.",
                    cookies = parsed.cookies,
                    session = session
                )
            )
        }

        val results = matches.map { parsed ->
            try {
                Checkers.check(parsed.platform, parsed)
            } catch (e: Exception) {
                CheckResult(
                    platform = parsed.platform,
                    file = file.name,
                    status = CheckStatus.ERROR,
                    title = "Check failed",
                    subtitle = e.message ?: "Unexpected error",
                    cookies = parsed.cookies
                )
            }
        }

        // A single file can hold cookies for more than one platform. The first
        // result keeps the file's session number, extras get their own.
        return results.mapIndexed { index, result ->
            val assigned = if (index == 0) {
                session
            } else {
                CheckStore.allocateSessions(this, 1)
            }
            result.copy(session = assigned)
        }
    }

    private fun onFileChecked(
        file: InputFile,
        session: Int,
        results: List<CheckResult>,
        done: Int,
        total: Int
    ) {
        checkProgress.progress = (done * 100) / total
        txtProgress.text = "Checking $done of $total · ${file.name}"
        txtLiveCount.text = "$done / $total"

        val primary = results.minByOrNull { it.status.rank }
        for (result in results) {
            if (result.paid && result.isUsable) livePremium++
            when (result.status) {
                CheckStatus.HIT -> liveHits++
                CheckStatus.FREE -> liveFree++
                CheckStatus.DEAD -> liveDead++
                CheckStatus.EMPTY -> liveInvalid++
                CheckStatus.ERROR -> liveErrors++
            }
        }
        renderLiveCounters()

        if (primary != null) {
            liveAdapter.update(session, primary.status, liveTitle(primary))
        } else {
            liveAdapter.update(session, CheckStatus.EMPTY, "No supported cookie in this file")
        }
    }

    private fun liveTitle(result: CheckResult): String = buildList {
        add(result.title.ifBlank { result.platform.label })
        if (result.plan.isNotBlank()) add(result.plan)
        if (result.session > 0) add("Session ${result.session}")
    }.joinToString(" · ")

    private fun resetLiveCounters() {
        livePremium = 0
        liveFree = 0
        liveHits = 0
        liveInvalid = 0
        liveDead = 0
        liveErrors = 0
        renderLiveCounters()
    }

    private fun renderLiveCounters() {
        txtLivePremium.text = livePremium.toString()
        txtLiveFree.text = liveFree.toString()
        txtLiveHits.text = liveHits.toString()
        txtLiveInvalid.text = liveInvalid.toString()
        txtLiveDead.text = liveDead.toString()
        txtLiveErrors.text = liveErrors.toString()
    }

    private fun persistResults() {
        val flat = resultsByPlatform.values.flatten()
        CheckStore.save(this, flat)
    }

    // ------------------------------------------------------- done summary

    private fun showDoneDialog(snapshot: List<CheckResult>) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_check_done, null)
        val premium = snapshot.filter { it.paid && it.isUsable }
            .sortedBy { it.status.rank }
        val free = snapshot.filter { it.status == CheckStatus.FREE }
        val hits = snapshot.filter { it.status == CheckStatus.HIT }
        val invalid = snapshot.count { it.status == CheckStatus.EMPTY }
        val dead = snapshot.count { it.status == CheckStatus.DEAD }
        val errors = snapshot.count { it.status == CheckStatus.ERROR }

        view.findViewById<TextView>(R.id.txtDoneSubtitle).text = buildString {
            append(snapshot.size)
            append(if (snapshot.size == 1) " cookie checked" else " cookies checked")
            append(" · ")
            append(premium.size + free.size)
            append(" usable session")
            if (premium.size + free.size != 1) append("s")
        }
        view.findViewById<TextView>(R.id.txtDonePremium).text = premium.size.toString()
        view.findViewById<TextView>(R.id.txtDoneFree).text = free.size.toString()
        view.findViewById<TextView>(R.id.txtDoneHits).text = hits.size.toString()
        view.findViewById<TextView>(R.id.txtDoneInvalid).text = invalid.toString()
        view.findViewById<TextView>(R.id.txtDoneDead).text = dead.toString()
        view.findViewById<TextView>(R.id.txtDoneErrors).text = errors.toString()

        val container = view.findViewById<LinearLayout>(R.id.doneList)
        addDoneSection(container, "PREMIUM SESSIONS", 0xFFFBBF24.toInt(), premium)
        addDoneSection(container, "FREE SESSIONS", 0xFF38BDF8.toInt(), free)
        addDoneSection(container, "HITS", 0xFF22C55E.toInt(), hits)
        if (premium.isEmpty() && free.isEmpty() && hits.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No premium, free or hit results in this run."
                setTextColor(color(R.color.muted))
                textSize = 12f
                setPadding(0, dp(10), 0, dp(6))
            }
            container.addView(empty)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(view)
            .create()
        view.findViewById<View>(R.id.btnDoneClose).setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun addDoneSection(
        container: LinearLayout,
        title: String,
        accent: Int,
        results: List<CheckResult>
    ) {
        if (results.isEmpty()) return

        val header = TextView(this).apply {
            text = "$title · ${results.size}"
            setTextColor(accent)
            textSize = 10f
            letterSpacing = 0.12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(2))
        }
        container.addView(header)

        results.forEach { result ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }

            val chip = TextView(this).apply {
                text = if (result.session > 0) "S${result.session}" else result.status.label
                setTextColor(color(R.color.nebula_cyan))
                textSize = 9f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                background = ContextCompat.getDrawable(this@CheckerActivity, R.drawable.bg_chip)
                setPadding(dp(6), dp(2), dp(6), dp(2))
            }
            row.addView(chip)

            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), 0, 0, 0)
            }
            row.addView(
                column,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )

            val name = TextView(this).apply {
                text = buildString {
                    append(result.title.ifBlank { result.platform.label })
                    append("  ·  ")
                    append(result.status.label)
                }
                setTextColor(color(R.color.text))
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            column.addView(name)

            val meta = buildList {
                add(result.platform.label)
                if (result.plan.isNotBlank()) add(result.plan)
                if (result.price.isNotBlank()) add(result.price)
                if (result.renews.isNotBlank()) add("renews ${result.renews}")
                if (result.subtitle.isNotBlank()) add(result.subtitle)
            }.joinToString(" · ")
            if (meta.isNotBlank()) {
                val sub = TextView(this).apply {
                    text = meta
                    setTextColor(color(R.color.muted))
                    textSize = 11f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                column.addView(sub)
            }

            container.addView(row)
        }
    }

    // --------------------------------------------------------------- paste

    private fun showPasteDialog() {
        val input = EditText(this).apply {
            hint = "Cookie header, Netscape line, JSON export or raw token"
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.muted))
            textSize = 13f
            gravity = Gravity.TOP
            minLines = 6
            maxLines = 10
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = ContextCompat.getDrawable(this@CheckerActivity, R.drawable.bg_url)
        }
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(
                input,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Paste cookie")
            .setMessage(
                "Paste the export for ${selected.label} (${selected.tokenName}). " +
                        "Other platforms are detected automatically."
            )
            .setView(wrapper)
            .setPositiveButton("Check", null)
            .setNeutralButton("Clipboard", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text?.toString().orEmpty().trim()
                if (raw.isEmpty()) {
                    toast("Paste something first")
                    return@setOnClickListener
                }
                dialog.dismiss()
                startCheck(
                    listOf(InputFile("Pasted cookie", raw)),
                    includeEmpty = true,
                    jumpToHit = true
                )
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val text = readClipboard()
                if (text.isNullOrBlank()) {
                    toast("Clipboard is empty")
                } else {
                    input.setText(text)
                    input.setSelection(input.text.length)
                }
            }
        }
        dialog.show()
    }

    private fun readClipboard(): String? {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = manager.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(this)?.toString()
    }

    // ------------------------------------------------------------- actions

    private fun activate(result: CheckResult) {
        if (!result.isUsable) {
            toast("That cookie is not valid")
            return
        }
        CookieStore.activate(this, result)
        rebuild()
        toast(sessionLabel(result).let { "${result.platform.label} session pinned ($it)" })
    }

    private fun direct(result: CheckResult) {
        if (!result.isUsable) {
            toast("That cookie is not valid")
            return
        }
        CookieStore.activate(this, result)
        openBrowser(result.platform.homeUrl)
    }

    private fun openActive(active: ActiveCookie) {
        CookieStore.reapply(this, active)
        openBrowser(active.platform.homeUrl)
    }

    private fun clearActive(active: ActiveCookie) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear ${active.platform.label} cookie?")
            .setMessage("Neblium will forget the pinned session and remove its cookies.")
            .setPositiveButton("Clear") { _, _ ->
                CookieStore.clear(this, active.platform)
                rebuild()
                toast("${active.platform.label} cookie cleared")
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    private fun openBrowser(url: String) {
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_URL, url)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
        finish()
    }

    private fun copy(result: CheckResult) {
        val text = result.cookieHeader.ifBlank { result.title }
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("Neblium cookie", text))
        toast("Cookie copied")
    }

    private fun confirmClear() {
        if (resultsByPlatform.values.all { it.isEmpty() }) {
            toast("There are no results to clear")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear results?")
            .setMessage("Checked results for every platform are removed. Your pinned cookie stays active.")
            .setPositiveButton("Clear") { _, _ ->
                resultsByPlatform.clear()
                CheckStore.clear(this)
                liveAdapter.submit(emptyList())
                livePanel.visibility = View.GONE
                resetLiveCounters()
                rebuild()
                toast("Results cleared")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------- helpers

    private fun sessionLabel(result: CheckResult): String =
        if (result.session > 0) "Session ${result.session}" else "latest"

    private fun color(resId: Int): Int = ContextCompat.getColor(this, resId)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
