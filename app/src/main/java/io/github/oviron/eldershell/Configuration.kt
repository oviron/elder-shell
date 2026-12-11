package io.github.oviron.eldershell

import android.content.Context
import android.util.AtomicFile
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

@Serializable
data class ElderConfig(
    val version: Long,
    val updatedAt: String = "",
    val adminPinHash: String = "",
    val frpAccounts: List<String> = emptyList(),
    val telemetry: TelemetrySettings = TelemetrySettings(),
    val lockTask: LockTaskSettings = LockTaskSettings(),
    val network: NetworkSettings = NetworkSettings(),
    val antiFraud: AntiFraudSettings = AntiFraudSettings(),
    val ui: UiSettings = UiSettings(),
    /** Favourite people in the card at the top of HOME (like the iOS contacts widget). */
    val contacts: List<Contact> = emptyList(),
    /** Large app tiles of HOME. */
    val apps: List<Tile> = emptyList(),
    /** Second-level tiles behind the "Ещё" tile (replaces the second home page of a phone). */
    val moreApps: List<Tile> = emptyList()
) {
    val allTiles: List<Tile> get() = apps + moreApps
}

@Serializable
data class TelemetrySettings(
    val endpointUrl: String = "",
    val configUrl: String = "",
    val updateManifestUrl: String = "",
    /** Signed remote commands (CONFIG-AND-TELEMETRY-SPEC §4). */
    val commandsUrl: String = "",
    val heartbeatIntervalMinutes: Int = 15,
    val authToken: String = ""
)

@Serializable
data class LockTaskSettings(
    val allowedPackages: List<String> = emptyList(),
    val screenCaptureDisabled: Boolean = true,
    val screenCaptureUnlockUntilEpochMs: Long = 0
)

/**
 * WhatsApp and Telegram calls in Russia need a VPN. A Device Owner can pin a VPN app as always-on, so the
 * user never sees or switches VPN apps. Lockdown stays off: a dead VPN must not cut cellular data.
 */
@Serializable
data class NetworkSettings(val alwaysOnVpnPackage: String = "")

@Serializable
data class AntiFraudSettings(
    val callScreeningEnabled: Boolean = true,
    val waitCallWindowMinutes: Int = 60,
    val waitCallMaxPerDay: Int = 3,
    val remoteWaitCallUntilEpochMs: Long = 0,
    val allowedCountryPrefix: String = "+7",
    val trustedNumbers: List<String> = emptyList(),
    val smsCodeAlertEnabled: Boolean = true
)

@Serializable
data class UiSettings(
    val columns: Int = 2,
    val requireCallConfirmation: Boolean = true,
    val confirmTimeoutSeconds: Int = 10,
    val tremorMinDurationMs: Long = 80,
    val tremorMoveSlopDp: Float = 48f,
    val clickCooldownMs: Long = 1500
)

/** Favourite person: one tap opens a confirmation with a single big cellular "ПОЗВОНИТЬ" button. */
@Serializable
data class Contact(
    val id: String,
    val name: String,
    val phone: String,
    val photoUrl: String = "",
    val photoSha256: String = "",
    val colorHex: String = "#2563EB"
)

@Serializable
enum class TileType {
    /** Any allowed app by [Tile.packageName]. */
    LAUNCH_APP,
    /** The default dialer, whatever its package is on the device. */
    DIALER,
    /** The system camera that handles IMAGE_CAPTURE. */
    CAMERA,
    /** The app in CATEGORY_APP_CALCULATOR. */
    CALCULATOR,
    BUILT_IN_PHOTOS, BUILT_IN_MAGNIFIER, EMERGENCY_DIAL, WAIT_FOR_CALL_TOGGLE
}

@Serializable
data class Tile(
    val id: String,
    val type: TileType,
    val label: String,
    val packageName: String = "",
    /** Background of the built-in icon, or of the letter icon while the app is not installed. */
    val colorHex: String = "#334155"
)

internal val configJson = Json { ignoreUnknownKeys = true }
internal val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
internal val digestPattern = Regex("[0-9a-fA-F]{64}")
internal val numberPattern = Regex("\\+[1-9][0-9]{6,14}")
private val idPattern = Regex("[a-zA-Z0-9_-]{1,48}")
private val colorPattern = Regex("#[0-9a-fA-F]{6}")

/** Tile rows that fit one screen without scrolling at density 504 (UX spec §1). */
internal const val MAX_GRID_ROWS = 4
internal const val MAX_CONTACTS = 4
internal const val LABEL_MAX = 24

internal fun httpsUrl(value: String): URI {
    val uri = URI(value)
    require(uri.scheme.equals("https", true) && uri.host != null && uri.userInfo == null && uri.fragment == null)
    return uri
}

internal fun validateConfig(config: ElderConfig): ElderConfig {
    require(config.version >= 0)
    require(config.ui.columns in 2..3)
    val gridSlots = config.ui.columns * MAX_GRID_ROWS
    // The "Ещё" folder takes one grid slot when present.
    require(config.apps.size + (if (config.moreApps.isEmpty()) 0 else 1) <= gridSlots)
    require(config.moreApps.size <= gridSlots)
    require(config.contacts.size <= MAX_CONTACTS)
    val ids = config.contacts.map(Contact::id) + config.allTiles.map(Tile::id)
    require(ids.distinct().size == ids.size)
    require(config.ui.requireCallConfirmation && config.ui.confirmTimeoutSeconds == 10)
    require(config.ui.tremorMinDurationMs >= 80 && config.ui.tremorMoveSlopDp in 1f..48f)
    require(config.ui.clickCooldownMs in 1500..2000)
    require(config.antiFraud.waitCallWindowMinutes in 1..60 && config.antiFraud.waitCallMaxPerDay in 1..3)
    require(config.antiFraud.allowedCountryPrefix == "+7")
    require(config.antiFraud.trustedNumbers.all(numberPattern::matches))
    require(config.telemetry.heartbeatIntervalMinutes in 15..1440)
    require(config.telemetry.authToken.none(Char::isISOControl))
    require(config.lockTask.allowedPackages.all(packagePattern::matches))
    require(config.network.alwaysOnVpnPackage.isEmpty() || packagePattern.matches(config.network.alwaysOnVpnPackage))
    // There must always be a way to call somebody: a favourite contact, the dialer or 112.
    require(config.contacts.isNotEmpty() ||
        config.allTiles.any { it.type == TileType.DIALER || it.type == TileType.EMERGENCY_DIAL })
    with(config.telemetry) {
        listOf(endpointUrl, configUrl, updateManifestUrl, commandsUrl).filter(String::isNotEmpty).forEach(::httpsUrl)
    }
    config.contacts.forEach { contact ->
        require(contact.id.matches(idPattern) && contact.name.isNotBlank() && contact.name.length <= LABEL_MAX)
        require(numberPattern.matches(contact.phone) && contact.colorHex.matches(colorPattern))
        if (contact.photoUrl.isNotEmpty()) {
            httpsUrl(contact.photoUrl)
            require(digestPattern.matches(contact.photoSha256))
        }
    }
    config.allTiles.forEach { tile ->
        require(tile.id.matches(idPattern) && tile.label.isNotBlank() && tile.label.length <= LABEL_MAX)
        require(tile.colorHex.matches(colorPattern))
        if (tile.type == TileType.LAUNCH_APP) require(packagePattern.matches(tile.packageName))
    }
    return config
}

/**
 * Ed25519 verification that does not depend on the platform JCA provider.
 *
 * KeyFactory/Signature "Ed25519" availability in Android's Conscrypt differs between releases and
 * Mainline module versions, so the pure-Java BouncyCastle lightweight implementation is used on every
 * runtime (JVM unit tests and ART behave identically). The key format is unchanged: Base64 DER
 * SubjectPublicKeyInfo, as printed by `openssl pkey -pubout -outform DER` / scripts/sign-config.py.
 */
internal object Ed25519 {
    /** DER prefix of an Ed25519 SubjectPublicKeyInfo: SEQUENCE { SEQUENCE { OID 1.3.101.112 } BIT STRING }. */
    private val spkiPrefix = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    )
    const val PUBLIC_KEY_SIZE = 32
    const val SIGNATURE_SIZE = 64

    fun rawPublicKey(spki: ByteArray): ByteArray {
        require(spki.size == spkiPrefix.size + PUBLIC_KEY_SIZE &&
            spki.copyOfRange(0, spkiPrefix.size).contentEquals(spkiPrefix)) { "Expected an Ed25519 SPKI public key" }
        return spki.copyOfRange(spkiPrefix.size, spki.size)
    }

    fun spki(rawPublicKey: ByteArray): ByteArray {
        require(rawPublicKey.size == PUBLIC_KEY_SIZE)
        return spkiPrefix + rawPublicKey
    }

    fun verify(rawPublicKey: ByteArray, payload: ByteArray, signature: ByteArray): Boolean {
        if (rawPublicKey.size != PUBLIC_KEY_SIZE || signature.size != SIGNATURE_SIZE) return false
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(rawPublicKey, 0))
        verifier.update(payload, 0, payload.size)
        return verifier.verifySignature(signature)
    }
}

object SignedConfigManager {
    /** Throws [IllegalArgumentException] for a malformed key/signature or a signature that does not verify. */
    fun verify(payload: ByteArray, signature: String, publicKey: String) {
        val decoder = Base64.getDecoder()
        val key = Ed25519.rawPublicKey(decoder.decode(publicKey.trim()))
        require(Ed25519.verify(key, payload, decoder.decode(signature.trim()))) { "Invalid signature" }
    }

    fun decode(payload: ByteArray, signature: String, publicKey: String, minimumVersion: Long): ElderConfig {
        verify(payload, signature, publicKey)
        val candidate = validateConfig(configJson.decodeFromString<ElderConfig>(payload.decodeToString()))
        require(candidate.version >= minimumVersion) { "Configuration downgrade" }
        return candidate
    }
}

/** [changed] is false when the downloaded payload is byte-identical to the stored one (same version). */
data class ConfigUpdate(val config: ElderConfig, val changed: Boolean)

class ConfigStore(context: Context, private val publicKey: String = BuildConfig.CONFIG_PUBLIC_KEY) {
    private val storage = context.createDeviceProtectedStorageContext()
    private val file = AtomicFile(storage.filesDir.resolve("config.json"))

    fun current(): ElderConfig = runCatching { decodeStored(file.readFully()) }.getOrElse {
        storage.assets.open("default_config.json").bufferedReader().use {
            validateConfig(configJson.decodeFromString<ElderConfig>(it.readText()))
        }
    }

    fun update(payload: ByteArray, signature: String): ConfigUpdate {
        val stored = runCatching { file.readFully() }.getOrNull()
        val current = stored?.let { runCatching { decodeStored(it) }.getOrNull() } ?: current()
        val config = SignedConfigManager.decode(payload, signature, publicKey, current.version)
        // The same signed config is re-downloaded every sync cycle: skip the flash write, the
        // CONFIG_APPLIED event and the policy re-apply when nothing changed.
        if (config.version == current.version && stored != null && stored.contentEquals(payload)) {
            return ConfigUpdate(config, changed = false)
        }
        val output = file.startWrite()
        try {
            output.write(payload)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        return ConfigUpdate(config, changed = true)
    }

    private fun decodeStored(bytes: ByteArray): ElderConfig =
        validateConfig(configJson.decodeFromString<ElderConfig>(bytes.decodeToString()))
}

internal fun verifyPin(pin: CharArray, encoded: String): Boolean {
    return try {
        val parts = encoded.split('$')
        require(parts.size == 4 && parts[0] == "pbkdf2-sha256")
        val iterations = parts[1].toInt()
        require(iterations in 100_000..1_000_000)
        val decoder = Base64.getDecoder()
        val salt = decoder.decode(parts[2])
        val expected = decoder.decode(parts[3])
        require(salt.size in 16..64 && expected.size == 32)
        val spec = PBEKeySpec(pin, salt, iterations, 256)
        try {
            val actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec)
            MessageDigest.isEqual(expected, actual.encoded)
        } finally {
            spec.clearPassword()
        }
    } catch (_: Exception) {
        false
    } finally {
        pin.fill('\u0000')
    }
}
