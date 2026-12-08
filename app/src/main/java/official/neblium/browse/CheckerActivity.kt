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

        resultsList.layoutManager = LinearLayoutManager(this)
        resultsList.adapter = adapter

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

        setupTabs()
        rebuild()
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
        val dead = results.count { it.status == CheckStatus.DEAD }
        val empty = results.count { it.status == CheckStatus.EMPTY }
        txtSummary.text = when {
            results.isEmpty() -> "${selected.label} · ready"
            else -> buildString {
                append(selected.label)
                append(" · ").append(results.size)
                append(if (results.size == 1) " check" else " checks")
                if (hits > 0) append(" · ").append(hits)
                    .append(if (hits == 1) " hit" else " hits")
                if (free > 0) append(" · ").append(free).append(" valid")
                if (dead > 0) append(" · ").append(dead).append(" dead")
                if (empty > 0) append(" · ").append(empty).append(" empty")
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
        checkProgress.progress = 0
        txtProgress.text = "Checking 0 of ${files.size}…"

        val basePlatform = selected
        val done = AtomicInteger(0)
        val collected = Collections.synchronizedList(mutableListOf<CheckResult>())

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    files.chunked(PARALLEL).forEach { chunk ->
                        chunk.map { file ->
                            async {
                                val results = checkFile(file, basePlatform, includeEmpty)
                                collected.addAll(results)
                                val count = done.incrementAndGet()
                                withContext(Dispatchers.Main) {
                                    checkProgress.progress = (count * 100) / files.size
                                    txtProgress.text =
                                        "Checking $count of ${files.size} · ${file.name}"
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
                    bucket.removeAll { it.file == result.file }
                    bucket.add(0, result)
                }

                if (jumpToHit) {
                    snapshot.firstOrNull { it.isUsable }?.let { selectPlatform(it.platform) }
                } else if (snapshot.none { it.platform == selected }) {
                    selectPlatform(snapshot.first().platform)
                }

                rebuild()
                val usable = snapshot.count { it.isUsable }
                toast("Checked ${files.size} file(s) · $usable valid")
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
        includeEmpty: Boolean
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
                    cookies = parsed.cookies
                )
            )
        }

        return matches.map { parsed ->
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
        toast("${result.platform.label} cookie pinned")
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
                rebuild()
                toast("Results cleared")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------- helpers

    private fun color(resId: Int): Int = ContextCompat.getColor(this, resId)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
