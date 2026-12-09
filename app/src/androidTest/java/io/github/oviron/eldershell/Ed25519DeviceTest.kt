package io.github.oviron.eldershell

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlinx.serialization.encodeToString
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs on ART (emulator / device, API 34+): the signed-config path must work with the platform's own
 * runtime, not only on the JVM used by unit tests.
 *
 * ./gradlew :app:connectedProductionDebugAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class Ed25519DeviceTest {
    private val random = SecureRandom()

    private class Signer(val key: Ed25519PrivateKeyParameters) {
        val publicKeyBase64: String =
            Base64.getEncoder().encodeToString(Ed25519.spki(key.generatePublicKey().encoded))

        fun sign(payload: ByteArray): String {
            val signer = Ed25519Signer()
            signer.init(true, key)
            signer.update(payload, 0, payload.size)
            return Base64.getEncoder().encodeToString(signer.generateSignature())
        }
    }

    private fun newSigner() = Signer(Ed25519PrivateKeyParameters(random))

    private fun configPayload(version: Long): ByteArray = configJson.encodeToString(
        ElderConfig(
            version = version,
            tiles = listOf(Tile("emergency", TileType.EMERGENCY_DIAL, "Экстренный вызов")) +
                (1..5).map { Tile("photo$it", TileType.BUILT_IN_PHOTOS, "Фото $it") }
        )
    ).toByteArray()

    @Test
    fun signedConfigVerifiesOnArt() {
        val signer = newSigner()
        val payload = configPayload(7)
        val config = SignedConfigManager.decode(payload, signer.sign(payload), signer.publicKeyBase64, 0)
        assertEquals(7L, config.version)
    }

    @Test
    fun singleFlippedByteIsRejected() {
        val signer = newSigner()
        val payload = configPayload(7)
        val signature = signer.sign(payload)
        for (index in listOf(0, payload.size / 2, payload.size - 1)) {
            val tampered = payload.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
            assertThrows(IllegalArgumentException::class.java) {
                SignedConfigManager.verify(tampered, signature, signer.publicKeyBase64)
            }
        }
        val signatureBytes = Base64.getDecoder().decode(signature)
        signatureBytes[10] = (signatureBytes[10].toInt() xor 0x80).toByte()
        assertThrows(IllegalArgumentException::class.java) {
            SignedConfigManager.verify(payload, Base64.getEncoder().encodeToString(signatureBytes), signer.publicKeyBase64)
        }
    }

    @Test
    fun substitutedKeyIsRejected() {
        val signer = newSigner()
        val attacker = newSigner()
        val payload = configPayload(7)
        assertThrows(IllegalArgumentException::class.java) {
            SignedConfigManager.decode(payload, attacker.sign(payload), signer.publicKeyBase64, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SignedConfigManager.decode(payload, signer.sign(payload), attacker.publicKeyBase64, 0)
        }
    }

    @Test
    fun rfc8032KnownAnswerVerifiesOnArt() {
        val spki = Ed25519.spki(hex(RFC8032_TEST1_PUBLIC))
        assertArrayEquals(hex(RFC8032_TEST1_PUBLIC), Ed25519.rawPublicKey(spki))
        SignedConfigManager.verify(ByteArray(0), Base64.getEncoder().encodeToString(hex(RFC8032_TEST1_SIGNATURE)),
            Base64.getEncoder().encodeToString(spki))
    }

    /**
     * Diagnostic: the app no longer depends on the platform provider, but when this runtime does expose
     * JCA Ed25519, keys and signatures it produces must interoperate with the app's verifier.
     */
    @Test
    fun platformProviderSignaturesInteroperateWhenAvailable() {
        val platform = runCatching {
            KeyFactory.getInstance("Ed25519")
            java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        }.getOrNull()
        if (platform == null) {
            Log.i(TAG, "Platform JCA has no Ed25519 KeyFactory/KeyPairGenerator; BouncyCastle path only")
            return
        }
        val payload = configPayload(3)
        val signature = Signature.getInstance("Ed25519").run {
            initSign(platform.private)
            update(payload)
            sign()
        }
        val publicKey = Base64.getEncoder().encodeToString(platform.public.encoded)
        assertTrue(KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(platform.public.encoded)) != null)
        SignedConfigManager.verify(payload, Base64.getEncoder().encodeToString(signature), publicKey)
        Log.i(TAG, "Platform JCA Ed25519 is available and interoperates")
    }

    private companion object {
        const val TAG = "Ed25519DeviceTest"
        // RFC 8032 §7.1, TEST 1 (empty message).
        const val RFC8032_TEST1_PUBLIC = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        const val RFC8032_TEST1_SIGNATURE =
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"

        fun hex(value: String): ByteArray = ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
