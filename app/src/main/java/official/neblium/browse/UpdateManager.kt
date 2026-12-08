package official.neblium.browse

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val version: String,
    val tag: String,
    val notes: String,
    val apkUrl: String,
    val pageUrl: String
)

object UpdateManager {

    private const val REPO = "gabcodes19-qpp/Neblium"
    private const val API_URL = "https://api.github.com/repos/$REPO/releases/latest"
    private const val RELEASES_URL = "https://github.com/$REPO/releases/latest"
    private const val CHANNEL_ID = "neblium_updates"
    private const val PREFS = "neblium_prefs"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    // --------------------------------------------------------------- check

    fun check(): UpdateInfo? {
        return try {
            val request = Request.Builder()
                .url(API_URL)
                .header("User-Agent", "Neblium-Android/${BuildConfig.VERSION_NAME}")
                .header("Accept", "application/vnd.github+json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                val obj = JSONObject(body)
                val tag = obj.optString("tag_name")
                val version = tag.removePrefix("v").ifBlank {
                    obj.optString("name").removePrefix("v")
                }
                if (version.isBlank() || !isNewer(version, BuildConfig.VERSION_NAME)) {
                    return@use null
                }
                val assets = obj.optJSONArray("assets") ?: JSONArray()
                var apkUrl = ""
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url")
                        break
                    }
                }
                if (apkUrl.isBlank()) return@use null
                UpdateInfo(
                    version = version,
                    tag = tag,
                    notes = obj.optString("body"),
                    apkUrl = apkUrl,
                    pageUrl = obj.optString("html_url").ifBlank { RELEASES_URL }
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isNewer(latest: String, current: String): Boolean {
        val a = versionParts(latest)
        val b = versionParts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun versionParts(version: String): List<Int> =
        Regex("\\d+").findAll(version).map { it.value.toIntOrNull() ?: 0 }.toList()

    // ---------------------------------------------------------- notification

    fun notifyAvailable(context: Context, info: UpdateInfo) {
        val prefs = prefs(context)
        if (prefs.getString("notified_update", "") == info.version) return
        if (!canNotify(context)) return
        ensureChannel(context)

        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_SHOW_UPDATE, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            context, 1001, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val featureLines = info.notes.lineSequence()
            .map { line ->
                line.trim()
                    .removePrefix("-").removePrefix("*").removePrefix("#").trim()
                    .replace("**", "").replace("`", "")
            }
            .filter { it.isNotBlank() && !it.startsWith(">") }
            .take(8)
            .toList()
        val bigText = if (featureLines.isEmpty()) {
            info.notes.ifBlank { "A new Neblium build is ready to install." }
        } else {
            "What's new:\n" + featureLines.joinToString("\n")
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Neblium ${info.version} is ready")
            .setContentText("Tap to see what's new and install the update.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(1001, notification)
        } catch (_: SecurityException) {
            return
        }
        prefs.edit().putString("notified_update", info.version).apply()
    }

    // --------------------------------------------------------------- dialog

    fun showDialog(activity: Activity, info: UpdateInfo) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_update, null)
        view.findViewById<TextView>(R.id.txtUpdateVersion).text = "Neblium v${info.version}"
        view.findViewById<TextView>(R.id.txtUpdateNotes).text =
            displayNotes(info.notes).ifBlank { "A new Neblium build is ready to install." }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(view)
            .setPositiveButton("Update now", null)
            .setNegativeButton("Later", null)
            .setNeutralButton("Release page", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                download(activity, info)
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                dialog.dismiss()
                openUrl(activity, info.pageUrl)
            }
            if (info.pageUrl.isBlank()) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).visibility = View.GONE
            }
        }
        dialog.show()
    }

    // ------------------------------------------------------------- download

    fun download(activity: Activity, info: UpdateInfo) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            askInstallPermission(activity)
            return
        }
        val directory = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (directory == null) {
            Toast.makeText(activity, "Storage is not available", Toast.LENGTH_LONG).show()
            return
        }
        val file = File(directory, "Neblium-${info.version}.apk")
        if (file.exists()) file.delete()

        val request = DownloadManager.Request(Uri.parse(info.apkUrl))
            .setTitle("Neblium ${info.version}")
            .setDescription("Downloading update…")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, file.name)
            .setMimeType("application/vnd.android.package-archive")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)

        val manager = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val id = manager.enqueue(request)
        prefs(activity).edit()
            .putLong("pending_download", id)
            .putString("pending_apk", file.absolutePath)
            .putString("pending_version", info.version)
            .apply()
        Toast.makeText(activity, "Downloading Neblium ${info.version}…", Toast.LENGTH_SHORT).show()
    }

    fun handleDownloadComplete(activity: Activity, downloadId: Long) {
        val p = prefs(activity)
        if (downloadId != p.getLong("pending_download", -1L)) return
        val manager = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = manager.query(DownloadManager.Query().setFilterById(downloadId))
        if (cursor != null) {
            cursor.use {
                if (it.moveToFirst()) {
                    val status = it.getInt(
                        it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                    )
                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            val path = p.getString("pending_apk", null)
                            p.edit().remove("pending_download").remove("pending_apk").apply()
                            if (path != null) install(activity, path)
                        }
                        DownloadManager.STATUS_FAILED -> {
                            p.edit().remove("pending_download").remove("pending_apk").apply()
                            Toast.makeText(
                                activity, "Update download failed. Try again.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------- install

    fun install(activity: Activity, path: String) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            askInstallPermission(activity)
            return
        }
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(activity, "The downloaded update is missing", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(
                activity, "${activity.packageName}.fileprovider", file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(
                activity, "Could not open the installer: ${e.message}", Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun askInstallPermission(activity: Activity) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Allow update installs")
            .setMessage(
                "Android needs your permission to install the Neblium update. " +
                        "Enable \"Allow from this source\", then tap Update again."
            )
            .setPositiveButton("Open settings") { _, _ ->
                runCatching {
                    activity.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")
                        )
                    )
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --------------------------------------------------------------- helpers

    private fun displayNotes(raw: String): String =
        raw.lineSequence()
            .map { line ->
                line.trim()
                    .removePrefix("#").trim()
                    .replace("**", "")
                    .replace("`", "")
            }
            .joinToString("\n")
            .trim()

    private fun openUrl(context: Context, url: String) {
        if (url.isBlank()) return
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Neblium updates",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                channel.description = "New Neblium versions and what changed"
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun canNotify(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
