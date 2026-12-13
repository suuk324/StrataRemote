package com.strata.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PersistedSettings(
    val groupCode: String = "",
    val workerUrl: String = StrataProtocolConstants.DEFAULT_WORKER_URL,
    val assistWorkerUrl: String = StrataProtocolConstants.DEFAULT_WORKER_URL,
    val mqttUrl: String = "",
    val localDeviceId: String = "",
    val ed25519SeedB64: String = "",
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    val touchMode: TouchControlMode = TouchControlMode.TRACKPAD,
    val aspectMode: AspectScaleMode = AspectScaleMode.FIT,
    val autoMuteHost: Boolean = true,
    val pinchZoomEnabled: Boolean = true,
    val trueColor444: Boolean = false,
    val framePacingMode: FramePacingMode = FramePacingMode.ULTRA_LOW_LATENCY,
    val streamOrientationMode: StreamOrientationMode = StreamOrientationMode.AUTO_LANDSCAPE,
    val autoEnterPip: Boolean = true,
    val cmdMapsToWin: Boolean = true,
    val fnMapsToEsc: Boolean = true,
    val naturalScrolling: Boolean = true,
    val trackpadSensitivity: Float = 1.25f,
    val gameMouseSensitivity: Float = 1.1f,
    val customTurn: CustomTurnConfig = CustomTurnConfig(),
    val cloudflareTurn: CloudflareTurnConfig = CloudflareTurnConfig(),
    val autoCollapseRightRail: Boolean = true,
    val showStatsOverlay: Boolean = true,
    val showVirtualMouseSilhouette: Boolean = false,
    val showFloatingMouseButtons: Boolean = false,
    val cursorScale: Float = 1.65f,
    val autoSyncClipboard: Boolean = true,
    val stylusPressureEnabled: Boolean = true,
    val qualityPreset: QualityPreset = QualityPreset.HD,
    val virtualMouseTipX: Float = 0.42f,
    val virtualMouseTipY: Float = 0.56f,
    val floatingMouseNormX: Float = 0.16f,
    val floatingMouseNormY: Float = 0.72f,
    val deviceAliases: Map<String, String> = emptyMap(),
    val deviceCustomMacs: Map<String, String> = emptyMap(),
    val onboardingSeen: Boolean = false,
    val manualHistory: List<ManualHostPreset> = emptyList(),
)

data class ManualHostPreset(
    val id: String,
    val label: String,
    val host: String,
    val port: Int,
    val ed25519Hex: String = "",
)

class SecurePrefsStore(context: Context) {
    companion object {
        private const val PREFS_NAME = "strata_v5_prefs"
        private const val KEYSTORE_ALIAS = "StrataV5MasterKey"
        private const val KEY_SECRET_BLOB = "encrypted_secrets_v5"
        private const val KEY_PUBLIC_JSON = "public_settings_v5"
        private const val KEY_CACHED_APPS = "cached_host_apps_v5"
        private const val KEY_VIRTUAL_PROFILES_V2 = "virtual_profiles_v2"
        private const val KEY_VIRTUAL_PROFILES_SELECTION_V2 = "virtual_profiles_selection_v2"
        private const val LEGACY_VCTRL_PREFS_NAME = "strata_vctrl_v5"
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): PersistedSettings {
        val pubRaw = prefs.getString(KEY_PUBLIC_JSON, null)
        val pubObj = pubRaw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

        val secRaw = decryptSecretString(prefs.getString(KEY_SECRET_BLOB, null))
        val secObj = secRaw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

        var seed = secObj.optString("ed25519_seed_b64", "")
        var devId = pubObj.optString("local_device_id", "")
        var needsSave = false
        if (seed.isEmpty()) {
            val rawSeed = ByteArray(32)
            SecureRandom().nextBytes(rawSeed)
            seed = Base64.encodeToString(rawSeed, Base64.NO_WRAP)
            needsSave = true
        }
        if (devId.isEmpty()) {
            devId = "and-${UUID.randomUUID().toString().replace("-", "").take(12)}"
            needsSave = true
        }

        val turnObj = pubObj.optJSONObject("custom_turn")
        val turnUrls = mutableListOf<String>()
        turnObj?.optJSONArray("urls")?.let { arr ->
            for (i in 0 until arr.length()) {
                val u = arr.optString(i, "").trim()
                if (u.isNotEmpty()) turnUrls.add(u)
            }
        }
        val turn = CustomTurnConfig(
            enabled = turnObj?.optBoolean("enabled", false) ?: false,
            urls = turnUrls,
            username = turnObj?.optString("username", "").orEmpty(),
            credential = secObj.optString("turn_credential", ""),
            udpPort = (turnObj?.optInt("udp_port", 3478) ?: 3478).coerceIn(1, 65535),
            tcpPort = (turnObj?.optInt("tcp_port", 3478) ?: 3478).coerceIn(1, 65535),
            tlsPort = (turnObj?.optInt("tls_port", 443) ?: 443).coerceIn(1, 65535),
        )

        val cfTurnObj = pubObj.optJSONObject("cloudflare_turn")
        val cfTurn = CloudflareTurnConfig(
            enabled = cfTurnObj?.optBoolean("enabled", false) ?: false,
            host = cfTurnObj?.optString("host", "turn.cloudflare.com").orEmpty().ifBlank { "turn.cloudflare.com" },
            username = cfTurnObj?.optString("username", "").orEmpty(),
            credential = secObj.optString("cloudflare_turn_credential", ""),
        )

        val aliasMap = mutableMapOf<String, String>()
        pubObj.optJSONObject("device_aliases")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "").trim()
                if (k.isNotEmpty() && v.isNotEmpty()) aliasMap[k] = v
            }
        }
        val macMap = mutableMapOf<String, String>()
        pubObj.optJSONObject("device_custom_macs")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = MacAddressValidator.normalizeOrNull(obj.optString(k, ""))
                if (k.isNotEmpty() && v != null) macMap[k] = v
            }
        }

        val historyList = mutableListOf<ManualHostPreset>()
        pubObj.optJSONArray("manual_history")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val presetId = o.optString("id", "")
                val storedHex = o.optString("ed25519_hex", "")
                    .ifEmpty { secObj.optString("manual_ed_$presetId", "") }
                    .ifEmpty { secObj.optString("manual_tok_$presetId", "") }
                historyList.add(
                    ManualHostPreset(
                        id = presetId.ifEmpty { UUID.randomUUID().toString() },
                        label = o.optString("label", o.optString("host", "")),
                        host = o.optString("host", ""),
                        port = o.optInt("port", 55000),
                        ed25519Hex = storedHex,
                    ),
                )
            }
        }

        val rawWorkerUrl = pubObj.optString("worker_url", "")
        val cleanWorkerUrl = StrataProtocolConstants.sanitizeWorkerUrl(rawWorkerUrl)
        val rawAssistWorkerUrl = pubObj.optString("assist_worker_url", "")
        val cleanAssistWorkerUrl = StrataProtocolConstants.sanitizeWorkerUrl(rawAssistWorkerUrl)
        if (cleanWorkerUrl != rawWorkerUrl || cleanAssistWorkerUrl != rawAssistWorkerUrl) {
            needsSave = true
        }

        val result = PersistedSettings(
            groupCode = secObj.optString("group_code", ""),
            workerUrl = cleanWorkerUrl,
            assistWorkerUrl = cleanAssistWorkerUrl,
            mqttUrl = pubObj.optString("mqtt_url", ""),
            localDeviceId = devId,
            ed25519SeedB64 = seed,
            themePreference = ThemePreference.entries.firstOrNull {
                it.id == pubObj.optString("theme", "system")
            } ?: ThemePreference.SYSTEM,
            touchMode = TouchControlMode.entries.firstOrNull {
                it.id == pubObj.optString("touch_mode", "trackpad")
            } ?: TouchControlMode.TRACKPAD,
            aspectMode = AspectScaleMode.entries.firstOrNull {
                it.id == pubObj.optString("aspect_mode", "fit")
            } ?: AspectScaleMode.FIT,
            autoMuteHost = pubObj.optBoolean("auto_mute_host", true),
            pinchZoomEnabled = pubObj.optBoolean("pinch_zoom", true),
            trueColor444 = pubObj.optBoolean("true_color_444", false),
            framePacingMode = FramePacingMode.entries.firstOrNull {
                it.id == pubObj.optString("frame_pacing_mode", FramePacingMode.ULTRA_LOW_LATENCY.id)
            } ?: FramePacingMode.ULTRA_LOW_LATENCY,
            streamOrientationMode = StreamOrientationMode.entries.firstOrNull {
                it.id == pubObj.optString("stream_orientation_mode", StreamOrientationMode.AUTO_LANDSCAPE.id)
            } ?: StreamOrientationMode.AUTO_LANDSCAPE,
            autoEnterPip = pubObj.optBoolean("auto_enter_pip", true),
            cmdMapsToWin = pubObj.optBoolean("cmd_maps_to_win", true),
            fnMapsToEsc = pubObj.optBoolean("fn_maps_to_esc", true),
            naturalScrolling = pubObj.optBoolean("natural_scrolling", true),
            trackpadSensitivity = pubObj.optDouble("trackpad_sensitivity", 1.25).toFloat().coerceIn(0.3f, 4.0f),
            gameMouseSensitivity = pubObj.optDouble("game_mouse_sensitivity", 1.1).toFloat().coerceIn(0.3f, 4.0f),
            customTurn = turn,
            cloudflareTurn = cfTurn,
            autoCollapseRightRail = pubObj.optBoolean("auto_collapse_right_rail", true),
            showStatsOverlay = pubObj.optBoolean("show_stats_overlay", true),
            showVirtualMouseSilhouette = pubObj.optBoolean("show_virtual_mouse_silhouette", false),
            showFloatingMouseButtons = pubObj.optBoolean("show_floating_mouse_buttons", false),
            cursorScale = pubObj.optDouble("cursor_scale", 1.65).toFloat().coerceIn(0.8f, 2.4f),
            autoSyncClipboard = pubObj.optBoolean("auto_sync_clipboard", true),
            stylusPressureEnabled = pubObj.optBoolean("stylus_pressure_enabled", true),
            qualityPreset = QualityPreset.fromId(pubObj.optString("quality_preset", QualityPreset.HD.id)),
            virtualMouseTipX = pubObj.optDouble("virtual_mouse_tip_x", 0.42).toFloat().coerceIn(0.05f, 0.95f),
            virtualMouseTipY = pubObj.optDouble("virtual_mouse_tip_y", 0.56).toFloat().coerceIn(0.05f, 0.95f),
            floatingMouseNormX = pubObj.optDouble("floating_mouse_norm_x", 0.16).toFloat().coerceIn(0.05f, 0.95f),
            floatingMouseNormY = pubObj.optDouble("floating_mouse_norm_y", 0.72).toFloat().coerceIn(0.05f, 0.95f),
            deviceAliases = aliasMap,
            deviceCustomMacs = macMap,
            onboardingSeen = pubObj.optBoolean("onboarding_seen", false),
            manualHistory = historyList,
        )
        if (needsSave) save(result)
        return result
    }

    fun save(settings: PersistedSettings) {
        val secObj = JSONObject().apply {
            put("group_code", settings.groupCode)
            put("ed25519_seed_b64", settings.ed25519SeedB64)
            put("turn_credential", settings.customTurn.credential)
            put("cloudflare_turn_credential", settings.cloudflareTurn.credential)
            settings.manualHistory.forEach { preset ->
                if (preset.ed25519Hex.isNotEmpty()) {
                    put("manual_ed_${preset.id}", preset.ed25519Hex)
                }
            }
        }
        val pubObj = JSONObject().apply {
            put("worker_url", StrataProtocolConstants.sanitizeWorkerUrl(settings.workerUrl))
            put("assist_worker_url", StrataProtocolConstants.sanitizeWorkerUrl(settings.assistWorkerUrl))
            put("mqtt_url", settings.mqttUrl)
            put("local_device_id", settings.localDeviceId)
            put("theme", settings.themePreference.id)
            put("touch_mode", settings.touchMode.id)
            put("aspect_mode", settings.aspectMode.id)
            put("auto_mute_host", settings.autoMuteHost)
            put("pinch_zoom", settings.pinchZoomEnabled)
            put("true_color_444", settings.trueColor444)
            put("frame_pacing_mode", settings.framePacingMode.id)
            put("stream_orientation_mode", settings.streamOrientationMode.id)
            put("auto_enter_pip", settings.autoEnterPip)
            put("cmd_maps_to_win", settings.cmdMapsToWin)
            put("fn_maps_to_esc", settings.fnMapsToEsc)
            put("natural_scrolling", settings.naturalScrolling)
            put("trackpad_sensitivity", settings.trackpadSensitivity.toDouble())
            put("game_mouse_sensitivity", settings.gameMouseSensitivity.toDouble())
            put("auto_collapse_right_rail", settings.autoCollapseRightRail)
            put("show_stats_overlay", settings.showStatsOverlay)
            put("show_virtual_mouse_silhouette", settings.showVirtualMouseSilhouette)
            put("show_floating_mouse_buttons", settings.showFloatingMouseButtons)
            put("cursor_scale", settings.cursorScale.toDouble())
            put("auto_sync_clipboard", settings.autoSyncClipboard)
            put("stylus_pressure_enabled", settings.stylusPressureEnabled)
            put("quality_preset", settings.qualityPreset.id)
            put("virtual_mouse_tip_x", settings.virtualMouseTipX.toDouble())
            put("virtual_mouse_tip_y", settings.virtualMouseTipY.toDouble())
            put("floating_mouse_norm_x", settings.floatingMouseNormX.toDouble())
            put("floating_mouse_norm_y", settings.floatingMouseNormY.toDouble())
            put("onboarding_seen", settings.onboardingSeen)
            put(
                "custom_turn",
                JSONObject().apply {
                    put("enabled", settings.customTurn.enabled)
                    put("urls", JSONArray(settings.customTurn.urls))
                    put("username", settings.customTurn.username)
                    put("udp_port", settings.customTurn.udpPort)
                    put("tcp_port", settings.customTurn.tcpPort)
                    put("tls_port", settings.customTurn.tlsPort)
                },
            )
            put(
                "cloudflare_turn",
                JSONObject().apply {
                    put("enabled", settings.cloudflareTurn.enabled)
                    put("host", settings.cloudflareTurn.host)
                    put("username", settings.cloudflareTurn.username)
                },
            )
            put(
                "device_aliases",
                JSONObject().apply {
                    settings.deviceAliases.forEach { (k, v) -> if (k.isNotEmpty() && v.isNotBlank()) put(k, v.trim()) }
                },
            )
            put(
                "device_custom_macs",
                JSONObject().apply {
                    settings.deviceCustomMacs.forEach { (k, v) -> if (k.isNotEmpty() && v.isNotBlank()) put(k, v) }
                },
            )
            put(
                "manual_history",
                JSONArray().apply {
                    settings.manualHistory.take(8).forEach { m ->
                        put(
                            JSONObject().apply {
                                put("id", m.id)
                                put("label", m.label)
                                put("host", m.host)
                                put("port", m.port)
                            },
                        )
                    }
                },
            )
        }
        val encBlob = encryptSecretString(secObj.toString())
        prefs.edit()
            .putString(KEY_PUBLIC_JSON, pubObj.toString())
            .putString(KEY_SECRET_BLOB, encBlob)
            .apply()
    }

    fun resetIdentitySeed(settings: PersistedSettings): PersistedSettings {
        val rawSeed = ByteArray(32)
        SecureRandom().nextBytes(rawSeed)
        val updated = settings.copy(
            ed25519SeedB64 = Base64.encodeToString(rawSeed, Base64.NO_WRAP),
        )
        save(updated)
        return updated
    }

    fun loadAllCachedHostApps(): Map<String, List<HostAppItem>> {
        val raw = prefs.getString(KEY_CACHED_APPS, null) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, List<HostAppItem>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val devId = keys.next()
            val arr = obj.optJSONArray(devId) ?: continue
            val list = ArrayList<HostAppItem>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                list.add(
                    HostAppItem(
                        id = item.optString("id", "$i"),
                        name = item.optString("name", "应用"),
                        path = item.optString("path", ""),
                        iconPngB64 = item.optString("icon_png_b64", "").ifEmpty { null },
                    ),
                )
            }
            if (list.isNotEmpty()) out[devId] = list
        }
        return out
    }

    fun saveCachedHostApps(deviceId: String, apps: List<HostAppItem>) {
        if (deviceId.isBlank() || apps.isEmpty()) return
        val existingRaw = prefs.getString(KEY_CACHED_APPS, null)
        val root = existingRaw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val arr = JSONArray()
        apps.take(24).forEach { app ->
            arr.put(
                JSONObject().apply {
                    put("id", app.id)
                    put("name", app.name)
                    put("path", app.path)
                    if (!app.iconPngB64.isNullOrEmpty()) {
                        put("icon_png_b64", app.iconPngB64)
                    }
                },
            )
        }
        root.put(deviceId, arr)
        prefs.edit().putString(KEY_CACHED_APPS, root.toString()).apply()
    }

    fun loadVirtualProfilesV2Json(): String? {
        val v2 = prefs.getString(KEY_VIRTUAL_PROFILES_V2, null)
        if (!v2.isNullOrBlank()) return v2
        val legacyPrefs = appContext.getSharedPreferences(LEGACY_VCTRL_PREFS_NAME, Context.MODE_PRIVATE)
        return legacyPrefs.getString("active_profile_json", null)?.takeIf { it.isNotBlank() }
    }

    fun saveVirtualProfilesV2Json(json: String) {
        prefs.edit().putString(KEY_VIRTUAL_PROFILES_V2, json).apply()
    }

    fun loadVirtualProfileSelectedIndex(): Int =
        prefs.getInt(KEY_VIRTUAL_PROFILES_SELECTION_V2, 0).coerceAtLeast(0)

    fun saveVirtualProfileSelectedIndex(index: Int) {
        prefs.edit().putInt(KEY_VIRTUAL_PROFILES_SELECTION_V2, index.coerceAtLeast(0)).apply()
    }

    private fun getOrCreateKey(): SecretKey? {
        return runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            gen.generateKey()
        }.getOrNull()
    }

    private fun encryptSecretString(plain: String): String {
        val key = getOrCreateKey() ?: return "plain:$plain"
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ct, 0, combined, iv.size, ct.size)
            "gcm:" + Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrElse { "plain:$plain" }
    }

    private fun decryptSecretString(stored: String?): String? {
        if (stored.isNullOrEmpty()) return null
        if (stored.startsWith("plain:")) return stored.removePrefix("plain:")
        if (!stored.startsWith("gcm:")) return null
        val key = getOrCreateKey() ?: return null
        return runCatching {
            val raw = Base64.decode(stored.removePrefix("gcm:"), Base64.NO_WRAP)
            if (raw.size <= 12) return null
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }
}
