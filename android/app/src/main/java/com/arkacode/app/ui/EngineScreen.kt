package com.arkacode.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arkacode.app.core.DistroCatalog
import com.arkacode.app.core.DistroManager
import com.arkacode.app.core.EngineConfig
import com.arkacode.app.core.EngineManager
import com.arkacode.app.core.EngineService
import com.arkacode.app.core.SessionRunRegistry
import com.arkacode.app.core.TerminalHost
import com.arkacode.app.core.TermuxBridge
import com.arkacode.app.net.OpenCodeClient
import com.arkacode.app.net.ChatSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val DEFAULT_PASSWORD = "arkacode-local"

private sealed interface Screen {
    data class Boot(val attempt: Int) : Screen
    data class Ready(val version: String) : Screen
    data object PickDistro : Screen
}

/**
 * F0+: layar log auto-provisioning. Buka app → semuanya jalan sendiri
 * (cek server lama → distro → engine → start → health). Baru kalau server
 * sudah jalan, frontend ditampilkan.
 */
@Composable
fun EngineScreen(
    darkTheme: Boolean,
    onToggleTheme: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = remember { EngineManager(context) }
    val uiPrefs = remember { com.arkacode.app.core.SessionUiPrefs(context) }
    var port by remember { mutableStateOf(EngineConfig.DEFAULT_PORT) }
    var password by remember { mutableStateOf(DEFAULT_PASSWORD) }
    var credsReady by remember { mutableStateOf(false) }

    // Muat kredensial tersimpan (bila ada) sebelum pipeline jalan.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatching { com.arkacode.app.core.SecureStore.load(context) }.getOrNull()
        }?.let { (savedPort, savedPw) ->
            port = savedPort
            if (savedPw.isNotEmpty()) password = savedPw
        }
        credsReady = true
        runCatching { com.arkacode.app.core.SessionUiPrefs(context).langCode() }.getOrNull()?.let { code ->
            I18n.lang = AppLang.entries.firstOrNull { it.code == code } ?: AppLang.ID
        }
        // Runtime + distro pilihan user: server harus Know pilihan ini
        // SEBELUM pipeline start, jadi di sini (bukan di dalam pipeline).
        withContext(Dispatchers.IO) {
            runCatching { uiPrefs.runtimeMode() }.getOrNull()?.let { engine.runtimeMode = it }
            runCatching { uiPrefs.distroId() }.getOrNull()?.let { engine.setDistro(DistroCatalog.byId(it)) }
        }
    }

    var screen by remember { mutableStateOf<Screen>(Screen.PickDistro) }
    var chatTarget by remember { mutableStateOf<ChatSession?>(null) }
    var showProviders by remember { mutableStateOf(false) }
    var showCaps by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showDistro by remember { mutableStateOf(false) }
    var showBuild by remember { mutableStateOf(false) }
    var showDesktop by remember { mutableStateOf(false) }
    var lines by remember { mutableStateOf(listOf<String>()) }
    var failMsg by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var showTerminal by rememberSaveable { mutableStateOf(false) }
    // Naik tiap terminal dibuka/di-restart: memaksa WebView baru dipasang supaya
    // ring buffer diputar ulang (halaman hanya memutar `replay` sekali per muat).
    // Disimpan lewat rememberSaveable: rotasi memusnahkan Activity, sedangkan
    // pty milik TerminalHost tetap hidup — tanpa nilai ini tab terminal hilang.
    var terminalEpoch by rememberSaveable { mutableIntStateOf(0) }
    var terminalNotice by rememberSaveable { mutableStateOf<String?>(null) }
    val terminalWorkspace = remember { File(context.filesDir, "workspace").apply { mkdirs() } }
    val terminalContainers = remember { File(context.filesDir, "containers").apply { mkdirs() } }

    /**
     * Tiket pembukaan terminal. `open()` berjalan di IO, jadi permintaan lama
     * bisa selesai setelah tab ditutup; tiket naik tiap buka/tutup sehingga
     * hasil yang tidak lagi relevan bisa dibuang.
     */
    val openTicket = remember { intArrayOf(0) }

    /** Tutup tab terminal (tombol tutup maupun tombol Back). */
    fun closeTerminal() {
        openTicket[0]++
        TerminalHost.stop()
        showTerminal = false
    }

    // Proses baru: rememberSaveable memulihkan overlay, tapi sesi pty tidak ikut
    // dipulihkan — tanpa ini layar menulis "memulai…" selamanya tanpa sesi.
    LaunchedEffect(Unit) {
        if (showTerminal && !TerminalHost.wasOpened()) {
            // Sesi pty tidak ada: tab tidak berguna. Lewati closeTerminal supaya
            // tiket tetap naik dan open() yang masih di-IO diabaikan (bukan
            // pty yatim).
            closeTerminal()
            terminalNotice = null
        }
    }

    /**
     * Buka tab Terminal. Bisa dipakai walau server engine tidak jalan: yang
     * dibutuhkan cuma rootfs + binary proot. Runtime Termux tidak punya pty
     * yang bisa dialirkan balik ke app, jadi layarnya hanya menjelaskan itu.
     *
     * `open()` menyentuh filesystem (resolve binary proot, symlink rootfs) di
     * dalam kunci host, jadi dijalankan di IO dan layar dibuka lebih dulu:
     * pengguna langsung melihat status "memulai…".
     */
    fun openTerminal() {
        openTicket[0]++
        val myTicket = openTicket[0]
        terminalEpoch++
        showTerminal = true
        if (engine.runtimeMode != com.arkacode.app.core.RuntimeMode.PROOT) {
            // Sesi proot lama tidak boleh tetap hidup di belakang pesan ini:
            // ketikan akan masuk ke shell yang tak terlihat.
            TerminalHost.stop()
            terminalNotice = I18n.s.terminalOnlyProot
            return
        }
        terminalNotice = null
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                TerminalHost.open(engine.currentDistro(), terminalWorkspace, terminalContainers)
            }
            // Stale: permintaan lain datang setelah ini (tiket berubah), atau tab
            // memang sudah tertutup (guard restore / BackHandler / Tutup). Sesi
            // hanya dihentikan kalau tab tidak terbuka — kalau ada permintaan
            // lebih baru, pty-nya milik permintaan itu.
            if (openTicket[0] != myTicket || !showTerminal) {
                if (!showTerminal) TerminalHost.stop()
                return@launch
            }
            // Best-effort: kalau komposisi lepas di tengah open() di IO, scope
            // dibatalkan dan pty yang terpasang tidak bisa di-ambil kembali di sini
            // (bagian blokir open() tidak bisa dibatalkan). Ini bisa dipulihkan —
            // open() berikutnya akan mengaktifkan sesi yang masih hidup lewat
            // `activeRootfs`.
            if (!ok) terminalNotice = I18n.s.terminalNotReady
        }
    }

    fun stamp(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    fun log(s: String) {
        lines = (lines + "[${stamp()}] $s").takeLast(300)
    }

    suspend fun pipeline() {
        working = true
        failMsg = null
        try {
            // 0. Server lama masih hidup? Langsung masuk.
            log("cek server lama di port $port…")
            val alive = runCatching {
                OpenCodeClient(port = port, password = password).health()
            }.getOrNull()
            if (alive?.healthy == true) {
                log("server sudah jalan v${alive.version}, langsung masuk.")
                screen = Screen.Ready(alive.version)
                return
            }
            // 1. Distro — hanya relevan kalau runtime = proot. Di mode Termux
            //    server hidup di Termux dan tidak butuh rootfs sama sekali.
            if (engine.runtimeMode == com.arkacode.app.core.RuntimeMode.TERMUX) {
                log("runtime: Termux — server dijalankan di aplikasi Termux.")
            } else {
                val distro = withContext(Dispatchers.IO) { engine.distroStatus() }
                if (!distro.installed) {
                    log("${distro.distroLabel} belum ada — mengunduh & mengekstrak…")
                    var last = -1
                    // URL kustom HANYA dipakai untuk distro "custom" — kalau tidak,
                    // preset akan tertimpa URL lama milik user.
                    val customUrl = if (engine.distroSpec.custom) {
                        withContext(Dispatchers.IO) {
                            runCatching { uiPrefs.customRootfsUrl() }.getOrDefault("")
                        }.ifBlank { null }
                    } else {
                        null
                    }
                    engine.setupDistro(customRootfsUrl = customUrl) { p, label ->
                        if (p / 10 != last / 10) {
                            last = p
                            scope.launch { log("distro $p% — $label") }
                        }
                    }.getOrThrow()
                    log("distro siap.")
                } else {
                    log("distro siap (${distro.message}).")
                }
            }
            // 2. Engine — runtime proot saja. Di runtime Termux opencode hidup
            //    di aplikasi Termux; binary unduhan ini tidak pernah dipakai,
            //    jadi lewati unduhan & cek pembaruan.
            if (engine.runtimeMode != com.arkacode.app.core.RuntimeMode.TERMUX) {
                if (!withContext(Dispatchers.IO) { engine.isDownloaded() }) {
                    log("mengunduh opencode terbaru (±60 MB)…")
                    var last = -1
                    val v = withContext(Dispatchers.IO) {
                        engine.installLatest(
                            onProgress = { p ->
                                if (p / 10 != last / 10) {
                                    last = p
                                    scope.launch { log("engine $p%") }
                                }
                            },
                            onLog = { m -> scope.launch { log(m) } },
                        )
                    }.getOrThrow()
                    log("engine: $v")
                } else {
                    val v = withContext(Dispatchers.IO) { engine.version() } ?: "siap"
                    log("engine sudah ada ($v).")
                    // 2b. Auto-update engine (server belum jalan → aman ganti binary).
                    val auto = withContext(Dispatchers.IO) {
                        runCatching { uiPrefs.autoUpdateEnabled() }.getOrDefault(true)
                    }
                    if (auto) {
                        log("cek pembaruan opencode…")
                        val u = withContext(Dispatchers.IO) { engine.checkUpdate() }
                        when {
                            u == null -> log("cek pembaruan dilewati (offline / versi engine belum terbaca).")
                            !u.hasUpdate -> log("opencode sudah terbaru (${u.latest}).")
                            else -> {
                                log("pembaruan tersedia: ${u.current ?: "?"} → ${u.latest}. Mengunduh…")
                                var last = -1
                                withContext(Dispatchers.IO) {
                                    engine.applyUpdate(
                                        u,
                                        onProgress = { p ->
                                            if (p / 10 != last / 10) {
                                                last = p
                                                scope.launch { log("update $p%") }
                                            }
                                        },
                                        onLog = { m -> scope.launch { log(m) } },
                                    )
                                }.onSuccess { log("opencode diperbarui ke ${u.latest}.") }
                                    .onFailure { log("pembaruan gagal: ${it.message ?: "?"} - lanjut versi lama.") }
                            }
                        }
                        withContext(Dispatchers.IO) {
                            runCatching { uiPrefs.setLastUpdateCheck(System.currentTimeMillis()) }
                        }
                    }
                }
            }
            // 3. Start + health (termasuk pasang lib C++ sekali bila perlu)
            log("menyalakan server di port $port…")
            engine.startServer(port, password).getOrThrow()
            val h = OpenCodeClient(port = port, password = password).health()
            log("server jalan v${h.version}.")
            screen = Screen.Ready(h.version)
        } catch (e: Exception) {
            val msg = e.message ?: "gagal"
            log("GAGAL: $msg")
            failMsg = msg
        } finally {
            working = false
        }
    }

    // pkill di Termux asinkron — tunggu (maks ±5 dtk) sampai server lama
    // benar-benar mati, kalau tidak layar berikutnya menganggapnya hidup.
    suspend fun awaitServerDeath() {
        var attempts = 10
        while (attempts-- > 0 && runCatching {
                OpenCodeClient(port = port, password = password).health()
            }.getOrNull()?.healthy == true) {
            kotlinx.coroutines.delay(500)
        }
    }

    /** Boot ulang pipeline; dipakai setelah distro/runtime diganti di pengaturan. */
    fun rebootEngine() {
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { engine.stopServer() } }
            awaitServerDeath()
            screen = Screen.Boot(0)
        }
    }

    Box(Modifier.fillMaxSize()) {
        when (val s = screen) {
            is Screen.Boot -> {
                LaunchedEffect(s.attempt, credsReady) { if (credsReady) pipeline() }
                BootScreen(
                    lines = lines,
                    working = working,
                    failMsg = failMsg,
                    onOpenTerminal = { openTerminal() },
                    onRetry = {
                        lines = emptyList()
                        screen = Screen.Boot(s.attempt + 1)
                    },
                )
            }
            is Screen.Ready -> {
                // Kredensial OAuth/API key baru hanya dibaca server saat proses start
                // ulang. Matikan server lama DULU sebelum masuk Boot: pipeline punya
                // jalan pintas "server masih sehat → langsung masuk" dan
                // startServerInProot early-return bila prosesnya masih hidup, jadi
                // tanpa stop, "restart" hanya ilusi — kredensial lama tetap dipakai.
                fun restartEngine() {
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { engine.stopServer() } }
                        awaitServerDeath()
                        screen = Screen.Boot(0)
                    }
                }
                val target = chatTarget
                val chatClient = remember(port, password) { OpenCodeClient(port = port, password = password) }
                val runs = remember(chatClient) { SessionRunRegistry(context, scope, chatClient) }
                // FGS + notifikasi status bar: prioritas proses naik supaya server
                // tetap hidup saat app masuk background. Izin notifikasi (Android
                // 13+) diminta sekali; bila ditolak service tetap jalan, hanya
                // notifikasinya yang disembunyikan sistem.
                val notifLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) {}
                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= 33) {
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    // runCatching: Android 12+ melarang start FGS dari background —
                    // kalau pipeline selesai saat app di-background, jangan crash.
                    runCatching { EngineService.start(context, port, s.version) }
                }
                BackHandler(enabled = showCaps || showProviders || showSettings || showDistro || showBuild || showDesktop || target != null) {
                    when {
                        showCaps -> showCaps = false
                        showProviders -> showProviders = false
                        showSettings -> showSettings = false
                        showDistro -> showDistro = false
                        showBuild -> showBuild = false
                        showDesktop -> showDesktop = false
                        else -> chatTarget = null
                    }
                }
                if (showCaps) {
                    CapabilitiesScreen(
                        port = port,
                        password = password,
                        onBack = { showCaps = false },
                    )
                } else if (showProviders) {
                    ProvidersScreen(
                        port = port,
                        password = password,
                        distroSpec = engine.distroSpec,
                        onBack = { showProviders = false },
                        onRestartEngine = ::restartEngine,
                    )
                } else if (showSettings) {
                    SettingsScreen(
                        port = port,
                        password = password,
                        engine = engine,
                        isDark = darkTheme,
                        onToggleTheme = onToggleTheme,
                        onBack = { showSettings = false },
                        onOpenDistro = { showSettings = false; showDistro = true },
                        onStop = {
                            scope.launch {
                                withContext(Dispatchers.IO) { engine.stopServer() }
                                awaitServerDeath()
                                lines = lines + "[${stamp()}] server dihentikan."
                                showSettings = false
                                screen = Screen.PickDistro
                            }
                        },
                        onRestartEngine = ::restartEngine,
                        onPasswordSaved = { p, pw ->
                            // Stop dengan kredensial LAMA dulu (state port/password
                            // belum berubah) supaya awaitServerDeath mendeteksi
                            // kematian server dengan benar; baru ganti kredensial
                            // → Boot → server spawn ulang dengan password/port baru.
                            scope.launch {
                                withContext(Dispatchers.IO) { runCatching { engine.stopServer() } }
                                awaitServerDeath()
                                port = p
                                password = pw
                                screen = Screen.Boot(0)
                            }
                        },
                    )
                } else if (showDistro) {
                    DistroScreen(
                        engine = engine,
                        onBack = { showDistro = false },
                        onRuntimeChanged = { showDistro = false; rebootEngine() },
                        onDistroChanged = { TerminalHost.stop() },
                        terminalRunning = {
                            TerminalHost.aliveFor(engine.currentDistro().rootfsDir.absolutePath)
                        },
                    )
                } else if (showBuild) {
                    BuildScreen(
                        engine = engine,
                        execScope = scope,
                        onBack = { showBuild = false },
                    )
                } else if (showDesktop) {
                    DesktopFilesScreen(
                        root = engine.currentDistro().rootfsDir,
                        onBack = { showDesktop = false },
                    )
                } else if (target != null) {
                    ChatScreen(
                        sessionId = target.id,
                        sessionTitle = target.title,
                        port = port,
                        password = password,
                        client = chatClient,
                        registry = runs,
                        initialProviderID = target.providerID,
                        initialModelID = target.modelID,
                        initialAgentID = target.agentID,
                        onBack = { chatTarget = null },
                    )
                } else {
                    ReadyScreen(
                        version = s.version,
                        port = port,
                        password = password,
                        isDark = darkTheme,
                        onToggleTheme = onToggleTheme,
                        onStop = {
                            scope.launch {
                                withContext(Dispatchers.IO) { engine.stopServer() }
                                awaitServerDeath()
                                lines = lines + "[${stamp()}] server dihentikan."
                                screen = Screen.PickDistro
                            }
                        },
                        onOpenChat = { chatTarget = it },
                        onNewSession = { chatTarget = it },
                        onOpenProviders = { showProviders = true },
                        onOpenCapabilities = { showCaps = true },
                        onOpenSettings = { showSettings = true },
                        onOpenBuild = { showBuild = true },
                        onOpenDesktop = { showDesktop = true },
                        onOpenTerminal = { openTerminal() },
                    )
                }
            }
            Screen.PickDistro -> {
                // Warm reopen: server masih jalan dari sesi sebelumnya → langsung
                // masuk tanpa melewati pemilihan distro.
                LaunchedEffect(credsReady) {
                    if (credsReady) {
                        val h = runCatching {
                            OpenCodeClient(port = port, password = password).health()
                        }.getOrNull()
                        if (h?.healthy == true) screen = Screen.Ready(h.version)
                    }
                }
                // FGS + notifikasi status bar tidak relevan selama server mati.
                LaunchedEffect(Unit) { EngineService.stop(context) }
                if (showDistro) {
                    BackHandler(enabled = true) { showDistro = false }
                    DistroScreen(
                        engine = engine,
                        onBack = { showDistro = false },
                        onRuntimeChanged = { showDistro = false; rebootEngine() },
                        onDistroChanged = { TerminalHost.stop() },
                        terminalRunning = {
                            TerminalHost.aliveFor(engine.currentDistro().rootfsDir.absolutePath)
                        },
                    )
                    return
                }
                /**
                 * Pilih runtime/distro lalu boot. Instalasi rootfs on-demand sudah
                 * ditangani pipeline (step 1), jadi cukup set pilihan di sini.
                 */
                fun pick(mode: com.arkacode.app.core.RuntimeMode, spec: com.arkacode.app.core.DistroSpec?) {
                    engine.runtimeMode = mode
                    if (spec != null) engine.setDistro(spec)
                    scope.launch(Dispatchers.IO) {
                        runCatching { uiPrefs.setRuntimeMode(mode) }
                        if (spec != null) runCatching { uiPrefs.setDistroId(spec.id) }
                    }
                    screen = Screen.Boot(0)
                }
                val termux = remember { TermuxBridge(context) }
                var installedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
                var termuxReady by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    val (ids, ready) = withContext(Dispatchers.IO) {
                        val installed = DistroCatalog.PRESETS
                            .filter { DistroManager(context, it).isInstalled() }
                            .mapTo(mutableSetOf()) { it.id }
                        installed to termux.status().ready
                    }
                    installedIds = ids
                    termuxReady = ready
                }
                Column(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ClayHeader(
                        title = I18n.s.pickDistroTitle,
                        leading = { ClayIconBadge(Icons.Default.Build) },
                        actions = {
                            TextButton(onClick = { showDistro = true }) { Text(I18n.s.distroOpen) }
                        },
                    )
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        item(key = "termux-app") {
                            PickEntry(
                                title = I18n.s.distroRuntimeTermux,
                                status = if (termuxReady) I18n.s.distroInstalled else I18n.s.distroNotInstalled,
                                onClick = { pick(com.arkacode.app.core.RuntimeMode.TERMUX, null) },
                            )
                        }
                        items(DistroCatalog.PRESETS, key = { it.id }) { spec ->
                            PickEntry(
                                title = spec.label,
                                status = if (spec.id in installedIds) {
                                    I18n.s.distroInstalled
                                } else {
                                    I18n.s.distroNotInstalled
                                },
                                onClick = { pick(com.arkacode.app.core.RuntimeMode.PROOT, spec) },
                            )
                        }
                    }
                }
            }
        }
        // Tab Terminal: overlay penuh di atas layar mana pun (Ready maupun Boot gagal),
        // supaya shell tetap bisa dibuka walau server belum/tidak jalan.
        if (showTerminal) {
            // Didaftarkan setelah BackHandler layar di dalam `when`, jadi tombol
            // Back menutup terminal dulu sebelum menutup overlay di bawahnya.
            BackHandler {
                closeTerminal()
            }
            // `key(terminalEpoch)`: Restart/membuka ulang memasang WebView baru,
            // dan halaman hanya memutar `replay` sekali per muat. Tanpa key,
            // layar lama (pageReady = true) tidak akan pernah menerima buffer lagi.
            key(terminalEpoch) {
                val terminalState by TerminalHost.state.collectAsState()
                TerminalScreen(
                    state = terminalState,
                    distroLabel = engine.currentDistro().spec.label,
                    // `reattach` = snapshot layar terakhir + lepas jatah byte
                    // milik WebView sebelumnya, sekaligus satu sumber kebenaran
                    // supaya isi tidak tampil dua kali setelah rotasi.
                    replay = remember { TerminalHost.reattach() },
                    output = TerminalHost.output,
                    onInput = TerminalHost::write,
                    onResize = TerminalHost::resize,
                    onAck = TerminalHost::ack,
                    onRestart = {
                        // Restart pada runtime Termux memanggil proot yang tidak
                        // bisa dipakai di sini — jangan lakukan, jelaskan saja.
                        if (engine.runtimeMode != com.arkacode.app.core.RuntimeMode.PROOT) {
                            terminalNotice = I18n.s.terminalOnlyProot
                            return@TerminalScreen
                        }
                        openTicket[0]++
                        val myTicket = openTicket[0]
                        terminalNotice = null
                        terminalEpoch++
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                TerminalHost.restart(
                                    engine.currentDistro(),
                                    terminalWorkspace,
                                    terminalContainers,
                                )
                            }
                            // Sama seperti openTerminal(): kalau tab ditutup saat
                            // restart masih jalan, jangan tinggalkan pty tanpa layar.
                            if (openTicket[0] != myTicket || !showTerminal) {
                                if (!showTerminal) TerminalHost.stop()
                                return@launch
                            }
                            // Gagal restart berarti tidak ada pty: tanpa pesan ini
                            // layar hanya menulis "memulai…" selamanya.
                            if (!ok) terminalNotice = I18n.s.terminalNotReady
                        }
                    },
                    onClose = {
                        closeTerminal()
                    },
                    notice = terminalNotice,
                )
            }
        }
    }
}

/** Satu entri di layar pilih distro: label + status terpasang; ketuk = pilih & boot. */
@Composable
private fun PickEntry(
    title: String,
    status: String,
    onClick: () -> Unit,
) {
    ClayCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BootScreen(
    lines: List<String>,
    working: Boolean,
    failMsg: String?,
    onRetry: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.scrollToItem(lines.size - 1)
    }
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ClayHeader(
            title = I18n.s.preparing,
            leading = { ClayIconBadge(Icons.Default.Build) },
            actions = {
                if (working) CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            },
        )
        if (working) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        failMsg?.let {
            Text(I18n.s.failedPrefix + it, color = MaterialTheme.colorScheme.error)
            Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(I18n.s.retry) }
            // Server mati justru saat paling butuh shell: cek serve.log, apk add,
            // dan sebagainya harus tetap bisa lewat terminal.
            Button(onClick = onOpenTerminal, modifier = Modifier.fillMaxWidth()) {
                Text(I18n.s.terminalTitle)
            }
        }
        ClayCard(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(0.dp),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(lines, key = { it }) { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun ReadyScreen(
    version: String,
    port: Int,
    password: String,
    onStop: () -> Unit,
    onOpenChat: (ChatSession) -> Unit,
    onNewSession: (ChatSession) -> Unit,
    onOpenProviders: () -> Unit,
    onOpenCapabilities: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBuild: () -> Unit,
    onOpenDesktop: () -> Unit,
    onOpenTerminal: () -> Unit,
    isDark: Boolean,
    onToggleTheme: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val uiPrefs = remember { com.arkacode.app.core.SessionUiPrefs(context) }
    var sessions by remember { mutableStateOf<List<ChatSession>?>(null) }
    var titles by remember { mutableStateOf(mapOf<String, String>()) }
    var hidden by remember { mutableStateOf(setOf<String>()) }
    var loading by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<ChatSession?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<ChatSession?>(null) }
    var creating by remember { mutableStateOf(false) }

    fun load() {
        loading = true
        scope.launch {
            sessions = runCatching {
                withContext(Dispatchers.IO) {
                    OpenCodeClient(port = port, password = password).listSessions()
                }
            }.getOrNull()
            titles = runCatching { uiPrefs.titleOverrides() }.getOrDefault(titles)
            hidden = runCatching { uiPrefs.hiddenIds() }.getOrDefault(hidden)
            loading = false
        }
    }

    LaunchedEffect(Unit) { load() }

    Column(
        Modifier
            .fillMaxSize()
            .padding(start = 16.dp, end = 16.dp, top = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ClayHeader(
            title = I18n.s.appName,
            subtitle = I18n.s.tagline(version, port),
            modifier = Modifier.windowInsetsPadding(WindowInsets.statusBars),
            actions = {
                TextButton(onClick = {
                    I18n.lang = if (I18n.lang == AppLang.ID) AppLang.EN else AppLang.ID
                    scope.launch { runCatching { uiPrefs.setLangCode(I18n.lang.code) } }
                }) { Text(if (I18n.lang == AppLang.ID) "EN" else "ID") }
                TextButton(onClick = onToggleTheme) { Text(if (isDark) "\u2600\uFE0F" else "\uD83C\uDF19") }
                OutlinedButton(onClick = onStop) { Text(I18n.s.stop) }
            },
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(I18n.s.sessionsCount(sessions?.size ?: 0), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))


            OutlinedButton(
                onClick = {
                    creating = true
                    scope.launch {
                        val created = runCatching {
                            withContext(Dispatchers.IO) {
                                OpenCodeClient(port = port, password = password).createSession()
                            }
                        }.getOrNull()
                        creating = false
                        if (created != null) onNewSession(created) else load()
                    }
                },
                enabled = !loading && !creating,
            ) { Text(I18n.s.newSession) }
            OutlinedButton(onClick = { load() }, enabled = !loading) { Text(I18n.s.reload) }
        }
        val all = sessions
        val list = all?.filter { it.id !in hidden }
        if (list == null) {
            Text(
                if (loading) I18n.s.loadingSessions else I18n.s.loadSessionsFailed,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
        } else if (list.isEmpty()) {
            Text(
                I18n.s.noSessions,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(list.take(50), key = { it.id }) { s ->
                    val shown = s.copy(title = titles[s.id] ?: s.title)
                    ClayCard(
                        modifier = Modifier.clickable { onOpenChat(shown) },
                    ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(shown.title.ifBlank { I18n.s.noTitle }, fontWeight = FontWeight.SemiBold)
                                    Text(s.id, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                                }
                                TextButton(onClick = {
                                    renameTarget = s
                                    renameDraft = titles[s.id] ?: s.title
                                }) { Text(I18n.s.name) }
                                TextButton(onClick = { deleteTarget = s }) {
                                    Text(I18n.s.deleteKey, color = MaterialTheme.colorScheme.error)
                                }
                            }
                    }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        ClayBottomBar(
            items = listOf(
                ClayNavItem(Icons.Default.List, I18n.s.navSessions, selected = true, onClick = {}),
                ClayNavItem(Icons.Default.SmartToy, I18n.s.navAI, selected = false, onClick = onOpenProviders),
                ClayNavItem(Icons.Default.Build, I18n.s.navCaps, selected = false, onClick = onOpenCapabilities),
                ClayNavItem(Icons.Default.Android, I18n.s.navBuild, selected = false, onClick = onOpenBuild),
                ClayNavItem(Icons.Default.Folder, "Desktop", selected = false, onClick = onOpenDesktop),
                ClayNavItem(Icons.Default.Terminal, I18n.s.terminalTitle, selected = false, onClick = onOpenTerminal),
                ClayNavItem(Icons.Default.Settings, I18n.s.navSettings, selected = false, onClick = onOpenSettings),
                ClayNavItem(Icons.Default.OpenInNew, I18n.s.arenaTitle, selected = false, onClick = {
                    ArenaLauncher.open(context)
                }),
            ),
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(I18n.s.renameSession) },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it },
                    label = { Text(I18n.s.name) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        val name = renameDraft.trim()
                        if (name.isEmpty()) {
                            runCatching { uiPrefs.clearTitle(target.id) }
                            titles = titles - target.id
                        } else {
                            runCatching { uiPrefs.setTitle(target.id, name.take(80)) }
                            titles = titles + (target.id to name.take(80))
                        }
                        renameTarget = null
                    }
                }) { Text(I18n.s.save) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text(I18n.s.cancel) }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(I18n.s.hideSession) },
            text = {
                Text(I18n.s.hideSessionBody)
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        runCatching { uiPrefs.setHidden(target.id, true) }
                        hidden = hidden + target.id
                        deleteTarget = null
                    }
                }) { Text(I18n.s.hide, color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text(I18n.s.cancel) }
            },
        )
    }
}
