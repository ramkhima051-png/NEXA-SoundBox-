package com.nexa.soundbox

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.URL
import kotlin.concurrent.thread

object AppUpdater {
    fun checkAndUpdate(context: Context, githubUser: String, repoName: String) {
        thread {
            try {
                val apiUrl = "https://api.github.com/repos/$githubUser/$repoName/releases/latest"
                val response = URL(apiUrl).readText()
                val json = JSONObject(response)
                val latestTag = json.getString("tag_name").removePrefix("v")
                val assets = json.getJSONArray("assets")
                if (assets.length() == 0) return@thread

                val apkUrl = assets.getJSONObject(0).getString("browser_download_url")
                val currentVersion = context.packageManager.getPackageInfo(context.packageName, 0).versionName

                if (latestTag != currentVersion) {
                    (context as? android.app.Activity)?.runOnUiThread {
                        AlertDialog.Builder(context)
                            .setTitle("नया अपडेट उपलब्ध है (v$latestTag)")
                            .setMessage("बिना डेटा डिलीट किए NEXA SoundBox को अपडेट करें।")
                            .setPositiveButton("अपडेट करें") { _, _ ->
                                downloadAndInstall(context, apkUrl)
                            }
                            .setNegativeButton("बाद में", null)
                            .show()
                    }
                }
            } catch (_: Exception) { }
        }
    }

    private fun downloadAndInstall(context: Context, apkUrl: String) {
        val fileName = "nexa-update.apk"
        val file = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fileName)
        if (file.exists()) file.delete()

        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle("NEXA SoundBox अपडेट डाउनलोड हो रहा है...")
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, fileName)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)

        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val downloadId = dm.enqueue(request)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                if (id == downloadId) {
                    ctx.unregisterReceiver(this)
                    val apkUri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.provider", file)
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(apkUri, "application/vnd.android.package-archive")
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
                    }
                    ctx.startActivity(installIntent)
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
        }
    }
}
