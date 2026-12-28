package com.ivy.wallet.update

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import com.ivy.wallet.BuildConfig
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verificador de atualizações via GitHub Releases do fork
 * (MarkMartinns/ivy-wallet). Sem dependências novas: usa
 * HttpURLConnection e org.json, ambos incluídos no Android.
 *
 * Ao abrir o app consulta a release mais recente; se a tag
 * (vAAAA.MM.DD ou vAAAA.MM.DD.N) for mais nova do que a versão
 * instalada, oferece descarregar o APK e abrir o instalador.
 * Qualquer erro (sem rede, sem releases, etc.) é ignorado em silêncio.
 */
object GitHubUpdater {

    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/MarkMartinns/ivy-wallet/releases/latest"
    private const val APK_MIME = "application/vnd.android.package-archive"

    private val checkedThisProcess = AtomicBoolean(false)

    fun check(activity: Activity) {
        if (!checkedThisProcess.compareAndSet(false, true)) return
        Thread {
            val update = runCatching { fetchLatestUpdate() }.getOrNull() ?: return@Thread
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    showUpdateDialog(activity, update)
                }
            }
        }.start()
    }

    private data class Update(val version: String, val apkUrl: String)

    private fun fetchLatestUpdate(): Update? {
        val connection = (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "IvyWallet-Updater")
        }
        if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
        val body = connection.inputStream.bufferedReader().use { it.readText() }
        val release = JSONObject(body)
        if (release.optBoolean("draft") || release.optBoolean("prerelease")) return null

        val tag = release.optString("tag_name").removePrefix("v").trim()
        if (tag.isEmpty() || !isNewer(tag, BuildConfig.VERSION_NAME)) return null

        val assets = release.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (name.endsWith(".apk", ignoreCase = true) && url.isNotEmpty()) {
                return Update(version = tag, apkUrl = url)
            }
        }
        return null
    }

    /** Compara versões numéricas separadas por pontos, ex.: "2026.12.28.1" > "2026.12.28". */
    internal fun isNewer(remote: String, installed: String): Boolean {
        fun parts(version: String): List<Int> =
            version.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

        val remoteParts = parts(remote)
        val installedParts = parts(installed)
        val size = maxOf(remoteParts.size, installedParts.size)
        for (i in 0 until size) {
            val r = remoteParts.getOrElse(i) { 0 }
            val l = installedParts.getOrElse(i) { 0 }
            if (r != l) return r > l
        }
        return false
    }

    private fun showUpdateDialog(activity: Activity, update: Update) {
        AlertDialog.Builder(activity)
            .setTitle("Atualização disponível")
            .setMessage(
                "Há uma nova versão do Ivy Wallet (${update.version}). " +
                    "Queres descarregar e instalar agora?"
            )
            .setPositiveButton("Atualizar") { _, _ -> downloadAndInstall(activity, update) }
            .setNegativeButton("Agora não", null)
            .show()
    }

    private fun downloadAndInstall(activity: Activity, update: Update) {
        Toast.makeText(activity, "A descarregar a atualização…", Toast.LENGTH_SHORT).show()
        Thread {
            val apkFile = runCatching { downloadApk(activity, update) }.getOrNull()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (apkFile == null) {
                    Toast.makeText(
                        activity,
                        "Não foi possível descarregar a atualização.",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    launchInstaller(activity, apkFile)
                }
            }
        }.start()
    }

    private fun downloadApk(activity: Activity, update: Update): File {
        val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(dir, "ivy-wallet-${update.version}.apk")
        val connection = (URL(update.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "IvyWallet-Updater")
        }
        check(connection.responseCode == HttpURLConnection.HTTP_OK) {
            "HTTP ${connection.responseCode}"
        }
        connection.inputStream.use { input ->
            apkFile.outputStream().use { output -> input.copyTo(output) }
        }
        check(apkFile.length() > 0) { "APK vazio" }
        return apkFile
    }

    private fun launchInstaller(activity: Activity, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                activity,
                "Permite a instalação de apps desta fonte e tenta outra vez.",
                Toast.LENGTH_LONG
            ).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            runCatching { activity.startActivity(settingsIntent) }
            return
        }
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { activity.startActivity(installIntent) }
            .onFailure {
                Toast.makeText(
                    activity,
                    "Não foi possível abrir o instalador.",
                    Toast.LENGTH_LONG
                ).show()
            }
    }
}
