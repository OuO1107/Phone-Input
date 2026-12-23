package app.phoneinput.android

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import app.phoneinput.protocol.PairingUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.phoneinput.android.stream.LinkState
import app.phoneinput.android.stream.StreamController
import app.phoneinput.android.transfer.AndroidTransferHost
import app.phoneinput.android.ui.AndroidFileTransferScreen
import app.phoneinput.android.ui.ConnectScreen
import app.phoneinput.android.ui.ConnectingScreen
import app.phoneinput.android.ui.ConnectedShell
import app.phoneinput.transfer.ui.IncomingTransferDialog
import app.phoneinput.android.ui.Dest
import app.phoneinput.android.ui.GuideScreen
import app.phoneinput.android.ui.WelcomeScreen
import app.phoneinput.android.ui.KeyboardScreen
import app.phoneinput.android.ui.MicScreen
import app.phoneinput.android.ui.MouseScreen
import app.phoneinput.android.ui.OverviewScreen
import app.phoneinput.android.ui.SuixinScreen
import app.phoneinput.android.ui.computerTargets
import app.phoneinput.android.ui.SettingsScreen
import app.phoneinput.android.ui.ScreenHub
import app.phoneinput.android.ui.PcViewerScreen
import app.phoneinput.android.ui.StreamFeel
import app.phoneinput.android.ui.Buzzer
import app.phoneinput.android.ui.hasConnectPermission
import app.phoneinput.android.ui.pmHapticSink
import app.phoneinput.ui.components.LocalPmHaptics
import androidx.compose.runtime.CompositionLocalProvider
import app.phoneinput.android.update.AppUpdates
import app.phoneinput.protocol.Codec
import app.phoneinput.ui.theme.PhoneInputTheme
import app.phoneinput.ui.theme.PmColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 每次打开只消费一次，主动断开回到连接页时不重复发起。 */
private class LaunchRequest(val link: String?)

class MainActivity : ComponentActivity() {
    private val pendingLaunch = MutableStateFlow<LaunchRequest?>(null)
    private val networkEvents = MutableStateFlow(0L)
    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var lanNetworkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.dataString != null || intent.action == Intent.ACTION_MAIN && pendingLaunch.value == null) {
            pendingLaunch.value = LaunchRequest(intent.dataString)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingLaunch.value?.let { outState.putString("pendingLaunch", it.link) }
        super.onSaveInstanceState(outState)
    }

    /** The navigation bar is hidden by default; a swipe from the edge shows it briefly. */
    private fun hideNavigationBar() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.navigationBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideNavigationBar() else StreamController.releasePageMic()
    }

    override fun onStart() {
        super.onStart()
        StreamController.uiVisible.value = true
        networkEvents.update { it + 1 }
    }

    override fun onStop() {
        StreamController.uiVisible.value = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        AppUpdates.checkIfDue(this, AppSettings.get(this).autoUpdate.value)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        hideNavigationBar()
        val settings = AppSettings.get(this)
        AppUpdates.init(this)
        AndroidTransferHost.ensureStarted(applicationContext, settings)
        registerNetworkCallbacks()
        Buzzer.init(applicationContext)
        if (savedInstanceState == null) {
            pendingLaunch.value = LaunchRequest(intent?.dataString)
        } else if (savedInstanceState.containsKey("pendingLaunch")) {
            pendingLaunch.value = LaunchRequest(savedInstanceState.getString("pendingLaunch"))
        }
        setContent {
            PhoneInputTheme {
                val uiHaptics by settings.uiHaptics.state.collectAsState()
                CompositionLocalProvider(LocalPmHaptics provides if (uiHaptics) pmHapticSink else null) {
                    AndroidRoot(settings, pendingLaunch, networkEvents)
                }
            }
        }
    }

    override fun onDestroy() {
        val cm = getSystemService(ConnectivityManager::class.java)
        defaultNetworkCallback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        lanNetworkCallback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        defaultNetworkCallback = null
        lanNetworkCallback = null
        if (isFinishing) AndroidTransferHost.stop()
        super.onDestroy()
    }

    private fun registerNetworkCallbacks() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        fun bump() = networkEvents.update { it + 1 }
        val default = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = bump()
            override fun onLost(network: Network) = bump()
        }
        runCatching { cm.registerDefaultNetworkCallback(default) }.onSuccess { defaultNetworkCallback = default }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        val lan = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = bump()
            override fun onLost(network: Network) = bump()
        }
        runCatching { cm.registerNetworkCallback(request, lan) }.onSuccess { lanNetworkCallback = lan }
    }
}

private enum class Screen(val dest: Dest?) {
    Connect(null),
    Connecting(null),
    Overview(Dest.Overview),
    Suixin(null),
    Mic(Dest.Mic),
    Mouse(Dest.Mouse),
    Keyboard(Dest.Keyboard),
    ScreenHub(Dest.Screen),
    Transfer(Dest.Transfer),
    StandaloneTransfer(null),
    PcScreen(null),
    Settings(null),
    Welcome(null),
    Guide(null),
}

private fun Dest.screen(): Screen = Screen.entries.first { it.dest == this }

@Composable
private fun AndroidRoot(
    settings: AppSettings,
    pendingLaunch: MutableStateFlow<LaunchRequest?>,
    networkEvents: MutableStateFlow<Long>,
) {
    val context = LocalContext.current
    val stream by StreamController.state.collectAsState()
    val networkEvent by networkEvents.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    StreamFeel(stream, LocalPmHaptics.current != null)
    ProjectionConsent(stream)
    var screen by rememberSaveable { mutableStateOf(
            when {
                stream.link == LinkState.Connecting -> Screen.Connecting
                StreamController.isStreaming -> Screen.Overview
                !settings.onboarded.value -> Screen.Welcome
                else -> Screen.Connect
            },
        ) }
    var settingsReturn by rememberSaveable { mutableStateOf(Screen.Connect) }
    var keyboardReturn by rememberSaveable { mutableStateOf(Screen.Overview) }
    var guideReturn by rememberSaveable { mutableStateOf(Screen.Connect) }
    val transferService = AndroidTransferHost.service
    val transferState = transferService?.state?.collectAsState()?.value
    var pendingHost by remember { mutableStateOf<Host?>(null) }
    var switchingTo by rememberSaveable { mutableStateOf<String?>(null) }
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    var autoJob by remember { mutableStateOf<Job?>(null) }
    var lastAutoNetwork by remember { mutableStateOf<String?>(null) }
    var lastAutoAttemptAt by remember { mutableStateOf(0L) }
    var connectedNetwork by remember { mutableStateOf<String?>(null) }
    val request by pendingLaunch.collectAsState()

    val permissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val host = pendingHost
        pendingHost = null
        if (host != null && !StreamController.isStreaming && pendingLaunch.value?.link == null) {
            permissionDenied = result[Manifest.permission.RECORD_AUDIO] != true
            if (!permissionDenied) {
                connectedNetwork = null
                startSession(context, settings, host)
                screen = Screen.Connecting
            }
        }
    }

    fun cancelAutoProbe() {
        autoJob?.cancel()
        autoJob = null
    }

    fun connect(host: Host, automatic: Boolean = false) {
        if (!automatic) cancelAutoProbe()
        if (StreamController.isStreaming || pendingHost != null) return
        pendingLaunch.value = null
        StreamController.clearError()
        permissionDenied = false
        if (automatic && host.transport != Transport.WiFi && !canReachTransport(context, host)) {
            StreamController.finished(error = null, deviceNotFound = true)
            return
        }
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            lastAutoNetwork = NetworkIdentity.current(context).key ?: ""
            connectedNetwork = if (automatic) NetworkIdentity.current(context).key else null
            startSession(context, settings, host, automatic)
            screen = Screen.Connecting
        } else if (automatic) {
            // 权限已撤销时，等用户手动选设备后再申请。
            permissionDenied = true
        } else {
            pendingHost = host
            launcher.launch(permissions)
        }
    }

    fun autoConnect(forceStop: Boolean = false) {
        if (!settings.onboarded.value || pendingHost != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionDenied = true
            return
        }
        if (autoJob?.isActive == true) {
            if (!forceStop) return
            autoJob?.cancel()
        }
        val now = System.currentTimeMillis()
        if (!forceStop && now - lastAutoAttemptAt < 600L) return
        lastAutoAttemptAt = now
        pendingLaunch.value = null
        StreamController.clearError()
        permissionDenied = false
        lastAutoNetwork = NetworkIdentity.current(context).key ?: ""
        autoJob = scope.launch {
            try {
                val current = StreamController.state.value
                if (StreamController.isStreaming) {
                    if (!forceStop && !(current.automatic && current.host?.transport == Transport.WiFi)) return@launch
                    StreamController.stop(context)
                    StreamController.state.first { it.link == LinkState.Idle }
                }
                lastAutoNetwork = NetworkIdentity.current(context).key ?: ""
                val host = findAutomaticHost(context, settings)
                if (host == null) {
                    StreamController.finished(error = null, deviceNotFound = true)
                    return@launch
                }
                if (!StreamController.isStreaming && pendingHost == null && pendingLaunch.value == null) {
                    connectedNetwork = NetworkIdentity.current(context).key
                    StreamController.clearError()
                    startSession(context, settings, host, automatic = true)
                    screen = Screen.Connecting
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun retry() {
        autoConnect()
    }

    LaunchedEffect(request, pendingHost) {
        val launch = request ?: return@LaunchedEffect
        if (pendingHost != null) return@LaunchedEffect
        StreamController.uiVisible.first { it }
        val raw = launch.link
        if (raw == null) {
            if (pendingLaunch.compareAndSet(launch, null) && screen == Screen.Connect && settings.onboarded.value) retry()
            return@LaunchedEffect
        }
        val info = PairingUri.parse(raw)
        val current = StreamController.state.value
        if (current.automatic && current.link == LinkState.Connecting && info != null) {
            // 显式配对优先，等旧服务真正退出再交给新电脑。
            cancelAutoProbe()
            StreamController.stop(context)
            StreamController.state.first { it.link == LinkState.Idle }
        }
        if (StreamController.isStreaming) {
            pendingLaunch.compareAndSet(launch, null)
            return@LaunchedEffect
        }
        screen = Screen.Connect
        if (info == null) {
            if (pendingLaunch.compareAndSet(launch, null)) {
                StreamController.reportError(context.getString(app.phoneinput.R.string.native_qr_invalid))
            }
            return@LaunchedEffect
        }
        StreamController.clearError()
        val host = QrPairing.resolve(info)
        StreamController.uiVisible.first { it }
        if (pendingLaunch.compareAndSet(launch, null)) {
            cancelAutoProbe()
            connect(host)
        }
    }

    LaunchedEffect(switchingTo) {
        val target = switchingTo ?: return@LaunchedEffect
        if (screen != Screen.Suixin) return@LaunchedEffect
        val host = settings.computerTargets().firstOrNull { it?.key == target }
        if (host != null && StreamController.state.value.host?.key != target) {
            cancelAutoProbe()
            StreamController.stop(context)
            StreamController.state.first { it.link == LinkState.Idle }
            StreamController.uiVisible.first { it }
            connectedNetwork = NetworkIdentity.current(context).key
            startSession(context, settings, host, automatic = true, controlOnly = true)
        }
        switchingTo = null
    }

    LaunchedEffect(networkEvent) {
        if (networkEvent == 0L) return@LaunchedEffect
        val snapshot = NetworkIdentity.current(context)
        val key = snapshot.key ?: ""
        if (lastAutoNetwork == key) return@LaunchedEffect
        val st = StreamController.state.value
        when {
            screen == Screen.Connect && st.link == LinkState.Idle && settings.onboarded.value &&
                pendingHost == null && pendingLaunch.value == null ->
                autoConnect(forceStop = autoJob?.isActive == true)
            st.automatic && st.host?.transport == Transport.WiFi && st.link == LinkState.Connecting ->
                autoConnect(forceStop = true)
            st.automatic && st.host?.transport == Transport.WiFi && st.link == LinkState.Reconnecting &&
                connectedNetwork != snapshot.key ->
                autoConnect(forceStop = true)
        }
    }

    LaunchedEffect(stream.link, stream.automatic, stream.host?.transport) {
        if (stream.link != LinkState.Reconnecting || !stream.automatic || stream.host?.transport != Transport.WiFi) {
            return@LaunchedEffect
        }
        delay(250)
        val current = StreamController.state.value
        if (current.link != LinkState.Reconnecting || !current.automatic) return@LaunchedEffect
        if (NetworkIdentity.current(context).key != connectedNetwork) autoConnect(forceStop = true)
    }

    LaunchedEffect(stream.link, screen, switchingTo) {
        val current = StreamController.state.value
        if (switchingTo != null) return@LaunchedEffect
        if (current.link == LinkState.Idle && (screen.dest != null || screen == Screen.Connecting || screen == Screen.Suixin)) {
            screen = Screen.Connect
        } else if (screen == Screen.Connecting && current.automatic &&
            (current.link == LinkState.Live || current.link == LinkState.Standby)) {
            screen = Screen.Overview
        }
    }

    fun finishWelcome() {
        settings.onboarded.set(true)
        screen = Screen.Connect
    }

    BackHandler(enabled = screen != Screen.Connect) {
        if (switchingTo != null) switchingTo = null
        screen = when (screen) {
            Screen.Welcome -> {
                finishWelcome()
                Screen.Connect
            }
            Screen.Guide -> guideReturn
            Screen.Settings -> settingsReturn
            Screen.Keyboard -> keyboardReturn
            Screen.StandaloneTransfer -> Screen.Connect
            Screen.Connecting -> {
                cancelAutoProbe()
                if (StreamController.state.value.link == LinkState.Connecting) StreamController.stop(context)
                Screen.Connect
            }
            Screen.Overview -> Screen.Connect
            else -> Screen.Overview
        }
    }

    fun openSettings() {
        settingsReturn = screen
        screen = Screen.Settings
    }

    fun openGuide() {
        guideReturn = screen
        screen = Screen.Guide
    }

    fun open(dest: Dest) {
        if (dest == Dest.Keyboard && screen != Screen.Keyboard) keyboardReturn = screen
        screen = dest.screen()
    }

    val fullscreen = screen == Screen.Suixin && androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val insets = if (fullscreen) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
    Box(Modifier.fillMaxSize().background(PmColors.Bg).then(insets)) {
        when (screen) {
            Screen.Connect -> ConnectScreen(
                stream = stream,
                settings = settings,
                permissionDenied = permissionDenied,
                onConnect = { connect(it) },
                onRetry = ::retry,
                onScanQr = {
                    cancelAutoProbe()
                    StreamController.clearError()
                    QrPairing.scan(context, onResult = { pendingLaunch.value = LaunchRequest(it) }, onError = StreamController::reportError)
                },
                qrBusy = request?.link != null,
                onOpenLive = { screen = Screen.Overview },
                onSettings = ::openSettings,
                onTransfer = { screen = Screen.StandaloneTransfer },
                transferBadge = transferState?.hasBadge == true,
            )
            Screen.StandaloneTransfer -> AndroidFileTransferScreen(onBack = { screen = Screen.Connect })
            Screen.Connecting -> Box(Modifier.align(Alignment.TopCenter).widthIn(max = 600.dp)) {
                ConnectingScreen(stream, onOpen = { if (screen == Screen.Connecting) screen = Screen.Overview })
            }
            Screen.Settings -> Box(Modifier.align(Alignment.TopCenter).widthIn(max = 840.dp)) {
                SettingsScreen(settings = settings, onBack = { screen = settingsReturn }, onGuide = ::openGuide)
            }
            Screen.Welcome -> WelcomeScreen(onDone = ::finishWelcome, onGuide = ::openGuide)
            Screen.Guide -> GuideScreen(onBack = { screen = guideReturn })
            Screen.Suixin -> SuixinScreen(stream, settings, switchingTo != null,
                onBack = { switchingTo = null; screen = Screen.Overview },
                onSwitch = { switchingTo = it.key },
            )
            Screen.PcScreen -> {
                val host = stream.host
                if (host == null) {
                    screen = Screen.Connect
                } else {
                    PcViewerScreen(
                        host = host,
                        deviceName = android.provider.Settings.Global.getString(context.contentResolver, android.provider.Settings.Global.DEVICE_NAME) ?: android.os.Build.MODEL,
                        stream = stream,
                        onSpeaker = StreamController::setSpeaker,
                        onClose = { screen = Screen.ScreenHub },
                    )
                }
            }
            else -> {
                val dest = screen.dest ?: Dest.Overview
                ConnectedShell(
                    current = dest,
                    stream = stream,
                    onSelect = ::open,
                    onSettings = ::openSettings,
                    // The system keyboard takes the bottom of the screen; Keyboard has a Back arrow instead.
                    showBottomBar = dest != Dest.Keyboard,
                    transferBadge = transferState?.hasBadge == true,
                ) { wide ->
                    when (dest) {
                        Dest.Overview -> OverviewScreen(stream, settings, wide, onOpen = ::open, onSettings = ::openSettings, onSuixin = { screen = Screen.Suixin })
                        Dest.Mic -> MicScreen(stream, settings)
                        Dest.Mouse -> MouseScreen(stream, settings, wide, onKeyboard = { open(Dest.Keyboard) })
                        Dest.Keyboard -> KeyboardScreen(stream, settings, wide, onBack = if (wide) null else ({ screen = keyboardReturn }))
                        Dest.Screen -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                            Box(Modifier.widthIn(max = 840.dp)) {
                                ScreenHub(stream, settings, onOpenPcScreen = { screen = Screen.PcScreen })
                            }
                        }
                        Dest.Transfer -> AndroidFileTransferScreen()
                    }
                }
            }
        }
        transferState?.incomingOffer?.let { offer ->
            if (transferService != null) {
                IncomingTransferDialog(
                    offer = offer,
                    onAccept = transferService::acceptIncoming,
                    onReject = transferService::rejectIncoming,
                )
            }
        }
    }
}

@SuppressLint("MissingPermission") // 先检查蓝牙权限，取消配对后不再触发系统配对弹窗。
private fun canReachTransport(context: Context, host: Host): Boolean = when (host.transport) {
    Transport.WiFi -> NetworkIdentity.current(context).hasNetwork
    Transport.Bluetooth -> hasConnectPermission(context) &&
        context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices?.any { it.address == host.address } == true
    Transport.Usb -> true
}

private suspend fun findAutomaticHost(context: Context, settings: AppSettings): Host? {
    val snapshot = NetworkIdentity.current(context)
    val saved = settings.savedHosts.value
    val last = settings.lastConnectedHost
    val candidates = autoConnectCandidates(
        saved = saved,
        lastConnected = last,
        networkLastKey = settings.preferredHostForNetwork(snapshot.key),
        localIpv4 = snapshot.localIpv4,
        prefixLength = snapshot.prefixLength,
    )
    if (snapshot.hasNetwork && candidates.isNotEmpty()) {
        val codecs = if (settings.compression.value) Codec.Pcm.bit or Codec.Opus.bit else Codec.Pcm.bit
        val deviceName = android.provider.Settings.Global.getString(
            context.contentResolver,
            android.provider.Settings.Global.DEVICE_NAME,
        )?.takeIf { it.isNotBlank() } ?: Build.MODEL
        val probe = UdpProbe(deviceName, codecs)
        val winner = firstResponder(candidates, { it.priority }) { candidate ->
            probe.probe(candidate.host, probeTimeoutMs(candidate.host))
        }
        if (winner != null) {
            Log.i("FreeControl", "Auto-connect chose ${winner.host.name} (${winner.host.key}) on ${snapshot.key ?: "unknown"}")
            return winner.host
        }
    }
    val fallback = last?.takeIf { it.transport != Transport.WiFi }
    return fallback?.takeIf { canReachTransport(context, it) }
}

/** Connects with the mic and speaker as they were last time, if the user wants that. */
private fun startSession(context: Context, settings: AppSettings, host: Host, automatic: Boolean = false, controlOnly: Boolean = false) {
    val restore = settings.restoreState.value
    StreamController.start(
        context,
        host,
        micOn = !controlOnly && !settings.floatingMic.value && (!restore || settings.micOn.value),
        speaker = restore && settings.speakerOn.value,
        automatic = automatic,
    )
}

/**
 * Asks Android for screen recording consent when Basic screen sharing or "Phone sound on the
 * computer" needs it, and hands the answer to the running service.
 */
@Composable
private fun ProjectionConsent(stream: app.phoneinput.android.stream.StreamUiState) {
    val context = LocalContext.current
    val purpose = stream.projectionAsk
    val launcher = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        val p = pendingProjection
        pendingProjection = null
        val data = result.data
        if (p == null) return@rememberLauncherForActivityResult
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            context.startService(app.phoneinput.android.stream.StreamService.projectionIntent(context, result.resultCode, data, p))
        } else when (p) {
            app.phoneinput.android.stream.ProjectionPurpose.Screen -> app.phoneinput.android.stream.ScreenChannel.cancelBasic()
            app.phoneinput.android.stream.ProjectionPurpose.Sound -> StreamController.setPhoneSound(false)
        }
    }
    androidx.compose.runtime.LaunchedEffect(purpose) {
        if (purpose == null) return@LaunchedEffect
        StreamController.update { it.copy(projectionAsk = null) }
        pendingProjection = purpose
        val mgr = context.getSystemService(android.media.projection.MediaProjectionManager::class.java)
        // Android 14+: ask for the whole screen; "A single app" would share only FreeControl itself.
        val intent = if (android.os.Build.VERSION.SDK_INT >= 34) {
            mgr.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        runCatching { launcher.launch(intent) }.onFailure {
            pendingProjection = null
            if (purpose == app.phoneinput.android.stream.ProjectionPurpose.Sound) StreamController.setPhoneSound(false)
            else app.phoneinput.android.stream.ScreenChannel.cancelBasic()
        }
    }
}

private var pendingProjection: app.phoneinput.android.stream.ProjectionPurpose? = null
