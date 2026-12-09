package io.github.oviron.eldershell

import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    @Test
    fun signedConfigAcceptsVerifiedPayloadAndKeepsVersionMonotonic() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val key = Base64.getEncoder().encodeToString(pair.public.encoded)
        val payload = configJson.encodeToString(exampleConfig(2)).toByteArray()
        val signature = sign(payload, pair.private)

        assertEquals(2L, SignedConfigManager.decode(payload, signature, key, 2).version)
        assertThrows(IllegalArgumentException::class.java) {
            SignedConfigManager.decode(payload, signature, key, 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SignedConfigManager.decode(payload + byteArrayOf(32), signature, key, 1)
        }
        val invalid = "{broken".toByteArray()
        assertThrows(SerializationException::class.java) {
            SignedConfigManager.decode(invalid, sign(invalid, pair.private), key, 1)
        }
    }

    @Test
    fun configRequiresUsableCallingTileAndSafeTouchDefaults() {
        val config = exampleConfig(1)
        assertThrows(IllegalArgumentException::class.java) {
            validateConfig(config.copy(tiles = config.tiles.map { it.copy(type = TileType.BUILT_IN_PHOTOS) }))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateConfig(config.copy(ui = config.ui.copy(clickCooldownMs = 0)))
        }
    }

    @Test
    fun screeningDistinguishesContactsWindowAndUnknownPresentation() {
        val local = "+7" + "0".repeat(10)
        val foreign = "+1" + "0".repeat(10)
        assertEquals(ScreeningDecision.ALLOW, CallScreeningPolicy.decide(local, trusted = true, window = false))
        assertEquals(ScreeningDecision.BLOCK, CallScreeningPolicy.decide(local, trusted = false, window = false))
        assertEquals(ScreeningDecision.WARN, CallScreeningPolicy.decide(local, trusted = false, window = true))
        assertEquals(ScreeningDecision.REJECT, CallScreeningPolicy.decide(foreign, trusted = false, window = true))
        assertEquals(ScreeningDecision.REJECT, CallScreeningPolicy.decide(null, trusted = false, window = true))
    }

    @Test
    fun guardRejectsBriefMovedMultiTouchAndCooldownGestures() {
        val guard = TremorTouchLogic(UiSettings())
        guard.down(0, 0f, 0f, true)
        assertFalse(guard.up(79, 0f, 0f, true, true))
        guard.down(100, 0f, 0f, true)
        guard.move(49f, 0f, true)
        assertFalse(guard.up(200, 0f, 0f, true, true))
        guard.down(210, 0f, 0f, true)
        guard.move(0f, 0f, false)
        assertFalse(guard.up(310, 0f, 0f, true, true))
        guard.down(320, 0f, 0f, true)
        assertTrue(guard.up(400, 48f, 0f, true, true))
        guard.down(410, 0f, 0f, true)
        assertFalse(guard.up(510, 0f, 0f, true, true))
        guard.down(1820, 0f, 0f, true)
        assertTrue(guard.up(1900, 0f, 0f, true, true))
    }

    @Test
    fun otpDetectionRequiresHintAndBoundedDigitRun() {
        assertTrue(SmsOtpDetector.matches("Код подтверждения: 1234"))
        assertTrue(SmsOtpDetector.matches("Verification code 654321"))
        assertFalse(SmsOtpDetector.matches("Сумма покупки 1234"))
        assertFalse(SmsOtpDetector.matches("Code 123456789"))
    }

    @Test
    fun otpDetectionIgnoresCaseForCyrillicAndLatin() {
        assertTrue(SmsOtpDetector.matches("КОД ДЛЯ ВХОДА 4821"))
        assertTrue(SmsOtpDetector.matches("Ваш кОд: 90210"))
        assertTrue(SmsOtpDetector.matches("Никому не сообщайте код 5521"))
        assertTrue(SmsOtpDetector.matches("Кодовое слово 7788"))
        assertTrue(SmsOtpDetector.matches("YOUR OTP IS 778899"))
        assertTrue(SmsOtpDetector.matches("Passcode: 1234"))
        // Word boundary: "код"/"code" inside another word is not a hint.
        assertFalse(SmsOtpDetector.matches("Декодер ТВ 1234"))
        assertFalse(SmsOtpDetector.matches("decode 1234"))
        assertFalse(SmsOtpDetector.matches("Код без цифр"))
    }

    @Test
    fun confirmationButtonNamesTheContact() {
        assertEquals("ПОЗВОНИТЬ СЫНУ", callButtonLabel("Позвонить Сыну"))
        assertEquals("ПОЗВОНИТЬ МАМА", callButtonLabel("Мама"))
        assertEquals("ПОЗВОНИТЬ ВРАЧУ", callButtonLabel("позвонить: врачу"))
        assertEquals("ПОЗВОНИТЬ", callButtonLabel("Позвонить"))
    }

    @Test
    fun cooldownIsSharedBetweenControlsOfOneScreen() {
        val shared = ClickCooldown()
        val first = TremorTouchLogic(UiSettings(), shared)
        val second = TremorTouchLogic(UiSettings(), shared)
        first.down(0, 0f, 0f, true)
        assertTrue(first.up(100, 0f, 0f, true, true))
        second.down(200, 0f, 0f, true)
        assertFalse(second.up(1599, 0f, 0f, true, true))
        assertFalse(second.acceptAlternative(1599))
        second.down(1600, 0f, 0f, true)
        assertTrue(second.up(1700, 0f, 0f, true, true))
        // A rejected gesture (too short) must not consume or restart the cooldown.
        first.down(3300, 0f, 0f, true)
        assertFalse(first.up(3310, 0f, 0f, true, true))
        assertTrue(first.acceptAlternative(3320))
    }

    private fun exampleConfig(version: Long) = ElderConfig(
        version = version,
        tiles = listOf(Tile("emergency", TileType.EMERGENCY_DIAL, "Emergency")) +
            (1..5).map { Tile("photo$it", TileType.BUILT_IN_PHOTOS, "Photo $it") }
    )

    private fun sign(payload: ByteArray, key: PrivateKey): String =
        Base64.getEncoder().encodeToString(Signature.getInstance("Ed25519").run {
            initSign(key)
            update(payload)
            sign()
        })
}
