package space.pitchstone.tether.client

import android.util.Log
import space.pitchstone.tether.WaLog
import space.pitchstone.tether.auth.AdvSignatures
import space.pitchstone.tether.auth.ClientPayloadFactory
import space.pitchstone.tether.auth.CredentialStore
import space.pitchstone.tether.auth.DeviceCredentials
import space.pitchstone.tether.auth.PairCodeCrypto
import space.pitchstone.tether.binary.Jid
import space.pitchstone.tether.binary.Node
import space.pitchstone.tether.binary.WaBinary
import space.pitchstone.tether.crypto.KeyPair25519
import space.pitchstone.tether.media.MediaKind
import space.pitchstone.tether.media.MediaUploader
import space.pitchstone.tether.net.OkHttpFrameTransport
import space.pitchstone.tether.noise.NoiseHandshake
import space.pitchstone.tether.noise.NoiseTransport
import space.pitchstone.tether.noise.WaCertVerifier
import space.pitchstone.tether.signal.LidDirectory
import space.pitchstone.tether.signal.MessageDecryptor
import space.pitchstone.tether.signal.WaSignalStore
import space.pitchstone.tether.store.ChatNames
import space.pitchstone.tether.store.KeyValueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okio.ByteString.Companion.toByteString
import org.whispersystems.libsignal.IdentityKey
import org.whispersystems.libsignal.SessionBuilder
import org.whispersystems.libsignal.SessionCipher
import org.whispersystems.libsignal.SignalProtocolAddress
import org.whispersystems.libsignal.ecc.Curve
import org.whispersystems.libsignal.protocol.CiphertextMessage
import org.whispersystems.libsignal.state.PreKeyBundle
import org.whispersystems.libsignal.util.KeyHelper
import org.whispersystems.libsignal.util.Medium
import space.pitchstone.tether.proto.gen.ADVDeviceIdentity
import space.pitchstone.tether.proto.gen.ADVEncryptionType
import space.pitchstone.tether.proto.gen.ADVSignedDeviceIdentity
import space.pitchstone.tether.proto.gen.ADVSignedDeviceIdentityHMAC
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Drives the WhatsApp multi-device connection: Noise handshake → read loop → node routing,
 * including the full QR pairing flow (`pair-device` → `pair-success`) and reconnect-to-login.
 * Faithful port of the relevant parts of whatsmeow's `client.go` + `pair.go`.
 *
 * Lifecycle:
 *  - Unpaired creds → registration handshake → server sends `pair-device` → we emit QR codes →
 *    user scans → `pair-success` → we verify/sign the device identity, persist, ACK, then the
 *    server disconnects and we reconnect with the login payload.
 *  - Paired creds → login handshake → `success`.
 */
internal class WAClient(
    private val credentialStore: CredentialStore,
    private val keyValueStore: KeyValueStore,
    private val listener: Listener,
    /** Shown in the user's WhatsApp Linked Devices list; only read when pairing. */
    private val deviceName: String,
    private val transportFactory: () -> OkHttpFrameTransport = { OkHttpFrameTransport() },
) {
    interface Listener {
        /** QR strings to render; rotate through them as earlier ones expire. */
        fun onQr(codes: List<String>)
        fun onPaired(jid: String)
        fun onLoggedIn()
        /** Decrypted incoming messages (DMs/groups). */
        suspend fun onMessage(messages: List<MessageDecryptor.Result>) {}
        fun onNode(node: Node) {}
        /** A group's subject, once a metadata query has answered. */
        fun onGroupSubject(chatJid: String, subject: String) {}
    }

    /**
     * Why a connection attempt ended. Returned rather than pushed through the listener so the
     * decision to reconnect belongs to the caller that owns the retry loop — a client that
     * reconnects itself from inside its own read loop nests a stack frame per attempt.
     */
    sealed interface Ended {
        /** Torn down deliberately ([logout]): stay down. */
        data object Closed : Ended

        /** The server's expected disconnect right after pairing: reconnect at once. */
        data object Reconnect : Ended

        /** No longer linked (401) — the companion was removed. Retrying cannot help. */
        data object Unlinked : Ended

        /**
         * Anything else. [wasConnected] separates a healthy session that dropped (retry promptly)
         * from never having got in at all (back off).
         */
        data class Dropped(val cause: Throwable?, val wasConnected: Boolean) : Ended
    }

    private lateinit var credentials: DeviceCredentials
    private var transport: OkHttpFrameTransport? = null
    private var noise: NoiseTransport? = null
    private var expectReconnect = false
    private var closing = false
    /** Reached `success` on this attempt — i.e. the drop is worth retrying quickly. */
    private var loggedIn = false
    /** Set by a stanza that already explains the end, so the read loop does not have to guess. */
    private var endReason: Ended? = null
    private var ownLid: String? = null
    private val rng = java.security.SecureRandom()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendMutex = Mutex()
    private var keepAliveJob: Job? = null

    /**
     * IQs we sent, by request id, so the matching response can be named in the log. Without this
     * an error reply to the pre-key upload is indistinguishable from silence — and no published
     * pre-keys means nobody can open a Signal session with us, so no message ever arrives.
     */
    private val lids = LidDirectory(keyValueStore)
    private val names = ChatNames(keyValueStore)

    /** Groups whose subject we have already asked for on this connection, to ask only once. */
    private val askedGroups = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private val pendingIqs = java.util.Collections.synchronizedMap(
        // Bounded: a response we never get (or never match) must not leak. Keepalive pings alone
        // would add an entry every KEEPALIVE_MS for the life of the connection.
        object : LinkedHashMap<String, String>(16, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > MAX_PENDING_IQS
        }
    )

    /** How many retry receipts we've sent per message id — see [sendRetryReceipt]. Bounded likewise. */
    private val retryCounts = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Int>(16, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>) = size > MAX_PENDING_IQS
        }
    )

    private val iqWaiters = ConcurrentHashMap<String, CompletableDeferred<Node>>()
    private val ackWaiters = ConcurrentHashMap<String, CompletableDeferred<Node>>()
    private val pairReadyDeferred = CompletableDeferred<Unit>()
    @Volatile
    private var mediaConnCache: MediaUploader.MediaConnInfo? = null
    private val mediaConnMutex = Mutex()

    private data class PendingPhoneLink(
        val jid: Jid,
        val ephemeralKeyPair: KeyPair25519,
        val rawCode: String,
        val pairingRef: ByteArray,
    )

    @Volatile
    private var pendingPhoneLink: PendingPhoneLink? = null

    fun isLoggedIn(): Boolean = loggedIn && !closing

    fun ownDeviceJid(): String? = credentialsOrNull()?.deviceJid

    suspend fun awaitPairReady(timeoutMs: Long = 15_000L) {
        withTimeout(timeoutMs) { pairReadyDeferred.await() }
    }

    suspend fun connect(): Ended {
        credentials = credentialStore.load() ?: DeviceCredentials.generate().also { credentialStore.save(it) }
        ClientPayloadFactory.refreshLatestVersion()

        val t = transportFactory().also { transport = it }
        t.connect()

        val payload = credentials.deviceJid?.let { jid ->
            val (user, device) = parseJid(jid)
            ClientPayloadFactory.login(user, device)
        } ?: ClientPayloadFactory.registration(credentials, deviceName)

        Log.i(TAG, "connecting (${if (credentials.deviceJid != null) "login" else "register"})")
        noise = NoiseHandshake(WaCertVerifier).perform(t, credentials.noiseKey, payload)
        Log.i(TAG, "handshake complete")
        startKeepAlive()
        return readLoop(t, noise!!)
    }

    private suspend fun readLoop(transport: OkHttpFrameTransport, noise: NoiseTransport): Ended {
        try {
            while (true) {
                val node = WaBinary.unmarshal(noise.decrypt(transport.receiveFrame()))
                route(node)
            }
        } catch (e: CancellationException) {
            keepAliveJob?.cancel()
            throw e
        } catch (e: Exception) {
            keepAliveJob?.cancel()
            // Every end arrives here as a failed read, whatever caused it: a clean channel close, a
            // stream:error 515, or the bare TLS close_notify an idle socket gets reaped with. What
            // it *means* is decided by the flags a stanza set on the way past, not by the exception.
            Log.w(TAG, "read loop ended (closing=$closing expectReconnect=$expectReconnect): ${e.message}")
            return when {
                closing -> Ended.Closed.also { Log.i(TAG, "socket closed by logout") }
                endReason != null -> endReason!!
                expectReconnect -> Ended.Reconnect
                else -> Ended.Dropped(if (e is ClosedReceiveChannelException) null else e, loggedIn)
            }
        }
    }

    private suspend fun route(node: Node) {
        Log.d(TAG, "recv <${node.tag}>")
        // Any stanza can be the one that reveals a LID's phone number, so harvest before routing.
        runCatching { lids.record(node) }
        when (node.tag) {
            "iq" -> handleIq(node)
            "success" -> {
                // Our LID: the account's privacy identifier. Incoming stanzas are increasingly
                // addressed by LID rather than phone number, so without this our own fan-out
                // messages read as arriving from a stranger.
                ownLid = node.jidAttr("lid")?.user ?: node.attr("lid")?.substringBefore('@')?.substringBefore(':')
                Log.i(TAG, "success — logged in (lid=${WaLog.maskId(ownLid)})")
                // Our own LID/number pairing is never spelled out by a `*_pn` attribute — our own
                // stanzas carry `sender_pn=null` — so seed it from what login already told us.
                // Without it our primary device keeps two Signal sessions (one per addressing)
                // and burns pre-keys it cannot then find.
                val ownPn = credentials.deviceJid?.substringBefore('@')?.substringBefore(':')
                if (ownLid != null && ownPn != null) lids.record(ownLid!!, ownPn, "login")
                loggedIn = true
                runCatching { uploadPreKeysIfNeeded() }
                runCatching { sendActive() }
                listener.onLoggedIn()
            }
            "message" -> handleMessage(node)
            // The server pushes these after login (device/identity/account sync). It waits for our
            // <ack> before it finishes linking, so acking is required to get past "Logging in…".
            "receipt" -> sendAck(node)
            "ack" -> {
                val ackId = node.attr("id")
                if (ackId != null) ackWaiters.remove(ackId)?.complete(node)
            }
            "notification" -> handleNotification(node)
            "call" -> sendAck(node)
            "failure" -> {
                val reason = node.attr("reason")
                Log.w(TAG, "failure node: ${node.attrs}")
                // Previously this only reported: the read loop carried on afterwards, so the socket
                // stayed half-alive with the caller already told it was gone.
                endReason = endedFor(reason, "stream failure")
                transport?.close()
            }
            "stream:error" -> handleStreamError(node)
            else -> {
                // No listener implements onNode, so without this line these vanish entirely —
                // <ib> (offline flush), <presence>, <chatstate> and anything new the server adds.
                Log.i(TAG, "unhandled <${node.tag}> children=${node.children().map { it.tag }}")
                listener.onNode(node)
            }
        }
    }

    /**
     * `<notification type="encrypt">` is the server telling us the one-time pre-key pool is running
     * low. Republishing keeps new contacts able to open a session with this device; ignoring it
     * means incoming messages quietly stop once the initial [PREKEY_BATCH] is consumed.
     */
    private suspend fun handleNotification(node: Node) {
        sendAck(node)
        val nType = node.attr("type")
        if (nType == "link_code_companion_reg" || node.child("link_code_companion_reg") != null) {
            // Launch off readLoop so sendIq("companion_finish") does not deadlock waiting on readLoop!
            scope.launch {
                runCatching { handleCodePairNotification(node) }
                    .onFailure { Log.w(TAG, "code pair notification failed: ${it.message}", it) }
            }
            return
        }
        if (nType != "encrypt") return
        Log.i(TAG, "server requested more pre-keys; republishing")
        keyValueStore.delete(META_NS, KEY_PREKEYS_UPLOADED)
        runCatching { uploadPreKeysIfNeeded() }
            .onFailure { Log.w(TAG, "pre-key republish failed", it) }
    }

    /**
     * Acknowledge a server stanza (whatsmeow `sendAck`): `<ack class=<tag> id=… to=<from> …/>`.
     * Post-link the primary device blocks on these acks, so without them pairing hangs at
     * "Logging in…".
     */
    private suspend fun sendAck(node: Node) {
        val attrs = buildMap<String, Any?> {
            put("class", node.tag)
            node.attrs["id"]?.let { put("id", it) }
            node.attrs["from"]?.let { put("to", it) }
            node.attrs["participant"]?.let { put("participant", it) }
            node.attrs["recipient"]?.let { put("recipient", it) }
            if (node.tag != "message") node.attrs["type"]?.let { put("type", it) }
        }
        runCatching { sendNode(Node("ack", attrs)) }
            .onFailure { Log.w(TAG, "ack failed for <${node.tag}>", it) }
    }

    /**
     * Stream errors (whatsmeow `handleStreamError`). The important one for pairing is `515`:
     * immediately after `pair-success` the server tears down the registration stream and asks us
     * to reconnect — now with the saved login credentials. Treating 515 as fatal is exactly why a
     * freshly scanned QR would pair on the phone but never finish logging in on-device. We close
     * the current socket and let the read loop's [ClosedReceiveChannelException] path reconnect.
     */
    private fun handleStreamError(node: Node) {
        val code = node.attr("code")
        if (code == "515") {
            expectReconnect = true
        } else {
            endReason = endedFor(code, "stream error")
        }
        transport?.close()
    }

    /**
     * 401 means the primary device removed this companion from its Linked devices list. The
     * credentials are dead, so reconnecting would spin forever against a server that will keep
     * refusing — everything else is worth another attempt.
     */
    private fun endedFor(code: String?, label: String): Ended =
        if (code == "401") Ended.Unlinked
        else Ended.Dropped(IllegalStateException("$label${code?.let { ": $it" }.orEmpty()}"), loggedIn)

    private suspend fun handleMessage(node: Node) {
        val encTypes = node.childrenWithTag("enc").map { it.attr("type") ?: "?" }
        val msgId = node.attr("id")
        if (msgId == null) {
            Log.w(TAG, "msg without id enc=$encTypes — cannot ack or dedupe")
            return
        }
        Log.i(
            TAG,
            "msg id=$msgId from=${WaLog.maskId(node.attrs["from"]?.toString())} " +
                "type=${node.attr("type")} category=${node.attr("category")} " +
                "offline=${node.attr("offline")} enc=$encTypes",
        )
        sendAck(node)

        if (keyValueStore.get(SEEN_NS, msgId) != null) {
            Log.i(TAG, "msg id=$msgId duplicate, skipping")
            return
        }

        // A message id is only burned once we have actually delivered content from it. WhatsApp
        // announces an incoming message with a metadata-only <message> (no <enc> at all) and sends
        // the encrypted copy a beat later under the SAME id, so treating "nothing to decrypt" as
        // handled would dedupe the real message away — and marking a failed decrypt as seen would
        // make it unrecoverable even after the underlying fault is fixed.
        if (encTypes.isEmpty()) {
            Log.i(TAG, "msg id=$msgId has no enc parts (children=${node.children().map { it.tag }}); awaiting the encrypted copy")
        }

        var failed = false
        var delivered = false
        try {
            val batch = decryptor().decrypt(node)
            batch.failures.forEach { failure ->
                failed = true
                // A missing-pre-key failure on a pkmsg is either genuine batch exhaustion (expect
                // remaining count near 0) or a duplicate delivery of an already-consumed session
                // bootstrap (remaining count still high) — the count is the only way to tell them
                // apart after the fact.
                val remaining = if (failure.encType == "pkmsg") {
                    ", pre-keys remaining=${keyValueStore.keys(KeyValueStore.NS_PREKEY).size}"
                } else ""
                Log.w(TAG, "msg id=$msgId ${failure.encType} decrypt FAILED$remaining — left unseen for retry", failure.cause)
            }
            if (batch.results.isNotEmpty()) {
                Log.i(
                    TAG,
                    "msg id=$msgId decrypted ${batch.results.size} part(s): " +
                        "${batch.results.map { MessageDecryptor.kindOf(it.message) }}",
                )
                delivered = true
                listener.onMessage(batch.results)
            } else if (!failed && encTypes.isNotEmpty()) {
                Log.w(TAG, "msg id=$msgId yielded 0 parts (enc=$encTypes)")
            }
        } catch (e: Exception) {
            failed = true
            Log.w(TAG, "msg id=$msgId decrypt aborted (enc=$encTypes) — left unseen for retry", e)
        }

        if (delivered && !failed) keyValueStore.put(SEEN_NS, msgId, byteArrayOf(1))

        val from = node.jidAttr("from") ?: return
        val participant = node.jidAttr("participant")
        if (from.isGroup) runCatching { requestGroupSubject(from) }
        if (failed) {
            // A normal delivery receipt would tell the sender "got it, all good" for a message we
            // couldn't actually read — and without a retry receipt, a sender whose cached session
            // for us has gone stale never learns to refresh, so every future message repeats the
            // same failure forever.
            sendRetryReceipt(msgId, from, participant, node.attr("t"))
        } else {
            sendDeliveryReceipt(msgId, from, participant)
        }
    }

    private fun decryptor() = MessageDecryptor(
        WaSignalStore(credentials, keyValueStore),
        ownUser = credentials.deviceJid?.substringBefore('@')?.substringBefore(':'),
        ownLid = ownLid,
        lids = lids,
        names = names,
    )

    private suspend fun sendDeliveryReceipt(msgId: String, chat: Jid, participant: Jid?) {
        // Pass the JIDs themselves, not their text: the encoder packs a Jid into the binary JID
        // form the server expects, while a String would be sent as an opaque token. It also keeps
        // LID-addressed chats correct now that the decoder reports their real `@lid` server.
        val attrs = buildMap<String, Any?> {
            put("to", chat)
            put("id", msgId)
            put("type", "delivery")
            put("t", (System.currentTimeMillis() / 1000).toString())
            if (participant != null) put("participant", participant)
        }
        runCatching { sendNode(Node("receipt", attrs)) }
    }

    /**
     * Ask the sender to resend a message we failed to decrypt (whatsmeow `sendRetryReceipt`).
     * A confirmed real-world case this covers: the sender's cached session for this device
     * references a one-time pre-key we've already consumed and deleted — every message it builds
     * with that stale reference fails the same way, and without a retry receipt the sender has no
     * signal that anything is wrong, so it never refreshes. The first attempt just asks for a
     * resend, which is usually enough (the sender re-fetches our current — since our fix, always
     * fresh — bundle from the server). From the second attempt on we also embed our current
     * identity/signed-prekey/one fresh one-time pre-key directly in the receipt (`<keys>`), in
     * case the sender's own bundle cache doesn't get invalidated by the request alone.
     */
    private suspend fun sendRetryReceipt(msgId: String, from: Jid, participant: Jid?, originalT: String?) {
        val count = (retryCounts[msgId] ?: 0) + 1
        retryCounts[msgId] = count

        val children = mutableListOf(
            Node(
                "retry",
                mapOf(
                    "count" to count.toString(),
                    "id" to msgId,
                    "t" to (originalT ?: (System.currentTimeMillis() / 1000).toString()),
                    "v" to "1",
                ),
            ),
            Node("registration", content = be32(credentials.registrationId)),
        )
        if (count >= 2) {
            runCatching { keysNode() }
                .onSuccess { children += it }
                .onFailure { Log.w(TAG, "retry: failed to attach a fresh keys bundle for msg id=$msgId", it) }
        }

        val attrs = buildMap<String, Any?> {
            put("to", from)
            put("id", msgId)
            put("type", "retry")
            if (participant != null) put("participant", participant)
        }
        runCatching { sendNode(Node("receipt", attrs, children)) }
            .onSuccess { Log.i(TAG, "sent retry receipt (count=$count) for msg id=$msgId") }
            .onFailure { Log.w(TAG, "retry receipt failed for msg id=$msgId", it) }
    }

    /**
     * One fresh, never-before-issued one-time pre-key plus our identity/signed-prekey, shaped like
     * the `<key>`/`<skey>` nodes in [uploadPreKeysIfNeeded] — bundled into a retry receipt so the
     * sender can rebuild a session immediately rather than waiting on a separate bundle fetch.
     */
    private suspend fun keysNode(): Node {
        val id = nextPreKeyId()
        val record = KeyHelper.generatePreKeys(id, 1).first()
        WaSignalStore(credentials, keyValueStore).storePreKey(record.id, record)
        keyValueStore.put(META_NS, KEY_NEXT_PREKEY_ID, be32(wrapPreKeyId(id + 1)))

        val pub = record.keyPair.publicKey.serialize().copyOfRange(1, 33)
        return Node(
            "keys",
            content = listOf(
                Node("type", content = byteArrayOf(0x05)),
                Node("identity", content = credentials.identityKey.publicKey),
                Node(
                    "key",
                    content = listOf(
                        Node("id", content = be32(record.id).copyOfRange(1, 4)),
                        Node("value", content = pub),
                    ),
                ),
                Node(
                    "skey",
                    content = listOf(
                        Node("id", content = be32(credentials.signedPreKey.keyId).copyOfRange(1, 4)),
                        Node("value", content = credentials.signedPreKey.keyPair.publicKey),
                        Node("signature", content = credentials.signedPreKey.signature),
                    ),
                ),
            ),
        )
    }

    /**
     * Ask for a group's subject, once per group per connection.
     *
     * Fired rather than awaited: the reply arrives on the read loop like any other stanza, and
     * blocking message delivery on a metadata round-trip would stall every other message behind it.
     * Messages seen before the answer land with no chat name and are back-filled via
     * [Listener.onGroupSubject].
     */
    private suspend fun requestGroupSubject(group: Jid) {
        val key = group.toString()
        if (names.groupSubject(group) != null || !askedGroups.add(key)) return
        sendNode(
            Node(
                "iq",
                mapOf(
                    "to" to group,
                    "type" to "get",
                    "xmlns" to "w:g2",
                    "id" to trackedId(LABEL_GROUP_INFO),
                ),
                listOf(Node("query", mapOf("request" to "interactive"))),
            )
        )
    }

    /** `<iq from="…@g.us"><group subject="…">` — the answer to [requestGroupSubject]. */
    private fun handleGroupInfo(node: Node) {
        val group = node.jidAttr("from") ?: return
        val subject = node.child("group")?.attr("subject")
        if (subject.isNullOrEmpty()) {
            Log.i(TAG, "group ${group.user} returned no subject")
            return
        }
        Log.i(TAG, "group ${group.user} subject=$subject")
        names.recordGroupSubject(group, subject)
        listener.onGroupSubject(group.toString(), subject)
    }

    private suspend fun handleIq(node: Node) {
        val id = node.attr("id")
        if (id != null) {
            iqWaiters.remove(id)?.let { waiter ->
                waiter.complete(node)
                return
            }
        }
        val label = id?.let { pendingIqs.remove(it) }
        if (label == LABEL_GROUP_INFO && node.attr("type") != "error") {
            handleGroupInfo(node)
            return
        }
        if (label != null) {
            val error = node.child("error")
            when {
                node.attr("type") == "error" || error != null ->
                    Log.w(TAG, "iq $label ERROR ${error?.attrs ?: node.attrs}")
                // Keepalive replies land every KEEPALIVE_MS; only their failures are interesting.
                label == LABEL_PING -> Log.d(TAG, "iq $label result")
                else -> Log.i(TAG, "iq $label result")
            }
            return
        }

        val children = node.children()
        if (children.size != 1 || node.attr("from") != Jid.DEFAULT_USER_SERVER) {
            Log.i(TAG, "unmatched iq ${node.attrs} children=${children.map { it.tag }}")
            return
        }
        when (children[0].tag) {
            "pair-device" -> handlePairDevice(node)
            "pair-success" -> handlePairSuccess(node)
            else -> Log.i(TAG, "unhandled iq <${children[0].tag}> ${node.attrs}")
        }
    }

    /**
     * Unlink this device and tear the connection down deliberately. Mirrors whatsmeow's `Logout`:
     * ask the server to remove the companion (so it disappears from the primary's Linked devices
     * list) before closing. Best-effort — a dead socket must not block the caller's local wipe.
     */
    suspend fun logout() {
        val jid = credentialsOrNull()?.deviceJid
        if (jid != null) {
            runCatching {
                sendNode(
                    Node(
                        "iq",
                        mapOf("to" to SERVER_JID, "type" to "set", "xmlns" to "md", "id" to randomId()),
                        listOf(
                            Node(
                                "remove-companion-device",
                                mapOf("jid" to Jid.parse(jid), "reason" to "user_initiated"),
                            ),
                        ),
                    )
                )
                Log.i(TAG, "sent remove-companion-device for ${WaLog.maskId(jid)}")
            }.onFailure { Log.w(TAG, "unlink request failed (closing anyway): ${it.message}") }
        }
        closing = true
        keepAliveJob?.cancel()
        transport?.close()
        scope.cancel()
    }

    /** Closes the transport cleanly WITHOUT unlinking the paired companion device. */
    fun disconnect() {
        closing = true
        keepAliveJob?.cancel()
        runCatching { transport?.close() }
        scope.cancel()
    }

    private fun credentialsOrNull(): DeviceCredentials? =
        if (::credentials.isInitialized) credentials else null

    private suspend fun handlePairDevice(node: Node) {
        // Acknowledge the request.
        sendNode(
            Node(
                "iq",
                mapOf("to" to node.attrs["from"], "id" to node.attrs["id"], "type" to "result"),
            )
        )
        val refs = node.child("pair-device")?.childrenWithTag("ref").orEmpty()
        val codes = refs.mapNotNull { it.contentBytes()?.let(::makeQrData) }
        Log.i(TAG, "pair-device: ${codes.size} QR refs")
        pairReadyDeferred.complete(Unit)
        listener.onQr(codes)
    }

    /** Sends an IQ and awaits the server's matching `<iq>` response. */
    private suspend fun sendIq(
        namespace: String,
        type: String,
        to: Jid = SERVER_JID,
        content: List<Node>,
        timeoutMs: Long = 20_000L,
    ): Node {
        val id = randomId()
        val deferred = CompletableDeferred<Node>()
        iqWaiters[id] = deferred
        try {
            sendNode(Node("iq", mapOf("id" to id, "xmlns" to namespace, "type" to type, "to" to to), content))
            val resp = withTimeout(timeoutMs) { deferred.await() }
            if (resp.attr("type") == "error") {
                val errNode = resp.child("error")
                val code = errNode?.attr("code") ?: "?"
                val text = errNode?.attr("text") ?: "IQ error"
                error("WhatsApp rejected $namespace ($code: $text)")
            }
            return resp
        } finally {
            iqWaiters.remove(id)
        }
    }

    /**
     * Requests an 8-character WhatsApp Multi-Device pairing code (`XXXX-XXXX`) for [phoneNumber]
     * (exact port of whatsmeow `PairPhone`).
     */
    suspend fun pairPhone(phoneNumber: String): String {
        val cleanPhone = PairCodeCrypto.sanitizePhone(phoneNumber)
        val hello = PairCodeCrypto.generateCompanionHello()
        val jid = Jid(user = cleanPhone, server = Jid.DEFAULT_USER_SERVER)

        val resp = sendIq(
            namespace = "md",
            type = "set",
            content = listOf(
                Node(
                    "link_code_companion_reg",
                    mapOf(
                        "jid" to jid,
                        "stage" to "companion_hello",
                        "should_show_push_notification" to "true",
                    ),
                    listOf(
                        Node("link_code_pairing_wrapped_companion_ephemeral_pub", content = hello.wrappedEphemeralPub),
                        Node("companion_server_auth_key_pub", content = credentials.noiseKey.publicKey),
                        Node("companion_platform_id", content = "1"), // Chrome
                        Node("companion_platform_display", content = "Chrome (Linux)"),
                        Node("link_code_pairing_nonce", content = byteArrayOf(0)),
                    ),
                )
            ),
        )

        val refBytes = resp.child("link_code_companion_reg")?.child("link_code_pairing_ref")?.contentBytes()
            ?: error("WhatsApp did not return a pairing reference. Double-check your country code and phone number.")

        pendingPhoneLink = PendingPhoneLink(
            jid = jid,
            ephemeralKeyPair = hello.ephemeralKeyPair,
            rawCode = hello.rawCode,
            pairingRef = refBytes,
        )
        Log.i(TAG, "pairPhone code generated for ${WaLog.maskId(cleanPhone)}")
        return hello.formattedCode
    }

    private suspend fun handleCodePairNotification(parentNode: Node) {
        val linkNode = parentNode.child("link_code_companion_reg") ?: return
        val pending = pendingPhoneLink ?: error("received link_code_companion_reg without pending pairing")

        val refBytes = linkNode.child("link_code_pairing_ref")?.contentBytes()
            ?: error("missing link_code_pairing_ref")
        if (!refBytes.contentEquals(pending.pairingRef)) {
            error("pairing ref mismatch")
        }
        val wrappedPrimaryPub = linkNode.child("link_code_pairing_wrapped_primary_ephemeral_pub")?.contentBytes()
            ?: error("missing wrapped primary ephemeral pub")
        val primaryIdentityPub = linkNode.child("primary_identity_pub")?.contentBytes()
            ?: error("missing primary_identity_pub")

        val finish = PairCodeCrypto.computeCompanionFinish(
            rawCode = pending.rawCode,
            companionEphemeralPriv = pending.ephemeralKeyPair.privateKey,
            companionIdentityKey = credentials.identityKey,
            wrappedPrimaryEphemeralPub = wrappedPrimaryPub,
            primaryIdentityPub = primaryIdentityPub,
        )

        // Update advSecretKey BEFORE sending companion_finish so pair-success verifies HMAC!
        credentials = credentials.copy(advSecretKey = finish.advSecretKey)
        credentialStore.save(credentials)

        sendIq(
            namespace = "md",
            type = "set",
            content = listOf(
                Node(
                    "link_code_companion_reg",
                    mapOf("jid" to pending.jid, "stage" to "companion_finish"),
                    listOf(
                        Node("link_code_pairing_wrapped_key_bundle", content = finish.wrappedKeyBundle),
                        Node("companion_identity_public", content = credentials.identityKey.publicKey),
                        Node("link_code_pairing_ref", content = refBytes),
                    ),
                )
            ),
        )
        Log.i(TAG, "companion_finish sent; awaiting pair-success")
    }

    private suspend fun getMediaConn(force: Boolean = false): MediaUploader.MediaConnInfo = mediaConnMutex.withLock {
        val cached = mediaConnCache
        if (!force && cached != null && System.currentTimeMillis() < cached.expiresAtMs - 30_000L) {
            return@withLock cached
        }
        val resp = sendIq(namespace = "w:m", type = "set", content = listOf(Node("media_conn")))
        val mc = resp.child("media_conn") ?: error("media_conn missing in response")
        val auth = mc.attr("auth") ?: error("media_conn missing auth")
        val ttlSec = mc.attr("ttl")?.toLongOrNull() ?: 300L
        val hosts = mc.childrenWithTag("host").mapNotNull { it.attr("hostname") }
        require(hosts.isNotEmpty()) { "No upload hosts in media_conn" }
        MediaUploader.MediaConnInfo(auth, hosts, System.currentTimeMillis() + ttlSec * 1000L).also {
            mediaConnCache = it
        }
    }

    private suspend fun getUserDevices(users: List<Jid>): List<Jid> {
        val ownFull = credentials.deviceJid ?: error("Not linked")
        val (ownUserNum, ownDevId) = parseJid(ownFull)
        val ownUserStr = ownUserNum.toString()

        val uniqueUsers = users.map { Jid(it.user, it.server) }.distinct()
        val sid = "${System.currentTimeMillis() / 1000}-${rng.nextInt(100000)}-1"
        val resp = sendIq(
            namespace = "usync",
            type = "get",
            content = listOf(
                Node(
                    "usync",
                    mapOf("sid" to sid, "mode" to "query", "last" to "true", "index" to "0", "context" to "message"),
                    listOf(
                        Node("query", content = listOf(Node("devices", mapOf("version" to "2")))),
                        Node("list", content = uniqueUsers.map { Node("user", mapOf("jid" to it)) }),
                    ),
                )
            ),
        )

        val out = mutableListOf<Jid>()
        val listNode = resp.child("usync")?.child("list")
        for (userNode in listNode?.childrenWithTag("user").orEmpty()) {
            val baseJid = userNode.jidAttr("jid") ?: continue
            val devNodes = userNode.child("devices")?.child("device-list")?.childrenWithTag("device").orEmpty()
            for (d in devNodes) {
                val devId = d.attr("id")?.toIntOrNull() ?: continue
                if (baseJid.user == ownUserStr && devId == ownDevId) continue // never send to our own companion device
                out.add(Jid(user = baseJid.user, server = baseJid.server, device = devId))
            }
        }
        if (out.isEmpty()) {
            // Fallback to primary device (device 0) of each requested user
            for (u in uniqueUsers) {
                if (!(u.user == ownUserStr && ownDevId == 0)) {
                    out.add(Jid(u.user, u.server, 0))
                }
            }
        }
        return out.distinct()
    }

    private suspend fun fetchPreKeys(devices: List<Jid>): Map<Jid, PreKeyBundle> {
        if (devices.isEmpty()) return emptyMap()
        val resp = sendIq(
            namespace = "encrypt",
            type = "get",
            content = listOf(
                Node(
                    "key",
                    content = devices.map { Node("user", mapOf("jid" to it, "reason" to "identity")) },
                )
            ),
        )
        val out = mutableMapOf<Jid, PreKeyBundle>()
        val listNode = resp.child("list") ?: return out
        for (userNode in listNode.childrenWithTag("user")) {
            val jid = userNode.jidAttr("jid") ?: continue
            if (userNode.child("error") != null) continue
            runCatching { parsePreKeyBundle(jid.device, userNode) }
                .onSuccess { out[jid] = it }
                .onFailure { Log.w(TAG, "Failed parsing prekey bundle for $jid: ${it.message}") }
        }
        return out
    }

    private fun parsePreKeyBundle(deviceId: Int, userNode: Node): PreKeyBundle {
        val regBytes = userNode.child("registration")?.contentBytes()
            ?: error("missing registration")
        require(regBytes.size == 4) { "invalid registration length" }
        val regId = fromBe32(regBytes)

        val keysNode = userNode.child("keys") ?: userNode
        val identRaw = keysNode.child("identity")?.contentBytes() ?: error("missing identity")
        require(identRaw.size == 32) { "invalid identity length" }
        val identityKey = IdentityKey(Curve.decodePoint(byteArrayOf(0x05) + identRaw, 0))

        val skeyNode = keysNode.child("skey") ?: error("missing skey")
        val skeyIdBytes = skeyNode.child("id")?.contentBytes() ?: error("missing skey id")
        val skeyVal = skeyNode.child("value")?.contentBytes() ?: error("missing skey value")
        val skeySig = skeyNode.child("signature")?.contentBytes() ?: error("missing skey signature")
        val signedPreKeyId = be24(skeyIdBytes)
        val signedPreKeyPub = Curve.decodePoint(byteArrayOf(0x05) + skeyVal, 0)

        val keyNode = keysNode.child("key")
        val preKeyId: Int
        val preKeyPub = if (keyNode != null) {
            val kId = keyNode.child("id")?.contentBytes() ?: error("missing key id")
            val kVal = keyNode.child("value")?.contentBytes() ?: error("missing key value")
            preKeyId = be24(kId)
            Curve.decodePoint(byteArrayOf(0x05) + kVal, 0)
        } else {
            preKeyId = -1
            null
        }

        return PreKeyBundle(
            regId,
            deviceId,
            preKeyId,
            preKeyPub,
            signedPreKeyId,
            signedPreKeyPub,
            skeySig,
            identityKey,
        )
    }

    private fun be24(bytes: ByteArray): Int = when (bytes.size) {
        3 -> ((bytes[0].toInt() and 0xFF) shl 16) or ((bytes[1].toInt() and 0xFF) shl 8) or (bytes[2].toInt() and 0xFF)
        4 -> fromBe32(bytes)
        else -> bytes.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
    }

    /**
     * Uploads animated WebP + Opus OGG audio to WhatsApp MMS and sends a real tap-to-play
     * E2E encrypted WhatsApp Audio Sticker (`134 -> 1 -> 26 -> [StickerMessage + 26: AudioMessage]`)
     * to Self Chat (`target = "self"`) or any phone number / JID!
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
        check(isLoggedIn()) { "WhatsApp is not connected yet. Link with your 8-digit code first." }
        val ownFull = credentials.deviceJid ?: error("WhatsApp credentials missing")
        val (ownUserNum, _) = parseJid(ownFull)
        val ownUserJid = Jid(ownUserNum.toString(), Jid.DEFAULT_USER_SERVER)

        val targetJid = when {
            target.isBlank() || target.equals("self", true) -> ownUserJid
            target.contains("@") -> Jid.parse(target).let { Jid(it.user, it.server) }
            else -> Jid(PairCodeCrypto.sanitizePhone(target), Jid.DEFAULT_USER_SERVER)
        }
        require(!targetJid.isGroup) { "Send to Self Chat (You) or a phone number first, then forward to groups in WhatsApp." }

        val conn = getMediaConn()
        val (uploadedSticker, uploadedAudio) = coroutineScope {
            val sJob = async(Dispatchers.IO) { MediaUploader.upload(webpBytes, MediaKind.STICKER, conn) }
            val aJob = if (oggBytes != null && oggBytes.isNotEmpty()) {
                async(Dispatchers.IO) { MediaUploader.upload(oggBytes, MediaKind.AUDIO, conn) }
            } else null
            sJob.await() to aJob?.await()
        }

        val rawMsgBytes = AudioStickerProto.buildTopLevelStickerMessage(
            sticker = uploadedSticker,
            audio = uploadedAudio,
            audioSeconds = maxOf(1, audioSeconds),
            width = width,
            height = height,
            isAnimated = isAnimated,
        )
        val dsmBytes = AudioStickerProto.wrapDeviceSentMessage(targetJid.toString(), rawMsgBytes)

        val participants = listOf(targetJid, ownUserJid).distinct()
        val allDevices = getUserDevices(participants)
        val signalStore = WaSignalStore(credentials, keyValueStore)

        val missingSessionDevices = allDevices.filter { dev ->
            !signalStore.containsSession(SignalProtocolAddress(dev.user, dev.device))
        }
        if (missingSessionDevices.isNotEmpty()) {
            val bundles = fetchPreKeys(missingSessionDevices)
            for ((dev, bundle) in bundles) {
                val addr = SignalProtocolAddress(dev.user, dev.device)
                SessionBuilder(signalStore, addr).process(bundle)
            }
        }

        var includeDeviceIdentity = false
        val toNodes = mutableListOf<Node>()
        for (dev in allDevices) {
            val addr = SignalProtocolAddress(dev.user, dev.device)
            if (!signalStore.containsSession(addr)) continue
            val isOwnDevice = dev.user == ownUserJid.user
            val plaintext = if (isOwnDevice) dsmBytes else rawMsgBytes
            val cipher = SessionCipher(signalStore, addr)
            val encrypted = cipher.encrypt(AudioStickerProto.padMessage(plaintext))
            val encType = if (encrypted.type == CiphertextMessage.PREKEY_TYPE) {
                includeDeviceIdentity = true
                "pkmsg"
            } else {
                "msg"
            }
            toNodes.add(
                Node(
                    "to",
                    mapOf("jid" to dev),
                    listOf(
                        Node(
                            "enc",
                            mapOf("v" to "2", "type" to encType, "mediatype" to "sticker"),
                            encrypted.serialize(),
                        )
                    ),
                )
            )
        }
        check(toNodes.isNotEmpty()) { "Could not establish Signal encryption session with WhatsApp device." }

        val msgId = "3EB0" + buildString { repeat(18) { append(HEX[rng.nextInt(HEX.length)].uppercaseChar()) } }
        val msgChildren = mutableListOf<Node>(Node("participants", content = toNodes))
        if (includeDeviceIdentity) {
            credentials.accountSignedDeviceIdentity?.let { idBytes ->
                msgChildren.add(Node("device-identity", content = idBytes))
            }
        }

        val ackDeferred = CompletableDeferred<Node>()
        ackWaiters[msgId] = ackDeferred
        try {
            sendNode(
                Node(
                    "message",
                    mapOf("id" to msgId, "to" to targetJid, "type" to "media"),
                    msgChildren,
                )
            )
            // Wait up to 12 seconds for WhatsApp server ACK
            runCatching { withTimeout(12_000L) { ackDeferred.await() } }
        } finally {
            ackWaiters.remove(msgId)
        }
        Log.i(TAG, "Audio sticker sent id=$msgId to=${WaLog.maskId(targetJid.toString())} devices=${toNodes.size} hasAudio=${uploadedAudio != null}")
        return msgId
    }

    /** QR payload (whatsmeow `makeQRData`): url#ref,noisePub,identityPub,advSecret,clientType. */
    private fun makeQrData(ref: ByteArray): String {
        val enc = Base64.getEncoder()
        val refStr = String(ref, Charsets.UTF_8)
        val noisePub = enc.encodeToString(credentials.noiseKey.publicKey)
        val identityPub = enc.encodeToString(credentials.identityKey.publicKey)
        val adv = enc.encodeToString(credentials.advSecretKey)
        // clientType "9" = OtherWebClient. If scanning fails on some WA versions, the older
        // Baileys format is the bare "ref,noisePub,identityPub,adv" without the URL/clientType.
        return "https://wa.me/settings/linked_devices#$refStr,$noisePub,$identityPub,$adv,9"
    }

    private suspend fun handlePairSuccess(node: Node) {
        val reqId = node.attrs["id"] as? String ?: return
        val pairSuccess = node.child("pair-success") ?: return
        val deviceIdentityBytes = pairSuccess.child("device-identity")?.contentBytes()
            ?: return sendPairError(reqId, 500, "internal-error")
        val jid = pairSuccess.child("device")?.jidAttr("jid")?.toString().orEmpty()
        val businessName = pairSuccess.child("biz")?.attr("name")

        Log.i(TAG, "pair-success jid=${WaLog.maskId(jid)}")
        try {
            handlePair(deviceIdentityBytes, reqId, jid, businessName)
            Log.i(TAG, "paired & signed; awaiting reconnect for login")
            listener.onPaired(jid)
        } catch (e: Exception) {
            // End the attempt rather than carrying on half-paired; a redial issues a fresh QR.
            Log.w(TAG, "pairing failed", e)
            endReason = Ended.Dropped(e, wasConnected = false)
            transport?.close()
        }
    }

    private suspend fun handlePair(deviceIdentityBytes: ByteArray, reqId: String, jid: String, businessName: String?) {
        val container = ADVSignedDeviceIdentityHMAC.ADAPTER.decode(deviceIdentityBytes)
        if (!AdvSignatures.verifyHmac(container, credentials.advSecretKey)) {
            sendPairError(reqId, 401, "hmac-mismatch")
            error("ADV HMAC mismatch")
        }
        val identity = ADVSignedDeviceIdentity.ADAPTER.decode(container.details!!.toByteArray())
        val details = ADVDeviceIdentity.ADAPTER.decode(identity.details!!.toByteArray())
        val hosted = details.deviceType == ADVEncryptionType.HOSTED

        if (!AdvSignatures.verifyAccountSignature(identity, credentials.identityKey.publicKey, hosted)) {
            sendPairError(reqId, 401, "signature-mismatch")
            error("ADV account signature mismatch")
        }

        val deviceSig = AdvSignatures.deviceSignature(
            identity, credentials.identityKey.publicKey, credentials.identityKey.privateKey, hosted,
        )
        val fullySigned = identity.copy(deviceSignature = deviceSig.toByteString())
        val selfSigned = fullySigned.copy(accountSignatureKey = null) // stripped for the reply

        // Persist the paired credentials.
        credentials = credentials.copy(
            deviceJid = jid,
            accountSignedDeviceIdentity = fullySigned.encode(),
            pushName = businessName,
        )
        credentialStore.save(credentials)

        // The server disconnects after this; we'll reconnect with the login payload.
        expectReconnect = true
        sendNode(
            Node(
                "iq",
                mapOf("to" to SERVER_JID, "type" to "result", "id" to reqId),
                listOf(
                    Node(
                        "pair-device-sign",
                        content = listOf(
                            Node(
                                "device-identity",
                                mapOf("key-index" to (details.keyIndex ?: 0)),
                                selfSigned.encode(),
                            ),
                        ),
                    ),
                ),
            )
        )
    }

    private suspend fun sendPairError(id: String, code: Int, text: String) {
        sendNode(
            Node(
                "iq",
                mapOf("to" to SERVER_JID, "type" to "error", "id" to id),
                listOf(Node("error", mapOf("code" to code, "text" to text))),
            )
        )
    }

    private suspend fun sendNode(node: Node) {
        val t = transport ?: error("not connected")
        val n = noise ?: error("handshake not complete")
        // Serialize sends: the Noise cipher uses a per-message nonce counter, so the keepalive
        // pinger and the read loop's receipts/acks must not encrypt concurrently.
        sendMutex.withLock {
            t.sendFrame(n.encrypt(WaBinary.marshal(node)))
        }
    }

    /**
     * WhatsApp closes idle sockets, so mirror whatsmeow's keepalive: an `<iq xmlns="w:p"><ping/>`
     * every [KEEPALIVE_MS]. Without it the server drops the connection while the user is switching
     * to their phone to scan, which shows up as a TLS close (SSLV3_ALERT_CLOSE_NOTIFY).
     */
    private fun startKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = scope.launch {
            while (isActive) {
                delay(KEEPALIVE_MS)
                runCatching { sendPing() }
            }
        }
    }

    private suspend fun sendPing() {
        sendNode(
            Node(
                "iq",
                mapOf("to" to SERVER_JID, "type" to "get", "xmlns" to "w:p", "id" to trackedId(LABEL_PING)),
                listOf(Node("ping")),
            )
        )
    }

    /** A fresh request id, remembered so [handleIq] can name the response it belongs to. */
    private fun trackedId(label: String): String = randomId().also { pendingIqs[it] = label }

    /**
     * whatsmeow's `SetPassive(false)`, sent right after `success`. Without it the freshly linked
     * device never announces itself as active, so the primary device stays stuck on "Logging in…".
     */
    private suspend fun sendActive() {
        sendNode(
            Node(
                "iq",
                mapOf("to" to SERVER_JID, "type" to "set", "xmlns" to "passive", "id" to trackedId(LABEL_ACTIVE)),
                listOf(Node("active")),
            )
        )
    }

    /**
     * After login, publish one-time pre-keys so contacts can start Signal sessions with us.
     * Called both on first login and again whenever the server asks for a top-up
     * ([handleNotification]) — each call MUST mint ids that have never been issued before.
     * One-time pre-keys are deleted the instant they're consumed (that's the whole point of
     * "one-time"), so regenerating the same id range on a top-up would silently overwrite a
     * still-outstanding, not-yet-used key: a sender holding a cached bundle for that id would
     * then decrypt with the wrong keypair. [nextPreKeyId] persists across calls specifically to
     * rule that out.
     */
    private suspend fun uploadPreKeysIfNeeded() {
        if (keyValueStore.get(META_NS, KEY_PREKEYS_UPLOADED) != null) return
        val store = WaSignalStore(credentials, keyValueStore)
        val startId = nextPreKeyId()
        val preKeys = KeyHelper.generatePreKeys(startId, PREKEY_BATCH)
        preKeys.forEach { store.storePreKey(it.id, it) }
        keyValueStore.put(META_NS, KEY_NEXT_PREKEY_ID, be32(wrapPreKeyId(startId + PREKEY_BATCH)))
        Log.i(TAG, "publishing pre-keys $startId..${startId + PREKEY_BATCH - 1}")

        val listNodes = preKeys.map { record ->
            // libsignal serializes public keys as 0x05||pub; the wire format wants the raw 32 bytes.
            val pub = record.keyPair.publicKey.serialize().copyOfRange(1, 33)
            Node(
                "key",
                content = listOf(
                    Node("id", content = be32(record.id).copyOfRange(1, 4)),
                    Node("value", content = pub),
                ),
            )
        }
        val signedNode = Node(
            "skey",
            content = listOf(
                Node("id", content = be32(credentials.signedPreKey.keyId).copyOfRange(1, 4)),
                Node("value", content = credentials.signedPreKey.keyPair.publicKey),
                Node("signature", content = credentials.signedPreKey.signature),
            ),
        )

        sendNode(
            Node(
                "iq",
                mapOf("to" to SERVER_JID, "type" to "set", "xmlns" to "encrypt", "id" to trackedId(LABEL_PREKEYS)),
                listOf(
                    Node("registration", content = be32(credentials.registrationId)),
                    Node("type", content = byteArrayOf(0x05)),
                    Node("identity", content = credentials.identityKey.publicKey),
                    Node("list", content = listNodes),
                    signedNode,
                ),
            )
        )
        keyValueStore.put(META_NS, KEY_PREKEYS_UPLOADED, byteArrayOf(1))
    }

    private fun be32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte(),
    )

    private fun fromBe32(bytes: ByteArray): Int =
        ((bytes[0].toInt() and 0xFF) shl 24) or ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)

    /** The next never-before-issued pre-key id. 1 on a device's very first upload. */
    private fun nextPreKeyId(): Int = keyValueStore.get(META_NS, KEY_NEXT_PREKEY_ID)?.let(::fromBe32) ?: 1

    /** Pre-key ids are libsignal `Medium` values (24-bit); wrap rather than overflow. Id 0 is
     *  reserved by convention, so wrapping lands back on 1, not 0. */
    private fun wrapPreKeyId(id: Int): Int = if (id >= Medium.MAX_VALUE) 1 else id

    private fun randomId(): String = buildString { repeat(16) { append(HEX[rng.nextInt(HEX.length)]) } }

    /** Parse "user[:device]@server" → (user, device). */
    private fun parseJid(jid: String): Pair<Long, Int> {
        val local = jid.substringBefore('@')
        val user = local.substringBefore(':').substringBefore('_').toLongOrNull() ?: 0L
        val device = local.substringAfter(':', "0").toIntOrNull() ?: 0
        return user to device
    }

    private companion object {
        val SERVER_JID = Jid(user = "", server = Jid.DEFAULT_USER_SERVER)
        const val META_NS = "wa_meta"
        const val KEY_PREKEYS_UPLOADED = "prekeys_uploaded"
        const val KEY_NEXT_PREKEY_ID = "next_prekey_id"
        const val PREKEY_BATCH = 30
        const val HEX = "0123456789abcdef"
        const val SEEN_NS = "wa_seen"
        const val LABEL_PING = "ping"
        const val LABEL_ACTIVE = "active"
        const val LABEL_PREKEYS = "prekey-upload"
        const val LABEL_GROUP_INFO = "group-info"
        const val KEEPALIVE_MS = 20_000L
        const val MAX_PENDING_IQS = 32
        val TAG: String get() = WaLog.tag
    }
}
