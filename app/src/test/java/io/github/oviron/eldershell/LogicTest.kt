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
    fun configRequiresUsableCallingPathAndSafeTouchDefaults() {
        val config = exampleConfig(1)
        assertEquals(config, validateConfig(config))
        // Without contacts there must be a dialer or 112 somewhere.
        val noContacts = config.copy(contacts = emptyList(), moreApps = emptyList())
        assertThrows(IllegalArgumentException::class.java) { validateConfig(noContacts) }
        validateConfig(noContacts.copy(moreApps = listOf(Tile("dial", TileType.DIALER, "Телефон"))))
        assertThrows(IllegalArgumentException::class.java) {
            validateConfig(config.copy(ui = config.ui.copy(clickCooldownMs = 0)))
        }
    }

    @Test
    fun configKeepsHomeOnOneScreen() {
        val config = exampleConfig(1)
        val eight = (1..8).map { Tile("app$it", TileType.BUILT_IN_PHOTOS, "App $it") }
        val more = listOf(Tile("more", TileType.DIALER, "More"))
        validateConfig(config.copy(apps = eight, moreApps = emptyList()))
        // The "Ещё" tile takes the 9th slot of the 2x4 grid.
        assertThrows(IllegalArgumentException::class.java) { validateConfig(config.copy(apps = eight, moreApps = more)) }
        validateConfig(config.copy(apps = eight.take(7), moreApps = more))
        assertThrows(IllegalArgumentException::class.java) {
            validateConfig(config.copy(moreApps = (1..9).map { Tile("m$it", TileType.DIALER, "M $it") }))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateConfig(config.copy(contacts = (1..5).map { contact("c$it") }))
        }
        assertThrows(IllegalArgumentException::class.java) { validateConfig(config.copy(ui = config.ui.copy(columns = 4))) }
        // Ids are unique across contacts and every tile list.
        assertThrows(IllegalArgumentException::class.java) {
            validateConfig(config.copy(moreApps = listOf(Tile("dima", TileType.DIALER, "Телефон"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateConfig(config.copy(apps = listOf(Tile("long", TileType.BUILT_IN_PHOTOS, "x".repeat(25)))))
        }
    }

    @Test
    fun contactsNeedDialablePhoneAndShortName() {
        val config = exampleConfig(1)
        fun with(contact: Contact) = config.copy(contacts = listOf(contact))
        assertThrows(IllegalArgumentException::class.java) { validateConfig(with(contact("x").copy(phone = "89161234567"))) }
        assertThrows(IllegalArgumentException::class.java) { validateConfig(with(contact("x").copy(name = "x".repeat(25)))) }
        assertEquals("АП", initials("Анна  Петрова"))
        assertEquals("С", initials("Сын"))
    }

    @Test
    fun screeningDistinguishesContactsWindowAndUnknownPresentation() {
        val local = parseNumber("+79161234567")
        val foreign = parseNumber("+12025550123")
        assertEquals(ScreeningDecision.ALLOW, CallScreeningPolicy.decide(local, trusted = true, window = false))
        assertEquals(ScreeningDecision.BLOCK, CallScreeningPolicy.decide(local, trusted = false, window = false))
        assertEquals(ScreeningDecision.WARN, CallScreeningPolicy.decide(local, trusted = false, window = true))
        assertEquals(ScreeningDecision.REJECT, CallScreeningPolicy.decide(foreign, trusted = false, window = true))
        assertEquals(ScreeningDecision.REJECT, CallScreeningPolicy.decide(null, trusted = false, window = true))
        assertEquals(ScreeningDecision.ALLOW, CallScreeningPolicy.decide(foreign, trusted = true, window = false))
    }

    @Test
    fun numberParsingNormalizesRussianLocalFormats() {
        assertEquals(ParsedNumber("+79161234567", NumberKind.RU), parseNumber("+7 (916) 123-45-67"))
        assertEquals(ParsedNumber("+79161234567", NumberKind.RU), parseNumber("89161234567"))
        assertEquals(ParsedNumber("+79161234567", NumberKind.RU), parseNumber("79161234567"))
        // 10 digits without "+" are a Russian number written without the trunk prefix.
        assertEquals(ParsedNumber("+79161234567", NumberKind.RU), parseNumber("9161234567"))
        assertEquals(ParsedNumber("+74951234567", NumberKind.RU), parseNumber("495 123-45-67"))
        assertEquals("+79161234567", normalizeNumber("8 (916) 123 45 67"))
    }

    @Test
    fun shortServiceNumbersAreLocalNotHidden() {
        assertEquals(ParsedNumber("900", NumberKind.SHORT), parseNumber("900"))
        assertEquals(ParsedNumber("0611", NumberKind.SHORT), parseNumber("0611"))
        assertEquals(ParsedNumber("123456", NumberKind.SHORT), parseNumber("123456"))
        assertEquals(NumberKind.OTHER, parseNumber("12")?.kind)
        assertEquals(NumberKind.OTHER, parseNumber("1234567")?.kind)

        val sber = parseNumber("900")
        assertEquals(ScreeningDecision.BLOCK, CallScreeningPolicy.decide(sber, trusted = false, window = false))
        assertEquals(ScreeningDecision.WARN, CallScreeningPolicy.decide(sber, trusted = false, window = true))
        assertEquals(ScreeningDecision.ALLOW, CallScreeningPolicy.decide(sber, trusted = true, window = false))
        assertEquals("short", CallScreeningPolicy.reason(sber))
    }

    @Test
    fun kazakhstanRangesAreForeignAndSkipTheWaitWindow() {
        for (raw in listOf("+77011234567", "+76012345678", "+70012345678", "87011234567", "7011234567")) {
            val parsed = parseNumber(raw)
            assertEquals(raw, NumberKind.KZ, parsed?.kind)
            assertEquals(raw, ScreeningDecision.REJECT, CallScreeningPolicy.decide(parsed, trusted = false, window = true))
            assertEquals(raw, ScreeningDecision.REJECT, CallScreeningPolicy.decide(parsed, trusted = false, window = false))
        }
        val russian = parseNumber("+79161234567")
        assertEquals(NumberKind.RU, russian?.kind)
        assertEquals(ScreeningDecision.WARN, CallScreeningPolicy.decide(russian, trusted = false, window = true))
        // A trusted Kazakhstan contact still rings.
        assertEquals(ScreeningDecision.ALLOW,
            CallScreeningPolicy.decide(parseNumber("+77011234567"), trusted = true, window = false))
        assertEquals("kz", CallScreeningPolicy.reason(parseNumber("+77011234567")))
    }

    @Test
    fun hiddenAndMalformedNumbersAreRejected() {
        assertNull(parseNumber(null))
        assertNull(parseNumber(""))
        assertNull(parseNumber("Unknown"))
        assertEquals("hidden", CallScreeningPolicy.reason(null))
        val malformed = parseNumber("+7916123")
        assertEquals(NumberKind.OTHER, malformed?.kind)
        assertEquals(ScreeningDecision.REJECT, CallScreeningPolicy.decide(malformed, trusted = false, window = true))
        assertEquals(NumberKind.FOREIGN, parseNumber("+44 20 7946 0958")?.kind)
    }

    @Test
    fun guardRequiresReleaseInsideTheControl() {
        val guard = TremorTouchLogic(UiSettings())
        guard.down(0, 0f, 0f, true)
        assertFalse(guard.up(200, 10f, 0f, true, inside = false))
        // The rejected release did not start the cooldown.
        guard.down(300, 0f, 0f, true)
        assertTrue(guard.up(400, 0f, 0f, true, inside = true))
        // A cancelled gesture never fires.
        guard.down(5_000, 0f, 0f, true)
        guard.cancel()
        assertFalse(guard.up(5_200, 0f, 0f, true, inside = true))
    }

    @Test
    fun accessibilityActivationHonoursCooldownOnly() {
        val guard = TremorTouchLogic(UiSettings(clickCooldownMs = 2000))
        assertTrue(guard.acceptAlternative(1_000))
        assertFalse(guard.acceptAlternative(2_999))
        guard.down(2_000, 0f, 0f, true)
        assertFalse(guard.up(2_500, 0f, 0f, true, true))
        assertTrue(guard.acceptAlternative(3_000))
    }

    @Test
    fun pinGateEscalatesLockoutAndResetsOnSuccess() {
        val store = MemoryPinStore()
        var now = 1_000_000L
        val gate = AdminPinGate(store, clock = { now }, verifier = { pin, _ -> String(pin) == "2468" })
        fun wrong() = gate.attempt("0000".toCharArray(), "hash")

        assertEquals(PinAttempt.Rejected(1, 0), wrong())
        assertEquals(PinAttempt.Rejected(2, 0), wrong())
        assertEquals(PinAttempt.Rejected(3, now + 30_000), wrong())
        // Locked: even the right PIN is not checked and the counter does not move.
        assertEquals(PinAttempt.Locked(now + 30_000), gate.attempt("2468".toCharArray(), "hash"))
        assertEquals(3, store.failures)
        assertEquals(30_000L, gate.remainingLockMs())

        now += 30_000
        assertEquals(0L, gate.remainingLockMs())
        assertEquals(PinAttempt.Rejected(4, now + 30_000), wrong())
        now += 30_000
        assertEquals(PinAttempt.Rejected(5, now + 5 * 60_000), wrong())
        now += 5 * 60_000
        assertEquals(PinAttempt.Rejected(6, now + 5 * 60_000), wrong())
        now += 5 * 60_000
        assertEquals(PinAttempt.Rejected(7, now + 15 * 60_000), wrong())
        now += 15 * 60_000
        assertEquals(PinAttempt.Rejected(8, now + 15 * 60_000), wrong())
        now += 15 * 60_000

        assertEquals(PinAttempt.Accepted, gate.attempt("2468".toCharArray(), "hash"))
        assertEquals(0, store.failures)
        assertEquals(0L, store.lockedUntilEpochMs)
        assertEquals(PinAttempt.Rejected(1, 0), wrong())
    }

    @Test
    fun pinGateLockSurvivesNewInstanceAndCapsClockRollback() {
        val store = MemoryPinStore()
        var now = 10_000_000L
        val verifier: (CharArray, String) -> Boolean = { _, _ -> false }
        repeat(3) { AdminPinGate(store, { now }, verifier).attempt("1111".toCharArray(), "hash") }
        // A fresh gate (dialog reopened / process restarted) sees the same lock.
        val reopened = AdminPinGate(store, { now }, verifier)
        assertEquals(30_000L, reopened.remainingLockMs())
        // If the clock jumps back, the lockout never exceeds the 15-minute maximum.
        now -= 24 * 60 * 60_000L
        assertEquals(AdminPinGate.MAX_LOCK_MS, reopened.remainingLockMs())
    }

    @Test
    fun pinGateWipesThePin() {
        val pin = "1357".toCharArray()
        AdminPinGate(MemoryPinStore(), verifier = { _, _ -> false }).attempt(pin, "hash")
        assertTrue(pin.all { it == '\u0000' })
    }

    @Test
    fun verifyPinAcceptsScriptFormatAndPilotHashIsAbsentInProduction() {
        val salt = ByteArray(16) { it.toByte() }
        val hash = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(javax.crypto.spec.PBEKeySpec("2468".toCharArray(), salt, 100_000, 256)).encoded
        val encoder = Base64.getEncoder()
        val encoded = listOf("pbkdf2-sha256", "100000", encoder.encodeToString(salt), encoder.encodeToString(hash))
            .joinToString("$")
        assertTrue(verifyPin("2468".toCharArray(), encoded))
        assertFalse(verifyPin("2469".toCharArray(), encoded))
        assertFalse(verifyPin("2468".toCharArray(), ""))
        val config = exampleConfig(1)
        if (BuildConfig.FLAVOR == "pilot" && BuildConfig.BUILD_TYPE == "debug") {
            // pilotDebug only: the built-in test PIN 2468 must verify.
            assertTrue(verifyPin("2468".toCharArray(), BuildConfig.PILOT_ADMIN_PIN_HASH))
        } else {
            // production (what testDebugUnitTest runs) and every release: no built-in admin PIN.
            assertEquals("", BuildConfig.PILOT_ADMIN_PIN_HASH)
            assertEquals("", effectiveAdminPinHash(config))
        }
        assertEquals(encoded, effectiveAdminPinHash(config, pilotFallback = encoded))
        assertEquals("remote", effectiveAdminPinHash(config.copy(adminPinHash = "remote"), pilotFallback = encoded))
    }

    @Test
    fun ed25519MatchesRfc8032AndRejectsForeignKeyFormats() {
        val publicKey = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val signature = hex("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b")
        assertTrue(Ed25519.verify(publicKey, ByteArray(0), signature))
        assertFalse(Ed25519.verify(publicKey, byteArrayOf(0), signature))
        assertFalse(Ed25519.verify(publicKey, ByteArray(0), signature.copyOf(63)))

        val spki = Ed25519.spki(publicKey)
        assertArrayEquals(publicKey, Ed25519.rawPublicKey(spki))
        // The JDK encodes Ed25519 public keys with exactly this SPKI prefix.
        val jdkKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public.encoded
        assertEquals(44, jdkKey.size)
        Ed25519.rawPublicKey(jdkKey)
        // An RSA/EC key or truncated input is refused instead of being misread.
        assertThrows(IllegalArgumentException::class.java) {
            Ed25519.rawPublicKey(KeyPairGenerator.getInstance("EC").generateKeyPair().public.encoded)
        }
        assertThrows(IllegalArgumentException::class.java) { Ed25519.rawPublicKey(spki.copyOf(43)) }
        assertThrows(IllegalArgumentException::class.java) {
            SignedConfigManager.verify(ByteArray(0), "not base64!", Base64.getEncoder().encodeToString(spki))
        }
    }

    @Test
    fun feedbackTextAndTelemetryMetaArePrivacySafe() {
        assertEquals("Открываем…", actionFeedbackText(TileType.LAUNCH_APP))
        assertEquals("Открываем…", actionFeedbackText(TileType.BUILT_IN_PHOTOS))
        assertNull(actionFeedbackText(TileType.WAIT_FOR_CALL_TOGGLE))

        assertEquals("numeric", smsSenderKind("+7 (916) 123-45-67"))
        assertEquals("named", smsSenderKind("BankAlert"))
        assertEquals("unknown", smsSenderKind(null))

        val meta = sanitizeMeta(mapOf("reason" to "kz", "bad key" to "x", "long" to "y".repeat(65),
            "ctl" to "a\nb", "ok_2" to "v"))
        assertEquals(mapOf("reason" to "kz", "ok_2" to "v"), meta)
        assertEquals(8, sanitizeMeta((1..20).associate { "k$it" to "v" }).size)
    }

    private class MemoryPinStore : PinGateStore {
        override var failures = 0
        override var lockedUntilEpochMs = 0L
        override fun save(failures: Int, lockedUntilEpochMs: Long) {
            this.failures = failures
            this.lockedUntilEpochMs = lockedUntilEpochMs
        }
    }

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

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

    @Test
    fun signedCommandsRunOnceInOrderAndExpire() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val key = Base64.getEncoder().encodeToString(pair.public.encoded)
        val now = 1_000_000_000L
        val hour = 3_600_000L
        val batch = CommandBatch(listOf(
            RemoteCommand(10, CommandType.SUPPORT_START, now + hour, minutes = 120),
            RemoteCommand(11, CommandType.REBOOT, now - 1),
            RemoteCommand(12, CommandType.MESSAGE, now + hour, text = "Позвоню вечером", from = "Сын")
        ))
        val payload = configJson.encodeToString(batch).toByteArray()
        val signature = sign(payload, pair.private)

        // Expired REBOOT is skipped, the rest runs oldest first.
        assertEquals(listOf(10L, 12L), commandsToRun(payload, signature, key, lastSeq = 0, now = now).map { it.seq })
        // Already executed commands are never returned again (replay of the same file).
        assertEquals(listOf(12L), commandsToRun(payload, signature, key, lastSeq = 10, now = now).map { it.seq })
        assertEquals(emptyList<RemoteCommand>(), commandsToRun(payload, signature, key, lastSeq = 12, now = now))
        // A file not signed by the administrator key is refused as a whole.
        val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        assertThrows(IllegalArgumentException::class.java) {
            commandsToRun(payload, sign(payload, other.private), key, lastSeq = 0, now = now)
        }
    }

    @Test
    fun malformedCommandsRejectTheWholeBatch() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val key = Base64.getEncoder().encodeToString(pair.public.encoded)
        val now = 1_000_000_000L
        val hour = 3_600_000L
        fun run(vararg commands: RemoteCommand) {
            val payload = configJson.encodeToString(CommandBatch(commands.toList())).toByteArray()
            commandsToRun(payload, sign(payload, pair.private), key, lastSeq = 0, now = now)
        }
        // Out of order, too long lived, out-of-range durations, control characters in a message.
        assertThrows(IllegalArgumentException::class.java) {
            run(RemoteCommand(2, CommandType.SYNC, now + hour), RemoteCommand(1, CommandType.SYNC, now + hour))
        }
        assertThrows(IllegalArgumentException::class.java) { run(RemoteCommand(1, CommandType.SYNC, now + 25 * hour)) }
        assertThrows(IllegalArgumentException::class.java) {
            run(RemoteCommand(1, CommandType.SUPPORT_START, now + hour, minutes = MAX_SUPPORT_MINUTES + 1))
        }
        assertThrows(IllegalArgumentException::class.java) { run(RemoteCommand(1, CommandType.MAINTENANCE, now + hour)) }
        assertThrows(IllegalArgumentException::class.java) {
            run(RemoteCommand(1, CommandType.MESSAGE, now + hour, text = "a\u0007b"))
        }
        run(RemoteCommand(1, CommandType.MESSAGE, now + hour, text = "Две\nстроки"))
    }

    private fun contact(id: String) = Contact(id, "Contact", "+79161234567")

    private fun exampleConfig(version: Long) = ElderConfig(
        version = version,
        contacts = listOf(contact("dima")),
        apps = (1..5).map { Tile("photo$it", TileType.BUILT_IN_PHOTOS, "Photo $it") },
        moreApps = listOf(Tile("emergency", TileType.EMERGENCY_DIAL, "Emergency"))
    )

    private fun sign(payload: ByteArray, key: PrivateKey): String =
        Base64.getEncoder().encodeToString(Signature.getInstance("Ed25519").run {
            initSign(key)
            update(payload)
            sign()
        })
}
