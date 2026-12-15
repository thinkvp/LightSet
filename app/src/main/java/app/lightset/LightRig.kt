package app.lightset

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.util.Log
import app.lightset.ble.GattClient
import app.lightset.ble.Im150
import app.lightset.ble.NanliteProtocol
import app.lightset.color.LightSetting
import app.lightset.mesh.LightModel
import app.lightset.mesh.MeshNode
import app.lightset.mesh.MeshStore
import app.lightset.mesh.NanliteMeshLink
import app.lightset.mesh.Provisioner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

class LightSetApp : Application() {
    val rig by lazy { LightRig(this) }
    val im150 by lazy { Im150(this) }
}

/**
 * The app's lights. One Bluetooth connection to any reachable light (its mesh proxy)
 * carries messages to all of them by address. Each light's state is owned here and
 * sent whole on every change, because the lights re-apply their stored values
 * (which reset on reconnect) whenever any one setting changes.
 */
@SuppressLint("MissingPermission")
class LightRig(private val app: Application) {
    enum class Status { OFFLINE, CONNECTING, ONLINE }

    /**
     * No connection into the network could be made (Bluetooth off, no light answering).
     * Deliberately not an IllegalStateException, which [send] takes to mean a connection
     * that was up has died and is worth one reconnect.
     */
    class LinkUnavailable(message: String, cause: Throwable? = null) : Exception(message, cause)
    enum class Mode { CCT, HSI }

    /**
     * What the app has a light set to. Brightness is null until the user sets it. While
     * [on] is false the light is sent 0% but keeps its brightness for turning back on.
     */
    data class LightState(
        val brightness: Int?,
        val cct: Int,
        val gm: Int,
        val mode: Mode = Mode.CCT,
        val hue: Int = 0,
        val sat: Int = 100,
        val on: Boolean = true,
    ) {
        /** Brightness actually sent to the light. */
        val output: Int? get() = if (on) brightness else 0
    }

    val mesh = MeshStore(app)
    private val lock = Mutex()
    private val prefs = app.getSharedPreferences("rig", android.content.Context.MODE_PRIVATE)
    private var link: NanliteMeshLink? = null
    private var proxyAddress: String? = prefs.getString(KEY_PROXY, null)

    /** The light whose connection just dropped (likely switched off); tried last. */
    private var droppedAddress: String? = null

    /** Wakes [keepConnected] as soon as the connection drops. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private val _log = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val log: SharedFlow<String> = _log

    private val _nodes = MutableStateFlow(mesh.nodes())
    val nodes: StateFlow<List<MeshNode>> = _nodes

    private val _status = MutableStateFlow(Status.OFFLINE)
    /** Whether the app has a Bluetooth connection into the network. */
    val status: StateFlow<Status> = _status

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    private val _reachable = MutableStateFlow<Set<Int>>(emptySet())
    /** Lights that answered recently, by unicast address. */
    val reachable: StateFlow<Set<Int>> = _reachable

    private val _states = MutableStateFlow(_nodes.value.associate { it.unicast to loadState(it.unicast) })
    val states: StateFlow<Map<Int, LightState>> = _states

    /** Mode each light was last switched to over this connection; missing = unknown. */
    private val sentMode = HashMap<Int, Mode>()

    val connected: Boolean get() = link?.connected == true

    private val _connectAllowed = MutableStateFlow(false)
    /**
     * False until the user agrees to connect after the app starts, since connecting can
     * put lights set up by hand back to the app's settings. Connecting for any other
     * reason (retry, a control change, adding a light) counts as agreeing.
     */
    val connectAllowed: StateFlow<Boolean> = _connectAllowed

    /** Ping (or reconnect) on the next pass of [keepConnected] instead of waiting. */
    @Volatile private var checkNow = false

    fun node(unicast: Int): MeshNode? = _nodes.value.firstOrNull { it.unicast == unicast }
    fun state(unicast: Int): LightState = _states.value[unicast] ?: loadState(unicast)

    private fun log(line: String) {
        Log.d("LightSetBle", line)
        _log.tryEmit(line)
    }

    // --- Connection ------------------------------------------------------------

    /**
     * Keeps a connection into the network while the app is in the foreground and checks
     * which lights answer, so each shows online/offline. Cancel to stop.
     */
    suspend fun keepConnected() {
        var lastPing = 0L
        while (true) {
            val now = checkNow
            checkNow = false
            if (!connected && _status.value != Status.CONNECTING) connectQuietly()
            if (connected && (now || System.currentTimeMillis() - lastPing > PING_INTERVAL_MS)) {
                pingAll()
                lastPing = System.currentTimeMillis()
            }
            withTimeoutOrNull(if (connected) 2000L else 6000L) { wake.receive() }
        }
    }

    fun allowConnect() {
        _connectAllowed.value = true
    }

    /**
     * Has [keepConnected] connect, or check the lights, straight away rather than on
     * its next timed pass (e.g. on opening the Lights tab).
     */
    fun refresh() {
        checkNow = true
        wake.trySend(Unit)
    }

    /** The refresh button: agrees to connect if not yet, and connects or checks the lights now. */
    fun connectNow() {
        allowConnect()
        refresh()
    }

    suspend fun reconnect() = connectQuietly()

    /** Connects if it can; a failure is left in [lastError] for the UI. */
    private suspend fun connectQuietly() {
        try {
            link()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Already in lastError.
        }
    }

    /**
     * The connection into the network, made now if there isn't one.
     * @throws LinkUnavailable if it can't be made.
     */
    suspend fun link(): NanliteMeshLink = lock.withLock {
        _connectAllowed.value = true
        link?.let { l ->
            if (l.connected) return@withLock l
            log("Reconnecting…")
            l.close()
            link = null
        }
        _status.value = Status.CONNECTING
        try {
            connectLocked()
        } finally {
            // Cancelled part way (e.g. the app went to the background while scanning):
            // don't stay "connecting", or keepConnected would never try again.
            if (_status.value == Status.CONNECTING) _status.value = Status.OFFLINE
        }
    }

    private suspend fun connectLocked(): NanliteMeshLink {
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        val problem = when {
            adapter == null -> "No Bluetooth"
            !adapter.isEnabled -> "Bluetooth is off"
            _nodes.value.isEmpty() -> "No lights added yet"
            else -> null
        }
        if (adapter == null || problem != null) {
            _status.value = Status.OFFLINE
            _lastError.value = problem
            throw LinkUnavailable(problem ?: "No Bluetooth")
        }
        // Lights that are switched on advertise the proxy service: try those first
        // (nearest first, the last one used ahead), then the rest, and the one that
        // just dropped last of all.
        val seen = scanProxies(_nodes.value.map { it.address }.toSet())
        val candidates = _nodes.value.map { it.address }.distinct()
            .sortedWith(compareBy<String> { it == droppedAddress }
                .thenBy { it !in seen }
                .thenBy { it != proxyAddress }
                .thenByDescending { seen[it] ?: Int.MIN_VALUE })
        if (seen.isNotEmpty()) log("Advertising: ${seen.entries.joinToString { "${it.key} ${it.value} dBm" }}")
        var failure: Throwable? = null
        for (address in candidates) {
            var mine: NanliteMeshLink? = null
            val l = NanliteMeshLink(app, mesh.netKey, mesh.ivIndex, mesh.ourAddress, DEFAULT_KEYS, ::log,
                nextSeq = mesh.sequence::next,
                onDisconnect = {
                    // Only the connection in use: a late callback from one that was tried and
                    // dropped mustn't mark a working one offline.
                    if (link === mine) {
                        _status.value = Status.OFFLINE
                        _reachable.value = emptySet()
                        droppedAddress = address
                        wake.trySend(Unit)
                    }
                },
                deviceKeys = { u -> deviceKey(u) })
            mine = l
            try {
                // The full wait even for a light the short scan missed: one that's on can
                // still take several seconds to connect, and giving up early on it made
                // connecting slower, not faster.
                l.connect(adapter.getRemoteDevice(address))
                link = l
                sentMode.clear()
                droppedAddress = null
                proxyAddress = address
                prefs.edit().putString(KEY_PROXY, address).apply()
                _nodes.value.firstOrNull { it.address == address }?.let { n -> _reachable.update { it + n.unicast } }
                _status.value = Status.ONLINE
                _lastError.value = null
                return l
            } catch (e: CancellationException) {
                // The app went to the background, or the caller was stopped: don't go on to the next light.
                l.close()
                throw e
            } catch (e: Exception) {
                l.close()
                failure = e
            }
        }
        _status.value = Status.OFFLINE
        val message = if (failure is GattClient.ConnectTimeout) {
            if (candidates.size == 1) "Light not found — is it on?" else "No lights found — are they on?"
        } else failure?.message ?: "Couldn't connect"
        _lastError.value = message
        throw LinkUnavailable(message, failure)
    }

    /**
     * Scans briefly for our lights' proxy adverts. Returns address → RSSI; stops early
     * once every light has been seen. Empty if scanning isn't possible.
     */
    private suspend fun scanProxies(addresses: Set<String>): Map<String, Int> {
        val scanner = app.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
            ?: return emptyMap()
        val seen = ConcurrentHashMap<String, Int>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val a = result.device.address
                if (a in addresses) seen[a] = result.rssi
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(PROXY_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        if (runCatching { scanner.startScan(listOf(filter), settings, callback) }.isFailure) return emptyMap()
        try {
            withTimeoutOrNull(SCAN_MS) {
                while (seen.size < addresses.size) delay(100)
            }
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
        return seen.toMap()
    }

    fun disconnect() {
        link?.close()
        link = null
        _status.value = Status.OFFLINE
        _reachable.value = emptySet()
    }

    /**
     * Checks which lights answer; those are reachable. If the light we're connected
     * through doesn't answer, the connection is dead without Android having noticed
     * (common after the app was in the background), so it's dropped to reconnect.
     */
    suspend fun pingAll() {
        val l = link ?: return
        val ok = mutableSetOf<Int>()
        val proxy = _nodes.value.firstOrNull { it.address == proxyAddress }
        // A light that's off costs the full wait for its answer, so the ones that answered
        // last time go first, and each light shows as online as soon as it answers rather
        // than when every light has been tried.
        val before = _reachable.value
        val rest = _nodes.value.filter { it != proxy }.sortedBy { it.unicast !in before }
        for (n in listOfNotNull(proxy) + rest) {
            // Lights we added answer Config Default TTL Get (device key); not every
            // model answers Nanlite reads (the PavoTube acts on writes but stays silent).
            val dk = deviceKey(n.unicast)
            val reply = try {
                withTimeoutOrNull(5000) {
                    if (dk != null) l.configRequest(n.unicast, dk, byteArrayOf(0x80.toByte(), 0x0C), byteArrayOf(0x80.toByte(), 0x0E))
                    else l.read(n.unicast, NanliteProtocol.Param.CCT.id)
                }
            } catch (e: CancellationException) {
                // Stopped part way (the app went to the background): that's not the light failing to answer.
                throw e
            } catch (e: Exception) {
                null
            }
            if (reply != null) {
                ok += n.unicast
                if (link === l) _reachable.update { it + n.unicast }
            } else if (n == proxy && dk != null) {
                log("${n.name} isn't answering; reconnecting")
                if (link === l) disconnect()
                wake.trySend(Unit)
                return
            }
        }
        _nodes.value.firstOrNull { it.address == proxyAddress }?.let { ok += it.unicast }
        // Not if the connection changed meanwhile: these answers were over the old one.
        if (link === l) _reachable.value = ok
    }

    // --- Adding and removing lights -----------------------------------------------

    /** Joins a light that's waiting to join (Bluetooth reset) to our network. */
    suspend fun addLight(device: BluetoothDevice, name: String, progress: (String) -> Unit): MeshNode {
        val unicast = mesh.nextUnicast()
        val result = Provisioner(app, ::log).provision(device, mesh.netKey, mesh.ivIndex, unicast, progress)
        // A light with several elements takes that many addresses in a row.
        mesh.reserve(unicast + result.elements - 1)
        // Start from defaults, not whatever an earlier light at this address was left on.
        forgetState(unicast)
        val node = MeshNode(
            unicast = unicast,
            name = name,
            model = LightModel.fromName(name),
            address = device.address,
            deviceKey = result.deviceKey.joinToString("") { "%02x".format(it) },
        )
        // The same light joining again (after a Bluetooth reset) replaces its old entry.
        val replaced = _nodes.value.filter { it.address == node.address }
        val list = _nodes.value - replaced.toSet() + node
        mesh.save(list)
        _nodes.value = list
        replaced.forEach { forgetState(it.unicast) }
        _states.update { it - replaced.map { n -> n.unicast }.toSet() + (unicast to loadState(unicast)) }
        log("Added ${node.name} at %04x".format(unicast))
        // Give it a moment to restart as a network member, then set it up for control.
        progress("Setting up…")
        delay(2500)
        try {
            progress(configure(unicast))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            progress("Set-up: ${e.message}")
        }
        return node
    }

    private fun deviceKey(unicast: Int): ByteArray? = node(unicast)?.deviceKey?.let { h ->
        ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /**
     * Sets a light up for control: installs the shared app key and links it to the
     * Nanlite vendor model, using the light's device key. Some firmware does this by
     * itself after joining; this makes sure. Returns a one-line summary.
     */
    suspend fun configure(unicast: Int): String {
        val dk = checkNotNull(deviceKey(unicast)) { "No device key for this light (it was added by another app)" }
        val l = link()
        val comp = l.configRequest(unicast, dk, byteArrayOf(0x80.toByte(), 0x08, 0x00), byteArrayOf(0x02))
            ?: return "Light didn't answer — is it in range of ${node(unicast)?.name ?: "it"}?"
        log("Composition: ${comp.joinToString("") { "%02x".format(it) }}")
        val addKey = byteArrayOf(0x00, 0x00, 0x00, 0x00) + NanliteMeshLink.NANLITE_DEFAULT_APP_KEY
        val keyStatus = l.configRequest(unicast, dk, addKey, byteArrayOf(0x80.toByte(), 0x03))?.get(0)?.toInt()
        val bind = byteArrayOf(0x80.toByte(), 0x3D, unicast.toByte(), (unicast ushr 8).toByte(), 0x00, 0x00, 0x11, 0x11, 0x11, 0x11)
        val bindStatus = l.configRequest(unicast, dk, bind, byteArrayOf(0x80.toByte(), 0x3E))?.get(0)?.toInt()
        // Have the vendor model send its replies/status to us, for firmware that only
        // answers via publication. Publish to our address with app key 0, TTL 5.
        val me = mesh.ourAddress
        val pub = byteArrayOf(
            0x03, unicast.toByte(), (unicast ushr 8).toByte(),
            me.toByte(), (me ushr 8).toByte(),
            0x00, 0x00, 0x05, 0x00, 0x00,
            0x11, 0x11, 0x11, 0x11,
        )
        val pubStatus = l.configRequest(unicast, dk, pub, byteArrayOf(0x80.toByte(), 0x19))?.get(0)?.toInt()
        val summary = "App key: ${statusName(keyStatus)}; vendor model bind: ${statusName(bindStatus)}; " +
            "replies to app: ${statusName(pubStatus)}"
        log(summary)
        pingAll()
        return summary
    }

    private fun statusName(code: Int?) = when (code) {
        null -> "no reply"
        0x00 -> "OK"
        0x02 -> "invalid model"
        0x03 -> "invalid app key index"
        0x04 -> "invalid net key index"
        0x06 -> "already set (different key)"
        else -> "status %02x".format(code)
    }

    fun updateNode(node: MeshNode) {
        val list = _nodes.value.map { if (it.unicast == node.unicast) node else it }
        mesh.save(list)
        _nodes.value = list
    }

    /** Forgets a light. It stays in the network until its Bluetooth is reset. */
    fun removeLight(unicast: Int) {
        val list = _nodes.value.filterNot { it.unicast == unicast }
        mesh.save(list)
        _nodes.value = list
        _states.update { it - unicast }
        forgetState(unicast)
    }

    /** Drops what's stored for an address, so nothing of one light carries over to another. */
    private fun forgetState(unicast: Int) {
        sentMode.remove(unicast)
        prefs.edit().apply {
            for (k in listOf("b", "cct", "gm", "mode", "hue", "sat", "on")) remove("${k}_$unicast")
        }.apply()
    }

    /** Puts the lights in this order (by address); any not listed keep their place at the end. */
    fun reorder(unicasts: List<Int>) {
        val byId = _nodes.value.associateBy { it.unicast }
        val list = unicasts.mapNotNull { byId[it] } + _nodes.value.filter { it.unicast !in unicasts }
        mesh.save(list)
        _nodes.value = list
    }

    // --- Settings --------------------------------------------------------------

    /** Sets brightness, turning the light on if it was off. */
    suspend fun setBrightness(unicast: Int, percent: Int) =
        send(unicast, state(unicast).copy(brightness = percent.coerceIn(0, 100), on = true))

    /** Turns a light off (0%) or back on at its remembered settings. */
    suspend fun setOn(unicast: Int, on: Boolean) = send(unicast, state(unicast).copy(on = on))

    suspend fun set(unicast: Int, s: LightState) = send(unicast, s)

    /** Sends CCT and G/M (switching to CCT mode), keeping the user's brightness. */
    suspend fun apply(unicast: Int, setting: LightSetting) =
        send(unicast, state(unicast).copy(mode = Mode.CCT, cct = setting.cct, gm = setting.gm))

    /** Turns a light to 0% (for an ambient-only reading) without forgetting its brightness. */
    suspend fun lightOff(unicast: Int) = send(unicast, state(unicast).copy(on = false), remember = false)

    /** Re-sends the remembered state, e.g. after [lightOff]. */
    suspend fun restore(unicast: Int) = send(unicast, state(unicast))

    /** Diagnostics: one parameter alone, without touching the remembered state. */
    suspend fun writeOnly(unicast: Int, param: NanliteProtocol.Param, value: Int) =
        link().write(unicast, param.id, value and 0xFFFF, 0)

    private suspend fun send(unicast: Int, s: LightState, remember: Boolean = true) {
        try {
            write(unicast, s)
        } catch (e: CancellationException) {
            // Stopped part way (a task's Stop button, leaving the tab). A CancellationException
            // is an IllegalStateException too, so without this it would count as a dead link below.
            throw e
        } catch (e: IllegalStateException) {
            // Link died mid-send: reconnect once and resend the whole state.
            log("Send failed (${e.message}); reconnecting")
            disconnect()
            write(unicast, s)
        }
        if (!remember) return
        _states.update { it + (unicast to s) }
        prefs.edit()
            .putInt("b_$unicast", s.brightness ?: -1)
            .putInt("cct_$unicast", s.cct)
            .putInt("gm_$unicast", s.gm)
            .putString("mode_$unicast", s.mode.name)
            .putInt("hue_$unicast", s.hue)
            .putInt("sat_$unicast", s.sat)
            .putBoolean("on_$unicast", s.on)
            .apply()
    }

    private suspend fun write(dst: Int, s: LightState) {
        val l = link()
        if (s.mode == Mode.HSI) {
            // Colour needs the extended set_mode packet: separate hue/sat writes
            // don't switch the light out of CCT mode.
            l.sendExtended(dst) { seq ->
                NanliteProtocol.setMode(seq, s.output ?: 50, NanliteProtocol.MODE_HSI, 0x01,
                    NanliteProtocol.hsiParams(s.hue.coerceIn(0, 359), s.sat.coerceIn(0, 100)))
            }
            sentMode[dst] = Mode.HSI
            return
        }
        if (sentMode[dst] != Mode.CCT) {
            // Switch to CCT mode first (from colour, or unknown after reconnecting).
            l.sendExtended(dst) { seq ->
                NanliteProtocol.setMode(seq, s.output ?: 50, NanliteProtocol.MODE_CCT, 0x02,
                    NanliteProtocol.cctParams(s.cct, s.gm))
            }
            sentMode[dst] = Mode.CCT
            delay(WRITE_GAP_MS)
        }
        // G/M goes last: a later brightness or CCT write was observed to leave the
        // light's G/M unchanged even after a G/M write. Spaced so none get dropped.
        s.output?.let {
            l.write(dst, NanliteProtocol.Param.BRIGHTNESS.id, it, 0)
            delay(WRITE_GAP_MS)
        }
        l.write(dst, NanliteProtocol.Param.CCT.id, s.cct, 0)
        delay(WRITE_GAP_MS)
        l.write(dst, NanliteProtocol.Param.GM.id, s.gm and 0xFFFF, 0)
    }

    private fun loadState(unicast: Int): LightState {
        // The single-light build stored the 60C's state under *_60c keys.
        if (unicast == 0x0002 && !prefs.contains("cct_2") && prefs.contains("cct_60c")) {
            return LightState(
                brightness = prefs.getInt("brightness_60c", -1).takeIf { it >= 0 },
                cct = prefs.getInt("cct_60c", 5600),
                gm = prefs.getInt("gm_60c", 0),
                mode = runCatching { Mode.valueOf(prefs.getString("mode_60c", null) ?: "CCT") }.getOrDefault(Mode.CCT),
                hue = prefs.getInt("hue_60c", 0),
                sat = prefs.getInt("sat_60c", 100),
            )
        }
        return LightState(
            brightness = prefs.getInt("b_$unicast", -1).takeIf { it >= 0 },
            cct = prefs.getInt("cct_$unicast", 5600),
            gm = prefs.getInt("gm_$unicast", 0),
            mode = runCatching { Mode.valueOf(prefs.getString("mode_$unicast", null) ?: "CCT") }.getOrDefault(Mode.CCT),
            hue = prefs.getInt("hue_$unicast", 0),
            sat = prefs.getInt("sat_$unicast", 100),
            on = prefs.getBoolean("on_$unicast", true),
        )
    }

    private companion object {
        const val KEY_PROXY = "proxy_address"
        const val WRITE_GAP_MS = 60L
        const val PING_INTERVAL_MS = 10_000L
        const val SCAN_MS = 1500L
        const val PROXY_UUID = "00001828-0000-1000-8000-00805f9b34fb"
        val DEFAULT_KEYS = linkedMapOf("default" to NanliteMeshLink.NANLITE_DEFAULT_APP_KEY)
    }
}
