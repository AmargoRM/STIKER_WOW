package space.pitchstone.tether.session

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import space.pitchstone.tether.WaLog
import space.pitchstone.tether.binary.ChatType
import space.pitchstone.tether.client.WAClient
import space.pitchstone.tether.signal.MessageDecryptor

/**
 * High-level public facade managing SoundSticker's native pure-Kotlin WhatsApp Multi-Device
 * WebSocket connection (zero WebView!), 8-digit phone-number pairing, auto-reconnect,
 * and direct tap-to-play E2E Audio Sticker sending.
 */
class NativeWaEngine(private val context: Context) {

    private val store = SqliteWaStore(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connMutex = Mutex()

    @Volatile private var client: WAClient? = null
    @Volatile private var loopJob: Job? = null
    @Volatile private var state: String = "unlinked" // unlinked | connecting | pairing | connected
    @Volatile private var activePairingCode: String? = null
    @Volatile private var pairedPhone: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var connectedSignal: CompletableDeferred<Unit>? = null

    init {
        WaLog.tag = "SoundStickerWA"
        scope.launch {
            val saved = store.load()
            if (saved?.deviceJid != null) {
                pairedPhone = saved.deviceJid.substringBefore('@').substringBefore(':')
                startConnectionLoop()
            }
        }
    }

    fun getStatusJson(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("state", state)
        put("connected", state == "connected" && client?.isLoggedIn() == true)
        put("phone", pairedPhone ?: JSONObject.NULL)
        put("pairingCode", activePairingCode ?: JSONObject.NULL)
        put("error", lastError ?: JSONObject.NULL)
    }

    fun getRecentChatsJson(): JSONObject {
        val arr = JSONArray()
        for (c in store.recentChats(25)) {
            if (c.isGroup) continue // Direct 1:1 chats & Self Chat
            arr.put(
                JSONObject().apply {
                    put("id", c.jid)
                    put("name", c.name)
                    put("isGroup", c.isGroup)
                }
            )
        }
        return JSONObject().apply {
            put("ok", true)
            put("chats", arr)
        }
    }

    private fun startConnectionLoop() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            var backoffMs = 1500L
            while (isActive) {
                val creds = store.load()
                val alreadyPaired = creds?.deviceJid != null
                state = if (alreadyPaired) "connecting" else "pairing"
                lastError = null

                val wa = WAClient(
                    credentialStore = store,
                    keyValueStore = store,
                    deviceName = "Sticker WOW",
                    listener = object : WAClient.Listener {
                        override fun onQr(codes: List<String>) {
                            if (state != "connected") state = "pairing"
                        }

                        override fun onPaired(jid: String) {
                            pairedPhone = jid.substringBefore('@').substringBefore(':')
                            activePairingCode = null
                            state = "connecting"
                            Log.i(WaLog.tag, "Paired cleanly (${WaLog.maskId(pairedPhone)}) — reconnecting to log in")
                        }

                        override fun onLoggedIn() {
                            val jid = client?.ownDeviceJid()
                            if (jid != null) pairedPhone = jid.substringBefore('@').substringBefore(':')
                            activePairingCode = null
                            lastError = null
                            state = "connected"
                            connectedSignal?.complete(Unit)
                            Log.i(WaLog.tag, "Native WhatsApp Audio engine CONNECTED (${WaLog.maskId(pairedPhone)})")
                        }

                        override suspend fun onMessage(messages: List<MessageDecryptor.Result>) {
                            for (m in messages) {
                                if (m.chatType == ChatType.DIRECT && !m.chat.isLid) {
                                    val label = m.senderName ?: m.senderPhone ?: m.chat.user
                                    store.recordChat(m.chat.toString(), label, isGroup = false)
                                }
                            }
                        }
                    },
                )
                client = wa

                val ended = try {
                    wa.connect()
                } catch (e: Exception) {
                    WAClient.Ended.Dropped(e, wasConnected = false)
                }

                when (ended) {
                    is WAClient.Ended.Closed -> {
                        state = "unlinked"
                        break
                    }
                    is WAClient.Ended.Reconnect -> {
                        // Normal 515 reconnect immediately after pairing!
                        backoffMs = 1000L
                        delay(300L)
                    }
                    is WAClient.Ended.Unlinked -> {
                        Log.w(WaLog.tag, "Companion was unlinked (401) — clearing local session")
                        store.clear()
                        store.clearAll()
                        pairedPhone = null
                        activePairingCode = null
                        state = "unlinked"
                        lastError = "Se desvinculó de WhatsApp. Volvé a vincular con tu número."
                        break
                    }
                    is WAClient.Ended.Dropped -> {
                        if (ended.wasConnected) backoffMs = 1500L
                        val stillPaired = store.load()?.deviceJid != null
                        if (!stillPaired) {
                            // Unpaired socket timed out before code entry; stop spinning until user asks again
                            activePairingCode = null
                            state = "unlinked"
                            lastError = ended.cause?.message ?: "Se acabó el tiempo. Pedí un código nuevo."
                            break
                        }
                        state = "connecting"
                        delay(backoffMs)
                        backoffMs = minOf(backoffMs * 2, 15_000L)
                    }
                }
            }
        }
    }

    /**
     * Connects a fresh native WhatsApp socket (no WebView!), requests an 8-digit pairing code
     * for [phoneNumber], and keeps the connection alive in the background while the user enters
     * the code inside WhatsApp.
     */
    suspend fun requestPairingCode(phoneNumber: String): String = connMutex.withLock {
        // Clear any stale half-paired credentials before requesting a fresh code
        loopJob?.cancel()
        loopJob = null
        runCatching { client?.disconnect() }
        client = null
        store.clear()
        store.clearAll()
        pairedPhone = null
        activePairingCode = null
        lastError = null

        startConnectionLoop()

        // Wait for WAClient to be created & receive server pair-device readiness
        val readyClient = withTimeout(18_000L) {
            while (client == null) delay(50L)
            val c = client!!
            c.awaitPairReady(15_000L)
            c
        }

        val code = readyClient.pairPhone(phoneNumber)
        activePairingCode = code
        state = "pairing"
        return code
    }

    /**
     * Sends a real tap-to-play E2E encrypted WhatsApp Audio Sticker (WebP + Opus OGG)
     * straight to Self Chat ("self") or any phone number!
     */
    suspend fun sendAudioSticker(
        target: String,
        webpBytes: ByteArray,
        oggBytes: ByteArray?,
        audioSeconds: Int,
        width: Int = 512,
        height: Int = 512,
        isAnimated: Boolean = true,
    ): String {
        val creds = store.load()
        if (creds?.deviceJid == null) {
            error("WhatsApp is not linked yet. Enter your phone number to get a 1-time 8-digit code.")
        }
        if (client?.isLoggedIn() != true) {
            val sig = CompletableDeferred<Unit>()
            connectedSignal = sig
            startConnectionLoop()
            withTimeout(20_000L) {
                if (client?.isLoggedIn() != true) sig.await()
            }
        }
        val active = client ?: error("WhatsApp socket unavailable")
        return active.sendAudioSticker(
            target = target,
            webpBytes = webpBytes,
            oggBytes = oggBytes,
            audioSeconds = audioSeconds,
            width = width,
            height = height,
            isAnimated = isAnimated,
        )
    }

    suspend fun logout() = connMutex.withLock {
        loopJob?.cancel()
        loopJob = null
        runCatching { client?.logout() }
        client = null
        store.clear()
        store.clearAll()
        pairedPhone = null
        activePairingCode = null
        lastError = null
        state = "unlinked"
    }

    fun shutdown() {
        loopJob?.cancel()
        runCatching { client?.disconnect() }
        client = null
    }
}
