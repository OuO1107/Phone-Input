package app.phoneinput.android

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaRecorder
import app.phoneinput.audio.NoiseSuppression
import app.phoneinput.audio.SpeechThreshold
import app.phoneinput.protocol.HostOs
import app.phoneinput.protocol.PhoneInputProtocol
import app.phoneinput.protocol.ScreenWire
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class MicSource(val key: String, val label: String, val description: String, val androidSource: Int) {
    Default("mic", "Default mic", "The phone's main microphone", MediaRecorder.AudioSource.MIC),
    Voice("voice", "Voice", "Tuned for calls, with the phone's own processing", MediaRecorder.AudioSource.VOICE_COMMUNICATION),
    Camcorder("camcorder", "Camcorder mic", "Pointed the same way as the main camera", MediaRecorder.AudioSource.CAMCORDER),
    Unprocessed("raw", "Unprocessed", "Raw signal, no phone processing", MediaRecorder.AudioSource.UNPROCESSED);

    companion object {
        fun of(key: String?): MicSource = entries.firstOrNull { it.key == key } ?: Default
    }
}

/** How the phone reaches a computer. */
enum class Transport(val label: String) {
    WiFi("Wi-Fi"),

    /** TCP to 127.0.0.1 through `adb reverse` over the cable. */
    Usb("USB"),

    /** RFCOMM to a paired computer; [Host.address] is its Bluetooth MAC address. */
    Bluetooth("Bluetooth"),
}

/** A computer the phone can stream to. [customName] is true once the user renamed it. */
data class Host(
    val name: String,
    val address: String,
    val port: Int,
    val os: HostOs,
    val customName: Boolean = false,
    val transport: Transport = Transport.WiFi,
    val officeRelay: Boolean = false,
) {
    val usb: Boolean get() = transport == Transport.Usb
    internal val screenPort: Int get() = if (officeRelay) PhoneInputProtocol.OFFICE_SCREEN_PORT else ScreenWire.SCREEN_PORT
    internal val directOffice: Boolean get() = transport == Transport.WiFi &&
        address == "100.81.177.63" && port == PhoneInputProtocol.AUDIO_PORT
    internal val remoteOffice: Boolean get() = officeRelay || directOffice
    internal val homeRelayHost: Boolean get() = transport == Transport.WiFi && port == PhoneInputProtocol.AUDIO_PORT &&
        (name.equals("16super", true) || customName && address == "192.168.1.240")

    val key: String get() = when (transport) {
        Transport.WiFi -> "$address:$port"
        Transport.Usb -> "usb"
        Transport.Bluetooth -> "bt:$address"
    }

    companion object {
        val Usb = Host("USB cable", "127.0.0.1", PhoneInputProtocol.USB_PORT, HostOs.Unknown, transport = Transport.Usb)

        fun bluetooth(name: String, address: String) = Host(name, address, 0, HostOs.Unknown, transport = Transport.Bluetooth)
    }
}

internal data class FloatingControlPosition(val x: Float, val y: Float)

/** User preferences, persisted in SharedPreferences and observable as StateFlows. */
class AppSettings private constructor(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("phoneinput", Context.MODE_PRIVATE)
    internal val quickActions = QuickActionStore(prefs)

    inner class BoolPref(private val key: String, default: Boolean) {
        private val flow = MutableStateFlow(prefs.getBoolean(key, default))
        val state: StateFlow<Boolean> = flow.asStateFlow()
        val value: Boolean get() = flow.value

        fun set(v: Boolean) {
            flow.value = v
            prefs.edit().putBoolean(key, v).apply()
        }
    }

    inner class FloatPref(private val key: String, default: Float, val range: ClosedFloatingPointRange<Float>) {
        private val flow = MutableStateFlow(prefs.getFloat(key, default).coerceIn(range))
        val state: StateFlow<Float> = flow.asStateFlow()
        val value: Float get() = flow.value

        fun set(v: Float) {
            flow.value = v.coerceIn(range)
            prefs.edit().putFloat(key, flow.value).apply()
        }
    }

    private val _micSource = MutableStateFlow(MicSource.of(prefs.getString(KEY_MIC, null)))
    val micSource: StateFlow<MicSource> = _micSource.asStateFlow()

    private val _noiseSuppression = MutableStateFlow(NoiseSuppression.of(prefs.getString(KEY_NS, null)))
    val noiseSuppression: StateFlow<NoiseSuppression> = _noiseSuppression.asStateFlow()

    val echoCancellation = BoolPref("echoCancellation", false)
    val autoGain = BoolPref("autoGain", false)
    val autoReconnect = BoolPref("autoReconnect", true)

    /** Send Opus instead of raw PCM when the computer supports it. */
    val compression = BoolPref("compression", true)
    val keepScreenOn = BoolPref("keepScreenOn", false)
    val floatingMic = BoolPref("floatingMic", false)
    val floatingRight = BoolPref("floatingRight", true)
    // -1 表示贴边，沿用旧版保存的左右侧。自由停放时保存球心横向比例。
    val floatingX = FloatPref("floatingX", -1f, -1f..1f)
    val floatingHeight = FloatPref("floatingHeight", 0.35f, 0f..1f)

    /** Mic and speaker as they were when the last session ended ("Restore what was on"). */
    val micOn = BoolPref("micOn", true)
    val speakerOn = BoolPref("speakerOn", false)
    val restoreState = BoolPref("restoreState", true)

    /** Touchpad: pointer gain (× per dp, before acceleration) and scroll gain. */
    val pointerSpeed = FloatPref("pointerSpeed", 1.4f, 0.4f..3f)
    val scrollSpeed = FloatPref("scrollSpeed", 1f, 0.3f..3f)

    /** Content follows the fingers, like scrolling on the phone itself. */
    val naturalScroll = BoolPref("naturalScroll", true)
    val tapToClick = BoolPref("tapToClick", true)
    val clickHaptics = BoolPref("clickHaptics", true)

    /** A soft click for each notch of the scroll wheel. */
    val wheelSound = BoolPref("wheelSound", true)
    val airSensitivity = FloatPref("airSensitivity", 6f, 1f..10f)

    /** Keyboard: true sends each key as typed; false sends the line on Enter. */
    val liveTyping = BoolPref("liveTyping", true)
    val suixinKeyboard = BoolPref("suixinKeyboard", false)
    val suixinShowStats = BoolPref("suixinShowStats", true)
    val suixinOverlayOpacity = FloatPref("suixinOverlayOpacity", 0.58f, 0.2f..1f)
    val suixinControlSize = FloatPref("suixinControlSize", 42f, 36f..52f)
    val previewFps = FloatPref("previewFps", 60f, 1f..120f)
    val previewMbps = FloatPref("previewMbps", prefs.getFloat("previewQuality", 40f), 1f..100f)
    var previewResolution: String
        get() = prefs.getString("previewResolution", null) ?: "host"
        set(value) { prefs.edit().putString("previewResolution", value).apply() }
    var previewMode: Int
        get() = prefs.getInt("previewMode", 0)
        set(value) { prefs.edit().putInt("previewMode", value).apply() }

    /** 局域网文件互传（LocalSend v2）设置：自动接收、本机显示名、自定义保存目录。 */
    val localSendAutoAccept = BoolPref("localSendAutoAccept", false)
    var localSendAlias: String?
        get() = prefs.getString("localSendAlias", null)
        set(value) { prefs.edit().putString("localSendAlias", value).apply() }
    var localSendSaveUri: String?
        get() = prefs.getString("localSendSaveUri", null)
        set(value) { prefs.edit().putString("localSendSaveUri", value).apply() }
    var localSendSaveLabel: String?
        get() = prefs.getString("localSendSaveLabel", null)
        set(value) { prefs.edit().putString("localSendSaveLabel", value).apply() }

    // 槽位按地址绑定，不随最近连接顺序变化，也不改原来的设备名。
    fun computerKey(slot: Int): String? = prefs.getString("suixinComputer$slot", null)
    fun bindComputer(slot: Int, host: Host) {
        prefs.edit().putString("suixinComputer$slot", host.key).apply()
    }
    internal fun floatingControlPosition(id: String, x: Float, y: Float) = FloatingControlPosition(
        prefs.getFloat("suixinDock_${id}_x", x).coerceIn(0f, 1f),
        prefs.getFloat("suixinDock_${id}_y", y).coerceIn(0f, 1f),
    )

    internal fun saveFloatingControlPosition(id: String, position: FloatingControlPosition) {
        prefs.edit()
            .putFloat("suixinDock_${id}_x", position.x.coerceIn(0f, 1f))
            .putFloat("suixinDock_${id}_y", position.y.coerceIn(0f, 1f))
            .apply()
    }
    val keyHaptics = BoolPref("keyHaptics", true)

    /** Vibrate for mute, switches, mode changes, slider ends and connect / disconnect. */
    val uiHaptics = BoolPref("uiHaptics", true)

    /** While muted, remind the user when the mic hears them talking. Off until they turn it on. */
    val mutedTalkAlert = BoolPref("mutedTalkAlert", false)

    /** Level (dBFS, after noise suppression) that counts as talking; set by measuring the room. */
    val speechThresholdDb = FloatPref("speechThresholdDb", SpeechThreshold.DEFAULT_DB, SpeechThreshold.MIN_DB..SpeechThreshold.MAX_DB)

    /** Screen sharing: use Basic mode even when USB / Wireless debugging is on. */
    val preferBasicScreen = BoolPref("preferBasicScreen", false)

    /** The gestures card of the computer's screen was shown once. */
    val pcGuideSeen = BoolPref("pcGuideSeen", false)

    /** Computers (by name) allowed to show this phone's screen without asking each time. */
    fun screenTrusted(computer: String): Boolean = computer in (prefs.getStringSet(KEY_SCREEN_TRUSTED, null) ?: emptySet())

    fun setScreenTrusted(computer: String, trusted: Boolean) {
        val set = (prefs.getStringSet(KEY_SCREEN_TRUSTED, null) ?: emptySet()).toMutableSet()
        if (trusted) set += computer else set -= computer
        prefs.edit().putStringSet(KEY_SCREEN_TRUSTED, set).apply()
    }

    /** Unmute on its own [autoUnmuteSeconds] after the user mutes. Off until they turn it on. */
    val autoUnmute = BoolPref("autoUnmute", false)
    val autoUnmuteSeconds = FloatPref("autoUnmuteSeconds", 30f, 5f..3600f)

    /** Mute on its own once the room has been quiet (below [speechThresholdDb]) for [autoMuteSeconds]. Off until turned on. */
    val autoMute = BoolPref("autoMute", false)
    val autoMuteSeconds = FloatPref("autoMuteSeconds", 30f, 5f..3600f)

    /** Identifies this install to computers that remember "allowed to control" (not tied to the device). */
    val clientId: String = prefs.getString("clientId", null) ?: java.util.UUID.randomUUID().toString().also {
        prefs.edit().putString("clientId", it).apply()
    }

    /** The first-run welcome was seen. People updating from an older version already know the app. */
    val onboarded = BoolPref("onboarded", prefs.contains(KEY_HOSTS) || prefs.contains("lastHostAddress"))

    /** Check for new releases when the app opens and download them on Wi-Fi. */
    val autoUpdate = BoolPref("autoUpdate", true)

    private val _savedHosts = MutableStateFlow(readSavedHosts())

    /** Computers the user connected to before, most recently used first. Editable and removable. */
    val savedHosts: StateFlow<List<Host>> = _savedHosts.asStateFlow()
    private var networkLastHosts: Map<String, String> = readNetworkLastHosts()

    fun setMicSource(source: MicSource) {
        _micSource.value = source
        prefs.edit().putString(KEY_MIC, source.key).apply()
    }

    fun setNoiseSuppression(level: NoiseSuppression) {
        _noiseSuppression.value = level
        prefs.edit().putString(KEY_NS, level.key).apply()
    }

    internal val lastConnectedHost: Host?
        get() = lastSuccessfulHost(prefs.getString(KEY_CONNECTED, null), prefs.getString(KEY_BT_NAME, null), _savedHosts.value)

    /** 当前网络上次成功连接的电脑 key；没有记录时返回 null。 */
    internal fun preferredHostForNetwork(networkKey: String?): String? = networkKey?.let { networkLastHosts[it] }

    /** 首次收到电脑的肯定回应时才记录。USB 和蓝牙不混入 Wi-Fi 列表。 */
    internal fun rememberConnectedHost(host: Host, networkKey: String? = null) {
        if (!onboarded.value) onboarded.set(true)
        val editor = prefs.edit().putString(KEY_CONNECTED, host.key)
            .putString(KEY_BT_NAME, host.name.takeIf { host.transport == Transport.Bluetooth })
        if (host.transport != Transport.WiFi) {
            editor.apply()
            return
        }
        val existing = _savedHosts.value.firstOrNull { it.key == host.key }
        val saved = if (existing != null && existing.customName) host.copy(name = existing.name, customName = true) else host
        writeSavedHosts(listOf(saved) + _savedHosts.value.filter { it.key != host.key }, editor)
        if (networkKey != null) rememberNetworkHost(networkKey, host.key)
    }

    /** Replaces [old] with [updated] (rename and/or new address), keeping its position. */
    fun updateHost(old: Host, updated: Host) {
        val list = _savedHosts.value.filter { it.key == old.key || it.key != updated.key }
        val replacement = if (old.key == updated.key) updated.copy(officeRelay = old.officeRelay) else updated
        writeSavedHosts(list.map { if (it.key == old.key) replacement else it })
        if (old.key != replacement.key) updateNetworkHosts { if (it == old.key) replacement.key else it }
    }

    fun removeHost(host: Host) {
        writeSavedHosts(_savedHosts.value.filter { it.key != host.key })
        updateNetworkHosts { if (it == host.key) null else it }
    }

    private fun rememberNetworkHost(networkKey: String, hostKey: String) {
        val updated = networkLastHosts.toMutableMap()
        updated[networkKey] = hostKey
        networkLastHosts = updated
        prefs.edit().putString(KEY_NETWORK_HOSTS, JSONObject(updated).toString()).apply()
    }

    private fun updateNetworkHosts(transform: (String) -> String?) {
        val updated = buildMap {
            for ((network, host) in networkLastHosts) {
                val replacement = transform(host)
                if (replacement != null) put(network, replacement)
            }
        }
        if (updated == networkLastHosts) return
        networkLastHosts = updated
        prefs.edit().putString(KEY_NETWORK_HOSTS, JSONObject(updated).toString()).apply()
    }

    private fun writeSavedHosts(list: List<Host>, success: SharedPreferences.Editor? = null) {
        val trimmed = list.take(MAX_SAVED)
        val editor = success ?: prefs.edit().apply {
            val last = lastConnectedHost
            if (last?.transport == Transport.WiFi && trimmed.none { it.key == last.key }) remove(KEY_CONNECTED)
        }
        _savedHosts.value = trimmed
        val json = JSONArray()
        trimmed.forEach {
            json.put(
                JSONObject()
                    .put("name", it.name)
                    .put("custom", it.customName)
                    .put("address", it.address)
                    .put("port", it.port)
                    .put("officeRelay", it.officeRelay)
                    .put("os", it.os.code),
            )
        }
        editor.putString(KEY_HOSTS, json.toString()).apply()
    }

    private fun readSavedHosts(): List<Host> {
        val raw = prefs.getString(KEY_HOSTS, null)
        if (raw != null) {
            return runCatching {
                val json = JSONArray(raw)
                List(json.length()) { i ->
                    val o = json.getJSONObject(i)
                    Host(
                        name = o.getString("name"),
                        address = o.getString("address"),
                        port = o.optInt("port", PhoneInputProtocol.AUDIO_PORT),
                        os = HostOs.of(o.optInt("os", 0)),
                        customName = o.optBoolean("custom", false),
                        officeRelay = o.optBoolean("officeRelay", false),
                    )
                }
            }.getOrDefault(emptyList())
        }
        // Migrate the single "last host" stored by v0.1.
        val address = prefs.getString("lastHostAddress", null) ?: return emptyList()
        return listOf(
            Host(
                name = prefs.getString("lastHostName", null) ?: address,
                address = address,
                port = prefs.getInt("lastHostPort", PhoneInputProtocol.AUDIO_PORT),
                os = HostOs.of(prefs.getInt("lastHostOs", 0)),
            ),
        )
    }

    private fun readNetworkLastHosts(): Map<String, String> {
        val raw = prefs.getString(KEY_NETWORK_HOSTS, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.optString(key)
                    if (value.isNotBlank()) put(key, value)
                }
            }
        }.getOrDefault(emptyMap())
    }

    companion object {
        private const val KEY_SCREEN_TRUSTED = "screenTrusted"
        private const val KEY_MIC = "micSource"
        private const val KEY_NS = "noiseSuppressionLevel"
        private const val KEY_HOSTS = "savedHosts"
        private const val KEY_NETWORK_HOSTS = "networkLastHosts"
        private const val KEY_CONNECTED = "lastSuccessfulHost"
        private const val KEY_BT_NAME = "lastSuccessfulBluetoothName"
        private const val MAX_SAVED = 12

        @Volatile
        private var instance: AppSettings? = null

        fun get(context: Context): AppSettings =
            instance ?: synchronized(this) {
                instance ?: AppSettings(context.applicationContext).also { instance = it }
            }
    }
}
