package dev.sparkynox.sparkytube.net

import android.app.Activity
import android.content.Context
import android.util.Base64
import dev.sparkynox.sparkytube.auth.Session
import dev.sparkynox.sparkytube.fx.LunoFx
import dev.sparkynox.sparkytube.fx.LunoVideoFx
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.ui.Emote
import dev.sparkynox.sparkytube.ui.showMessagePopup
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

// admin switches: turn a feature off, or ban an install or account, without shipping a new app.
// the config file is signed with ed25519 (private key stays with the admin) and checked in C++,
// so nobody can fake it by editing the file on GitHub's CDN, a proxy or the saved copy on the phone.
// public key: app/src/main/cpp/rc_pubkey.h. while that is all zeros this whole thing stays off
object RemoteConfig {

    private const val URL = "https://raw.githubusercontent.com/sparkynox/SparkyTube/main/remote_config.json"
    private const val PREFS = "remote_config"
    private const val STALE_MS = 60 * 60 * 1000L

    private val libOk = try {
        System.loadLibrary("sparkynet")
        true
    } catch (_: Throwable) {
        false
    }

    private external fun nativeVerify(msg: ByteArray, sig: ByteArray): Boolean
    private external fun nativeConfigured(): Boolean

    private class Feature(val enabled: Boolean, val message: String)

    @Volatile private var features: Map<String, Feature> = emptyMap()
    @Volatile private var banned = false
    @Volatile private var banText = ""
    @Volatile private var banShown = false
    @Volatile private var inited = false
    @Volatile var signedOverridesActive = false
        private set

    lateinit var installId: String
        private set

    private val client by lazy {
        SharedHttp.builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    fun isConfigured(): Boolean = libOk && nativeConfigured()

    fun init(c: Context) {
        if (inited) return
        inited = true
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        installId = prefs.getString("install_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("install_id", it).apply()
        }
        LogRecorder.i("RemoteConfig", "install id $installId, signing key ${if (isConfigured()) "set" else "not set (off)"}")
        // the saved copy is checked again every time, so editing it on the phone does nothing
        prefs.getString("raw", null)?.let { apply(c, it, store = false) }
    }

    fun refreshIfStale(c: Context) {
        if (!isConfigured()) return
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("fetched", 0) < STALE_MS) return
        Thread {
            try {
                client.newCall(Request.Builder().url(URL).header("Cache-Control", "no-cache").build()).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    val raw = r.body?.string().orEmpty()
                    if (raw.length < 600_000 && apply(c, raw, store = true)) {
                        prefs.edit().putLong("fetched", System.currentTimeMillis()).apply()
                    }
                }
            } catch (e: Exception) {
                LogRecorder.i("RemoteConfig", "couldn't fetch: ${e.javaClass.simpleName}")
            }
        }.start()
    }

    // true when the config was valid and is now in use
    private fun apply(c: Context, raw: String, store: Boolean): Boolean {
        try {
            if (!isConfigured()) return false
            val outer = JSONObject(raw)
            val payload = outer.getString("payload")
            val sig = Base64.decode(outer.getString("sig"), Base64.NO_WRAP)
            if (!nativeVerify(payload.toByteArray(Charsets.UTF_8), sig)) {
                LogRecorder.w("RemoteConfig", "signature check failed, config ignored")
                return false
            }
            val p = JSONObject(payload)
            val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val seq = p.optLong("seq", 0)
            val exp = p.optLong("exp", 0)
            if (exp > 0 && System.currentTimeMillis() / 1000 > exp) return false      // expired
            if (store && seq < prefs.getLong("seq", 0)) return false                   // an older copy replayed

            val f = HashMap<String, Feature>()
            p.optJSONObject("features")?.let { fo ->
                for (k in fo.keys()) {
                    val e = fo.optJSONObject(k) ?: continue
                    f[k] = Feature(e.optBoolean("enabled", true), e.optString("message", ""))
                }
            }
            val b = p.optJSONObject("banned")
            var isBanned = false
            var text = ""
            if (b != null) {
                text = b.optString("message", "")
                val ids = b.optJSONArray("install_ids")
                for (i in 0 until (ids?.length() ?: 0)) if (ids!!.getString(i).equals(installId, true)) isBanned = true
                val handle = runCatching { Session.accountHandle.trim().removePrefix("@").lowercase() }.getOrDefault("")
                val hs = b.optJSONArray("handles")
                if (handle.isNotEmpty()) for (i in 0 until (hs?.length() ?: 0)) {
                    if (hs!!.getString(i).trim().removePrefix("@").lowercase() == handle) isBanned = true
                }
            }
            features = f
            banned = isBanned
            banText = text
            p.optJSONObject("lazyluno")?.let { applyLazyLunoConfig(c, it) }
            p.optJSONObject("lazyaria")?.let { applyLazyAriaConfig(it) }
                ?: dev.sparkynox.sparkytube.extractor.LazyAria.clearRemoteServers()
            if (store) prefs.edit().putString("raw", raw).putLong("seq", seq).apply()
            LogRecorder.i("RemoteConfig", "config #$seq in use, ${f.size} feature rules, banned=$isBanned")
            // things that are already running pick the change up now
            LunoFx.reapply()
            LunoVideoFx.reapply()
            return true
        } catch (e: Exception) {
            LogRecorder.w("RemoteConfig", "bad config", e)
            return false
        }
    }

    private fun applyLazyLunoConfig(c: Context, cfg: JSONObject) {
        try {
            val order = ArrayList<String>()
            cfg.optJSONArray("clientOrder")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { order += it }
                }
            }
            val disabled = HashSet<String>()
            cfg.optJSONArray("disabledClients")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { disabled += it }
                }
            }
            dev.sparkynox.sparkytube.extractor.LazyLunoResolver.setRemoteRouting(order, disabled)

            val overrides = cfg.optJSONObject("overrides")
            if (overrides != null && overrides.length() > 0) {
                signedOverridesActive = true
                dev.sparkynox.sparkytube.extractor.LazyLunoConfig.updateOverrides(overrides.toString())
                val uaMap = HashMap<String, String>()
                for (k in overrides.keys()) {
                    val ua = overrides.optJSONObject(k)?.optString("userAgent")?.trim().orEmpty()
                    if (ua.isNotEmpty()) {
                        uaMap[k.uppercase()] = ua
                        when (k.uppercase()) {
                            "ANDROID_APP" -> uaMap["ANDROID"] = ua
                            "TV_EMBEDDED" -> uaMap["TVHTML5_SIMPLY_EMBEDDED_PLAYER"] = ua
                        }
                    }
                }
                setClientUaOverrides(uaMap)
            } else {
                signedOverridesActive = false
                dev.sparkynox.sparkytube.extractor.LazyLunoConfig.updateOverrides("")
                setClientUaOverrides(emptyMap())
            }

            val libUrl = cfg.optString("ejsLibUrl").trim()
            val libSha = cfg.optString("ejsLibSha256").trim().lowercase()
            val coreUrl = cfg.optString("ejsCoreUrl").trim()
            val coreSha = cfg.optString("ejsCoreSha256").trim().lowercase()
            if (libUrl.startsWith("https://") && coreUrl.startsWith("https://") &&
                libSha.length == 64 && coreSha.length == 64
            ) {
                fetchVerifiedEjs(c.applicationContext, libUrl, libSha, coreUrl, coreSha)
            }
            LogRecorder.i("RemoteConfig", "LazyLuno routing applied (order=${order.size}, disabled=${disabled.size}, overrides=${overrides?.length() ?: 0})")
        } catch (e: Exception) {
            LogRecorder.w("RemoteConfig", "bad lazyluno config", e)
        }
    }

    private fun applyLazyAriaConfig(cfg: JSONObject) {
        try {
            val arr = cfg.optJSONArray("servers")
            if (arr == null) {
                dev.sparkynox.sparkytube.extractor.LazyAria.clearRemoteServers()
                return
            }
            val defaultKey = cfg.optString("defaultKey", "").trim()
            val parsed = ArrayList<dev.sparkynox.sparkytube.extractor.LazyAria.BackupServer>()
            val usedIds = HashSet<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                val rawUrl: String
                val rawKey: String
                val rawId: String
                val rawLabel: String
                if (obj != null) {
                    rawUrl = obj.optString("url", "").trim().trimEnd('/')
                    rawKey = if (obj.has("key") && !obj.isNull("key")) obj.optString("key", "") else defaultKey
                    rawId = obj.optString("id", "").trim()
                    rawLabel = obj.optString("label", "").trim()
                } else {
                    rawUrl = arr.optString(i, "").trim().trimEnd('/')
                    rawKey = defaultKey
                    rawId = ""
                    rawLabel = ""
                }
                if (!rawUrl.startsWith("https://") && !rawUrl.startsWith("http://")) continue
                val baseId = rawId.ifEmpty { (parsed.size + 1).toString() }
                var id = baseId
                var suffix = 2
                while (!usedIds.add(id)) {
                    id = "${baseId}_$suffix"
                    suffix++
                }
                val label = rawLabel.ifEmpty { "Server $id" }
                parsed += dev.sparkynox.sparkytube.extractor.LazyAria.BackupServer(
                    id = id,
                    label = label,
                    baseUrl = rawUrl,
                    key = rawKey,
                )
            }
            dev.sparkynox.sparkytube.extractor.LazyAria.setRemoteServers(parsed)
            LogRecorder.i("RemoteConfig", "LazyAria servers updated (count=${parsed.size}, fallback=${parsed.isEmpty()})")
        } catch (e: Exception) {
            LogRecorder.w("RemoteConfig", "bad lazyaria config", e)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val dig = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(dig.size * 2)
        for (b in dig) sb.append("%02x".format(b))
        return sb.toString()
    }

    private fun fetchVerifiedEjs(ctx: Context, libUrl: String, libSha: String, coreUrl: String, coreSha: String) {
        val dir = java.io.File(ctx.filesDir, "lazyluno_ejs").apply { mkdirs() }
        val libFile = java.io.File(dir, "ejs_lib.js")
        val coreFile = java.io.File(dir, "ejs_core.js")
        if (libFile.exists() && coreFile.exists() &&
            runCatching { sha256Hex(libFile.readBytes()) == libSha && sha256Hex(coreFile.readBytes()) == coreSha }.getOrDefault(false)
        ) {
            dev.sparkynox.sparkytube.extractor.LazyLunoConfig.updateEjs(libFile.absolutePath, coreFile.absolutePath)
            return
        }
        Thread {
            try {
                fun fetch(url: String, expectSha: String): ByteArray? {
                    client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                        if (!r.isSuccessful) return null
                        val data = r.body?.bytes() ?: return null
                        if (data.size !in 101..1_500_000) return null
                        return if (sha256Hex(data) == expectSha) data else null
                    }
                }
                val libBytes = fetch(libUrl, libSha) ?: return@Thread
                val coreBytes = fetch(coreUrl, coreSha) ?: return@Thread
                val libTmp = java.io.File(dir, "ejs_lib.js.tmp")
                val coreTmp = java.io.File(dir, "ejs_core.js.tmp")
                libTmp.writeBytes(libBytes)
                coreTmp.writeBytes(coreBytes)
                if (libTmp.renameTo(libFile) && coreTmp.renameTo(coreFile)) {
                    dev.sparkynox.sparkytube.extractor.LazyLunoConfig.updateEjs(libFile.absolutePath, coreFile.absolutePath)
                    LogRecorder.i("RemoteConfig", "verified EJS solver override installed")
                }
            } catch (e: Exception) {
                LogRecorder.w("RemoteConfig", "EJS override fetch failed: ${e.javaClass.simpleName}")
            }
        }.start()
    }

    fun isEnabled(feature: String): Boolean = !banned && (features[feature]?.enabled ?: true)

    fun isBanned(): Boolean = banned

    private fun disabledMessage(feature: String): String =
        features[feature]?.message?.takeIf { it.isNotBlank() } ?: "This feature has been disabled by the admin."

    // true = go ahead. false = a popup is shown, onBlocked runs when it's closed
    fun gate(activity: Activity, feature: String, onBlocked: () -> Unit = {}): Boolean {
        if (isEnabled(feature)) return true
        val msg = if (banned) banMessage() else disabledMessage(feature)
        showMessagePopup(
            activity, Emote.FEATURE_DISABLED, if (banned) "Banned by admin" else "Feature disabled", msg,
            confirmText = "OK", onConfirm = onBlocked, cancelable = false,
        )
        return false
    }

    private fun banMessage(): String =
        (banText.ifBlank { "You have been banned by the admin." }) + "\n\nInstall ID: $installId"

    // shown once per app run, the app closes when it's confirmed
    fun checkBan(activity: Activity) {
        if (!banned || banShown) return
        banShown = true
        showMessagePopup(
            activity, Emote.FEATURE_DISABLED, "Banned by admin", banMessage(),
            confirmText = "Close app", onConfirm = { activity.finishAffinity() }, cancelable = false,
        )
    }
}
