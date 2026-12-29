package com.monroeworld.dirduo.update

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.BuildConfig
import com.monroeworld.dirduo.MainActivity
import com.monroeworld.dirduo.R
import com.monroeworld.dirduo.jobs.active
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

enum class Stage { NONE, READY, DOWNLOADING, INSTALLING }

data class UpdateState(
    val version: Version? = null, val stage: Stage = Stage.NONE, val percent: Int = 0,
    val waved: Boolean = false, val checking: Boolean = false, val said: String? = null,
)

/**
 * Finds newer versions on DirDuo's GitHub releases page and hands them to Android's installer, which only takes an
 * APK signed with the same key as this one. Looks once a day while the app is in use, and installs only when asked.
 */
class UpdateManager(private val app: App) {
    private val prefs = app.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = _state
    private val current = Version.of(BuildConfig.VERSION_NAME)

    var checks: Boolean
        get() = prefs.getBoolean("checks", true)
        set(v) = prefs.edit().putBoolean("checks", v).apply()
    var betas: Boolean
        get() = prefs.getBoolean("betas", current?.beta == true)
        set(v) = prefs.edit().putBoolean("betas", v).apply()

    /** Called whenever the app comes to the front. */
    fun maybeCheck() {
        val since = System.currentTimeMillis() - prefs.getLong("last", 0)
        if (checks && (since < 0 || since > 24 * 3600_000L)) check(false)
    }

    fun check(asked: Boolean) {
        val s = _state.value
        val mine = current ?: return
        if (s.checking || s.stage == Stage.DOWNLOADING || s.stage == Stage.INSTALLING) return
        _state.value = s.copy(checking = true)
        scope.launch {
            try {
                val v = withContext(Dispatchers.IO) { newest(releases(), mine, betas) }
                prefs.edit().putLong("last", System.currentTimeMillis()).apply { if (asked) remove("waved") }.apply()
                _state.value = if (v == null) UpdateState(said = "You have the newest version.")
                else UpdateState(v, Stage.READY, waved = prefs.getString("waved", null) == v.text)
            } catch (e: IOException) {
                // A phone without internet doesn't need to hear about it every day.
                _state.update { it.copy(checking = false, said = if (asked) e.message else it.said) }
            }
        }
    }

    fun notNow() {
        val v = _state.value.version ?: return
        prefs.edit().putString("waved", v.text).apply()
        _state.update { it.copy(waved = true) }
    }

    fun install() {
        val v = _state.value.version ?: return
        if (_state.value.stage != Stage.READY) return
        if (app.jobs.jobs.value.any { it.active }) return trouble("Files are still being copied. Update when that's done.")
        _state.update { it.copy(stage = Stage.DOWNLOADING, percent = 0, said = null) }
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val f = File(app.cacheDir, "update.apk")
                    try {
                        download(v, f)
                        check(f)
                        _state.update { it.copy(stage = Stage.INSTALLING) }
                        hand(f)
                    } finally { f.delete() }
                }
            } catch (e: IOException) { trouble(e.message ?: "The update didn't work") }
        }
    }

    private fun trouble(why: String) = _state.update { it.copy(stage = if (it.version != null) Stage.READY else Stage.NONE, said = why, waved = false) }

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "DirDuo")
        val code = try { c.responseCode } catch (e: IOException) { throw IOException("Can't reach GitHub right now") }
        if (code == 200) return c
        c.disconnect()
        throw IOException(if (code == 403 || code == 429) "GitHub is taking a break from questions from this network. Try again in an hour." else "GitHub answered with error $code")
    }

    private fun releases(): List<Release> {
        val c = open(BuildConfig.UPDATE_FEED)
        val text = try { c.inputStream.use { it.readBytes() }.decodeToString() } catch (e: IOException) { throw IOException("Can't reach GitHub right now") } finally { c.disconnect() }
        try {
            val a = JSONArray(text)
            return (0 until a.length()).map(a::getJSONObject).map { r ->
                val files = r.getJSONArray("assets")
                Release(r.getString("tag_name"), r.optBoolean("draft"), r.optBoolean("prerelease"),
                    (0 until files.length()).map(files::getJSONObject).filter { it.optString("state") == "uploaded" }.map { it.getString("name") }.toSet())
            }
        } catch (e: JSONException) { throw IOException("GitHub's answer made no sense") }
    }

    private fun download(v: Version, to: File) {
        val c = open("${BuildConfig.UPDATE_FILES}v$v/${apkName(v)}")
        try {
            val all = c.contentLengthLong
            var n = 0L
            c.inputStream.use { i -> to.outputStream().use { o ->
                val b = ByteArray(128 * 1024)
                while (true) {
                    val k = i.read(b)
                    if (k < 0) break
                    o.write(b, 0, k); n += k
                    if (n > 300L shl 20) throw IOException("The download is far too big")
                    if (all > 0) (n * 100 / all).toInt().let { p -> if (p != _state.value.percent) _state.update { it.copy(percent = p) } }
                }
            } }
            if (all in 0 until n || n < all) throw IOException("The download broke off. Try again.")
        } finally { c.disconnect() }
    }

    /** Android checks this too. Doing it first means a wrong file gets a plain answer instead of an error code. */
    @Suppress("DEPRECATION") private fun check(f: File) {
        val pm = app.packageManager
        val flag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        fun signers(p: PackageInfo) = (if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures)?.toSet().orEmpty()
        val new = pm.getPackageArchiveInfo(f.path, flag) ?: throw IOException("The download is damaged. Try again.")
        val old = pm.getPackageInfo(app.packageName, flag)
        if (new.packageName != app.packageName || signers(new).isEmpty() || signers(new) != signers(old)) throw IOException("The download isn't signed by DirDuo's maker, so it was thrown away.")
    }

    private fun hand(f: File) {
        val installer = app.packageManager.packageInstaller
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } } // from tries that went nowhere
        val p = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        p.setAppPackageName(app.packageName)
        p.setSize(f.length())
        // From the second update on, Android 12 and later may skip its own question: the button here was the yes.
        if (Build.VERSION.SDK_INT >= 31) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = installer.createSession(p)
        installer.openSession(id).use { s ->
            s.openWrite("DirDuo", 0, f.length()).use { o -> f.inputStream().use { it.copyTo(o, 1 shl 16) }; s.fsync(o) }
            val back = PendingIntent.getBroadcast(app, id, Intent(app, UpdateReceiver::class.java).setAction(UpdateReceiver.RESULT),
                PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(back.intentSender)
        }
    }

    internal fun result(i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return trouble("Android didn't open its installer")
                runCatching { app.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { trouble("Android didn't open its installer. Keep DirDuo on screen and try again.") }
            }
            PackageInstaller.STATUS_SUCCESS -> {} // this process is about to be replaced
            PackageInstaller.STATUS_FAILURE_ABORTED -> trouble("Not updated. You can do it any time.")
            PackageInstaller.STATUS_FAILURE_STORAGE -> trouble("There isn't enough free space for the update")
            PackageInstaller.STATUS_FAILURE_BLOCKED -> trouble("This device doesn't allow DirDuo to install updates")
            else -> trouble("Android refused the update: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "no reason given"}")
        }
    }

    /** Coming back from Android's question without an answer leaves the button usable. */
    fun resumed() {
        if (_state.value.stage != Stage.INSTALLING) return
        scope.launch {
            delay(3000)
            val busy = runCatching { app.packageManager.packageInstaller.mySessions.any { it.isActive } }.getOrDefault(false)
            if (!busy && _state.value.stage == Stage.INSTALLING) _state.update { it.copy(stage = Stage.READY) }
        }
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            RESULT -> (c.applicationContext as App).updates.result(i)
            // An update closes the app. A tap brings it back.
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val nm = c.getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(NotificationChannel("updates", c.getString(R.string.channel_updates), NotificationManager.IMPORTANCE_DEFAULT))
                val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
                nm.notify(2, Notification.Builder(c, "updates").setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(c.getString(R.string.updated, BuildConfig.VERSION_NAME)).setContentText(c.getString(R.string.updated_tap)).setContentIntent(open).setAutoCancel(true).build())
            }
        }
    }
    companion object { const val RESULT = "com.monroeworld.dirduo.UPDATE_RESULT" }
}
