package space.pitchstone.tether.auth

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.toByteString
import space.pitchstone.tether.WaLog
import space.pitchstone.tether.crypto.Curve25519
import space.pitchstone.tether.proto.gen.ClientPayload
import space.pitchstone.tether.proto.gen.DeviceProps
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Builds the WAProto `ClientPayload` sent (encrypted) as the final Noise handshake message —
 * a registration payload when first pairing, or a login payload on subsequent connects.
 * Automatically fetches the live `client_revision` from `web.whatsapp.com/sw.js` so WhatsApp
 * never rejects the connection with `405 Client Outdated`.
 */
internal object ClientPayloadFactory {

    private const val CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"
    private val SW_REV_RE = Regex("""client_revision\\?":\s*(\d{8,11})""")
    private val WPP_VER_RE = Regex("""2\.3000\.(\d{8,11})""")

    private const val MAX_VERSION_BODY_BYTES = 1024 * 1024L

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** Current WhatsApp web client version (auto-refreshed live from web.whatsapp.com/sw.js). */
    @Volatile
    var WA_VERSION = intArrayOf(2, 3000, 1056670190)
        private set

    @Volatile
    private var lastFetchedMs = 0L

    fun refreshLatestVersion(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && lastFetchedMs > 0L && now - lastFetchedMs < 6L * 60L * 60L * 1000L) return
        val rev = fetchFromSwJs() ?: fetchFromWppJson()
        if (rev != null && rev >= 1000000000) {
            WA_VERSION = intArrayOf(2, 3000, rev)
            lastFetchedMs = now
            Log.i(WaLog.tag, "Using live WhatsApp Web version 2.3000.$rev")
        }
    }

    private fun fetchFromSwJs(): Int? = runCatching {
        val req = Request.Builder()
            .url("https://web.whatsapp.com/sw.js")
            .header("User-Agent", CHROME_UA)
            .header("Sec-Fetch-Site", "same-origin")
            .header("Sec-Fetch-Mode", "no-cors")
            .header("Sec-Fetch-Dest", "script")
            .get()
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return@use null
            val body = res.peekBody(MAX_VERSION_BODY_BYTES).string()
            SW_REV_RE.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
    }.getOrNull()

    private fun fetchFromWppJson(): Int? = runCatching {
        val req = Request.Builder()
            .url("https://raw.githubusercontent.com/wppconnect-team/wa-version/main/versions.json")
            .header("User-Agent", "SoundSticker")
            .get()
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return@use null
            val body = res.peekBody(MAX_VERSION_BODY_BYTES).string()
            WPP_VER_RE.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
    }.getOrNull()

    /**
     * Registration payload — used during QR pairing (passive=false, carries device keys).
     *
     * [deviceName] is what the user sees for this device in WhatsApp's Linked Devices list. It
     * travels in the registration payload only, so it is fixed at pairing time: changing it later
     * has no effect until the device is unlinked and paired again.
     */
    fun registration(credentials: DeviceCredentials, deviceName: String): ByteArray = ClientPayload(
        userAgent = baseUserAgent(),
        webInfo = ClientPayload.WebInfo(webSubPlatform = ClientPayload.WebInfo.WebSubPlatform.WEB_BROWSER),
        connectType = ClientPayload.ConnectType.WIFI_UNKNOWN,
        connectReason = ClientPayload.ConnectReason.USER_ACTIVATED,
        passive = false,
        pull = false,
        devicePairingData = ClientPayload.DevicePairingRegistrationData(
            eRegid = be32(credentials.registrationId).toByteString(),
            eKeytype = byteArrayOf(Curve25519.DJB_TYPE).toByteString(),
            eIdent = credentials.identityKey.publicKey.toByteString(),
            // 3-byte big-endian key id (whatsmeow drops the high byte of the 4-byte value).
            eSkeyId = be32(credentials.signedPreKey.keyId).copyOfRange(1, 4).toByteString(),
            eSkeyVal = credentials.signedPreKey.keyPair.publicKey.toByteString(),
            eSkeySig = credentials.signedPreKey.signature.toByteString(),
            buildHash = versionHash().toByteString(),
            deviceProps = deviceProps(deviceName).encode().toByteString(),
        ),
    ).encode()

    /** Login payload — used on reconnect with the device JID assigned at pairing (passive=true). */
    fun login(username: Long, device: Int): ByteArray = ClientPayload(
        userAgent = baseUserAgent(),
        webInfo = ClientPayload.WebInfo(webSubPlatform = ClientPayload.WebInfo.WebSubPlatform.WEB_BROWSER),
        connectType = ClientPayload.ConnectType.WIFI_UNKNOWN,
        connectReason = ClientPayload.ConnectReason.USER_ACTIVATED,
        passive = true,
        // whatsmeow's getLoginPayload sets pull=true alongside passive; without it the server can
        // refuse the reconnect that follows QR pairing.
        pull = true,
        username = username,
        device = device,
    ).encode()

    private fun baseUserAgent() = ClientPayload.UserAgent(
        platform = ClientPayload.UserAgent.Platform.WEB,
        releaseChannel = ClientPayload.UserAgent.ReleaseChannel.RELEASE,
        appVersion = ClientPayload.UserAgent.AppVersion(
            primary = WA_VERSION[0],
            secondary = WA_VERSION[1],
            tertiary = WA_VERSION[2],
        ),
        mcc = "000",
        mnc = "000",
        osVersion = "0.1",
        manufacturer = "",
        device = "Desktop",
        osBuildNumber = "0.1",
        localeLanguageIso6391 = "en",
        localeCountryIso31661Alpha2 = "US",
    )

    /** The companion device's self-description; `os` becomes the name shown in Linked Devices. */
    private fun deviceProps(deviceName: String) = DeviceProps(
        os = deviceName,
        version = DeviceProps.AppVersion(primary = 0, secondary = 1, tertiary = 0),
        platformType = DeviceProps.PlatformType.UNKNOWN,
        requireFullSync = false,
    )

    private fun versionHash(): ByteArray =
        MessageDigest.getInstance("MD5").digest(WA_VERSION.joinToString(".").toByteArray())

    private fun be32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )
}
