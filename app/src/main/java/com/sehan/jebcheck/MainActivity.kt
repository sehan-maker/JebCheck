package com.sehan.jebcheck

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.Settings
import android.util.Base64
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var printWebView: WebView? = null

    companion object {
        private const val REQ_NOTIF = 101
        private const val REQ_PICK_FOLDER = 301
        private const val PREFS_NAME = "jebcheck_native"
        private const val KEY_TREE_URI = "vault_tree_uri"
        private const val KEY_FOLDER_NAME = "vault_folder_name"
        private const val KEY_LAST_SAVED = "vault_last_saved"
        private const val INTERNAL_VAULT_FILE = "jebcheck_vault.json"
        private const val MAX_DAILY_SNAPSHOTS = 7
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        applySystemBars(false)
        requestNotifPermissionIfNeeded()

        webView = WebView(this)
        setContentView(webView)

        webView.setBackgroundColor(Color.parseColor("#0B0E11"))
        webView.overScrollMode = WebView.OVER_SCROLL_NEVER
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun applySystemBars(isLight: Boolean) {
        val bg = if (isLight) Color.parseColor("#F4F6F9") else Color.parseColor("#0B0E11")
        window.statusBarColor = bg
        window.navigationBarColor = bg
        try {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = isLight
            controller.isAppearanceLightNavigationBars = isLight
        } catch (_: Exception) {
        }
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_NOTIF
                )
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized) {
            webView.evaluateJavascript(
                "(function(){ return window.handleAndroidBack ? window.handleAndroidBack() : false; })()"
            ) { result ->
                if (result != "true") {
                    runOnUiThread { super.onBackPressed() }
                }
            }
        } else {
            super.onBackPressed()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_FOLDER && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: Exception) {
            }
            val doc = DocumentFile.fromTreeUri(this, uri)
            val folderName = doc?.name ?: "Safe Folder"
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString(KEY_TREE_URI, uri.toString())
                .putString(KEY_FOLDER_NAME, folderName)
                .apply()

            val statusB64 = Base64.encodeToString(
                buildVaultStatusJson().toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )
            runOnUiThread {
                webView.evaluateJavascript(
                    "window.onVaultFolderSelected && window.onVaultFolderSelected('$statusB64');",
                    null
                )
            }
        }
    }

    private fun getTreeDir(): DocumentFile? {
        val uriStr = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_TREE_URI, null)
            ?: return null
        return try {
            val dir = DocumentFile.fromTreeUri(this, Uri.parse(uriStr))
            if (dir != null && dir.exists() && dir.canWrite()) dir else null
        } catch (_: Exception) {
            null
        }
    }

    private fun writeDocFile(dir: DocumentFile, fileName: String, content: String): Boolean {
        return try {
            var target = dir.findFile(fileName)
            if (target == null) {
                target = dir.createFile("application/octet-stream", fileName)
            }
            val uri = target?.uri ?: return false
            contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: return false
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun pruneOldSnapshots(dir: DocumentFile) {
        try {
            val regex = Regex("^jebcheck_\\d{4}-\\d{2}-\\d{2}\\.json$")
            val snapshots = dir.listFiles()
                .filter { it.isFile && it.name != null && regex.matches(it.name!!) }
                .sortedByDescending { it.name!! }
            if (snapshots.size > MAX_DAILY_SNAPSHOTS) {
                snapshots.drop(MAX_DAILY_SNAPSHOTS).forEach { old ->
                    try {
                        old.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun buildVaultStatusJson(): String {
        val sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val dir = getTreeDir()
        var snapCount = 0
        if (dir != null) {
            try {
                val regex = Regex("^jebcheck_\\d{4}-\\d{2}-\\d{2}\\.json$")
                snapCount = dir.listFiles().count { it.isFile && it.name != null && regex.matches(it.name!!) }
            } catch (_: Exception) {
            }
        }
        val obj = JSONObject()
        obj.put("connected", dir != null)
        obj.put("folderName", if (dir != null) (dir.name ?: sp.getString(KEY_FOLDER_NAME, "Safe Folder")) else "")
        obj.put("lastSaved", sp.getString(KEY_LAST_SAVED, "") ?: "")
        obj.put("snapshotCount", snapCount)
        return obj.toString()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun setSystemBars(isLight: Boolean) {
            runOnUiThread { applySystemBars(isLight) }
        }

        @JavascriptInterface
        fun haptic() {
            runOnUiThread {
                try {
                    webView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun getVaultStatus(): String {
            return buildVaultStatusJson()
        }

        @JavascriptInterface
        fun pickBackupFolder() {
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                        )
                    }
                    startActivityForResult(intent, REQ_PICK_FOLDER)
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Folder picker open nahi hua", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun disconnectBackupFolder() {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .remove(KEY_TREE_URI)
                .remove(KEY_FOLDER_NAME)
                .apply()
        }

        @JavascriptInterface
        fun readInternalVault(): String {
            return try {
                val f = File(filesDir, INTERNAL_VAULT_FILE)
                if (f.exists()) f.readText(Charsets.UTF_8) else ""
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun saveVaultBackup(jsonData: String, dateStr: String, timeLabel: String) {
            Thread {
                try {
                    val tmp = File(filesDir, "$INTERNAL_VAULT_FILE.tmp")
                    val target = File(filesDir, INTERNAL_VAULT_FILE)
                    tmp.writeText(jsonData, Charsets.UTF_8)
                    if (!tmp.renameTo(target)) {
                        target.writeText(jsonData, Charsets.UTF_8)
                        tmp.delete()
                    }
                } catch (_: Exception) {
                }

                val dir = getTreeDir()
                if (dir != null) {
                    val ok = writeDocFile(dir, "jebcheck_backup.json", jsonData)
                    if (dateStr.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$"))) {
                        writeDocFile(dir, "jebcheck_${dateStr}.json", jsonData)
                        pruneOldSnapshots(dir)
                    }
                    if (ok) {
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                            .putString(KEY_LAST_SAVED, timeLabel)
                            .apply()
                    }
                    val statusB64 = Base64.encodeToString(
                        buildVaultStatusJson().toByteArray(Charsets.UTF_8),
                        Base64.NO_WRAP
                    )
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "window.onVaultSaved && window.onVaultSaved('$statusB64');",
                            null
                        )
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun listVaultBackups(): String {
            val arr = JSONArray()
            val dir = getTreeDir() ?: return arr.toString()
            try {
                val regex = Regex("^jebcheck_(backup|\\d{4}-\\d{2}-\\d{2})\\.json$")
                val files = dir.listFiles()
                    .filter { it.isFile && it.name != null && regex.matches(it.name!!) }
                    .sortedWith(compareByDescending<DocumentFile> { it.name == "jebcheck_backup.json" }.thenByDescending { it.name ?: "" })
                for (f in files) {
                    val o = JSONObject()
                    o.put("name", f.name ?: "")
                    o.put("modified", f.lastModified())
                    o.put("size", f.length())
                    arr.put(o)
                }
            } catch (_: Exception) {
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun restoreVaultFile(fileName: String) {
            Thread {
                try {
                    val dir = getTreeDir()
                    val doc = dir?.findFile(fileName)
                    val content = if (doc != null) {
                        contentResolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    } else null

                    if (!content.isNullOrBlank()) {
                        val b64 = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                        runOnUiThread {
                            webView.evaluateJavascript(
                                "window.onVaultRestored && window.onVaultRestored('$b64');",
                                null
                            )
                        }
                    } else {
                        runOnUiThread {
                            webView.evaluateJavascript(
                                "window.onVaultRestoreError && window.onVaultRestoreError('Backup file not found');",
                                null
                            )
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "window.onVaultRestoreError && window.onVaultRestoreError('Could not read backup file');",
                            null
                        )
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun shareBackupFile(jsonData: String, fileName: String) {
            Thread {
                try {
                    val safeName = if (fileName.endsWith(".json")) fileName else "JebCheck_Backup.json"
                    val outFile = File(filesDir, safeName)
                    outFile.writeText(jsonData, Charsets.UTF_8)
                    val uri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "$packageName.fileprovider",
                        outFile
                    )
                    runOnUiThread {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, safeName)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(share, "Share JebCheck Backup"))
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Backup share nahi ho paya", Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun shareText(text: String, preferWhatsApp: Boolean) {
            runOnUiThread {
                try {
                    if (preferWhatsApp) {
                        val waPackages = listOf("com.whatsapp", "com.whatsapp.w4b")
                        for (pkg in waPackages) {
                            try {
                                val waIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    setPackage(pkg)
                                    putExtra(Intent.EXTRA_TEXT, text)
                                }
                                startActivity(waIntent)
                                return@runOnUiThread
                            } catch (_: Exception) {
                            }
                        }
                    }
                    val generic = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    startActivity(Intent.createChooser(generic, "Share via"))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Share failed", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun printHtmlToPdf(htmlBase64: String, jobName: String) {
            runOnUiThread {
                try {
                    val html = String(Base64.decode(htmlBase64, Base64.DEFAULT), Charsets.UTF_8)
                    val safeName = jobName.replace(Regex("[^a-zA-Z0-9_\\- ]"), "").ifBlank { "JebCheck_Report" }
                    val wv = WebView(this@MainActivity)
                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            try {
                                val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                                val adapter = view?.createPrintDocumentAdapter(safeName) ?: return
                                val attrs = PrintAttributes.Builder()
                                    .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                                    .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                                    .build()
                                pm.print(safeName, adapter, attrs)
                            } catch (_: Exception) {
                                Toast.makeText(this@MainActivity, "PDF save open nahi hua", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    printWebView = wv
                    wv.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "PDF create nahi ho paya", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun downloadAndInstall(apkUrl: String) {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !packageManager.canRequestPackageInstalls()
                ) {
                    Toast.makeText(
                        this@MainActivity,
                        "Pehle 'Install unknown apps' allow karo, phir dobara Update dabao",
                        Toast.LENGTH_LONG
                    ).show()
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                    return@runOnUiThread
                }

                Toast.makeText(
                    this@MainActivity,
                    "Update download ho raha hai...",
                    Toast.LENGTH_SHORT
                ).show()

                Thread {
                    try {
                        val updatesDir = File(cacheDir, "updates")
                        if (!updatesDir.exists()) updatesDir.mkdirs()
                        val apkFile = File(updatesDir, "JebCheck-update.apk")

                        var currentUrl = apkUrl
                        var conn: HttpURLConnection
                        var redirects = 0
                        while (true) {
                            conn = URL(currentUrl).openConnection() as HttpURLConnection
                            conn.instanceFollowRedirects = false
                            conn.connectTimeout = 15000
                            conn.readTimeout = 30000
                            conn.setRequestProperty("User-Agent", "JebCheck-Updater")
                            val code = conn.responseCode
                            if (code in listOf(301, 302, 303, 307, 308) && redirects < 6) {
                                val next = conn.getHeaderField("Location") ?: break
                                conn.disconnect()
                                currentUrl = next
                                redirects++
                            } else {
                                break
                            }
                        }

                        if (conn.responseCode !in 200..299) {
                            throw Exception("HTTP ${conn.responseCode}")
                        }

                        conn.inputStream.use { input ->
                            FileOutputStream(apkFile).use { output ->
                                input.copyTo(output)
                            }
                        }
                        conn.disconnect()

                        runOnUiThread {
                            val uri = FileProvider.getUriForFile(
                                this@MainActivity,
                                "$packageName.fileprovider",
                                apkFile
                            )
                            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, "application/vnd.android.package-archive")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(installIntent)
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            Toast.makeText(
                                this@MainActivity,
                                "Direct download fail hua, browser mein khol raha hoon...",
                                Toast.LENGTH_SHORT
                            ).show()
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)))
                            } catch (_: Exception) {
                            }
                        }
                    }
                }.start()
            }
        }

        @JavascriptInterface
        fun updateNotifications(configJson: String) {
            try {
                val obj = JSONObject(configJson)
                val enabled = obj.optBoolean(
                    "nightEnabled",
                    obj.optBoolean("dailyEnabled", obj.optBoolean("nudgeEnabled", false))
                )
                val timeStr = obj.optString(
                    "nightTime",
                    obj.optString("dailyTime", obj.optString("nudgeTime", "21:30"))
                )
                scheduleDailyReminder(enabled, timeStr)
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
            }
        }
    }

    private fun scheduleDailyReminder(enabled: Boolean, timeStr: String) {
        val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(this, ReminderReceiver::class.java)
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            2001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        alarmManager.cancel(pendingIntent)
        if (!enabled) return

        val parts = timeStr.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull() ?: 21
        val minute = parts.getOrNull(1)?.toIntOrNull() ?: 30

        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }

        alarmManager.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            cal.timeInMillis,
            AlarmManager.INTERVAL_DAY,
            pendingIntent
        )
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val channelId = "jebcheck_reminders"
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "JebCheck Reminders",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            manager.createNotificationChannel(channel)
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            2002,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("JebCheck")
            .setContentText("Aaj ka koi kharcha likhna bacha hai?")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        manager.notify(2001, notif)
    }
}
