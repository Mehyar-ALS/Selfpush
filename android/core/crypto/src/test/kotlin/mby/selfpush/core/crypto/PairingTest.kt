package mby.selfpush.core.crypto

import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingTest {
    private val now = 1_800_000_000L

    /** D shows the code, S scans it. */
    private val d = PairingIdentity("instance-1", "mehyar", "dev_d", DeviceKeys.generate())
    private val s = PairingIdentity("instance-1", "mehyar", "dev_s", DeviceKeys.generate())
    private val roster = mutableMapOf(d.deviceId to d.keys.publicKeys, s.deviceId to s.keys.publicKeys)

    private fun code(at: Long = now) = Pairing.showCode(d, at)

    private fun scan(qr: String, me: PairingIdentity = s, at: Long = now) = Pairing.scan(me, qr, roster::get, at)

    private fun answer(code: ShownCode, hello: ByteArray, from: String = s.deviceId, at: Long = now) =
        Pairing.answer(code, from, hello, roster::get, at)

    private fun <T> PairingResult<T>.value(): T = when (this) {
        is PairingResult.Success -> value
        is PairingResult.Failure -> throw AssertionError("pairing failed: $reason")
    }

    private fun PairingResult<*>.reason() = (this as? PairingResult.Failure)?.reason

    private fun flip(bytes: ByteArray, i: Int) = bytes.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }

    @Test
    fun bothDevicesDeriveTheSameWordsAndPeers() {
        val code = code()
        val scanned = scan(code.qrText).value()
        val answered = answer(code, scanned.hello).value()
        val done = Pairing.finish(scanned, d.deviceId, answered.answer, now + 60).value()

        assertEquals(Pairing.WORD_COUNT, done.words.size)
        assertEquals(answered.words, done.words)
        assertTrue(done.words.all { it in pairingWords })
        assertEquals(PairedPeer(d.deviceId, d.keys.publicKeys), done.peer)
        assertEquals(PairedPeer(s.deviceId, s.keys.publicKeys), answered.peer)
    }

    @Test
    fun separateRunsGiveDifferentWords() {
        fun run(): List<String> {
            val code = code()
            return answer(code, scan(code.qrText).value().hello).value().words
        }
        assertNotEquals(run(), run())
    }

    @Test
    fun nothingCarriesPrivateKeys() {
        val code = code()
        val scanned = scan(code.qrText).value()
        val answered = answer(code, scanned.hello).value()
        val qr = Base64.getUrlDecoder().decode(code.qrText.substringAfter(':'))
        for (bytes in listOf(qr, scanned.hello, answered.answer)) {
            for (keys in listOf(d.keys, s.keys)) {
                val private = keys.encode()
                assertFalse(bytes.containsRun(private.copyOfRange(1, 33)))
                assertFalse(bytes.containsRun(private.copyOfRange(33, 65)))
            }
        }
    }

    @Test
    fun aCodeIsCheckedAgainstThisDevice() {
        val qr = code().qrText
        assertEquals(PairingFailure.WRONG_SERVER, scan(qr, PairingIdentity("instance-2", "mehyar", "dev_s", s.keys)).reason())
        assertEquals(PairingFailure.WRONG_ACCOUNT, scan(qr, PairingIdentity("instance-1", "other", "dev_s", s.keys)).reason())
        // The showing device scanning its own code.
        assertEquals(PairingFailure.NOT_FOR_THIS_DEVICE, scan(qr, d).reason())
    }

    @Test
    fun aCodeMustBeCurrent() {
        val qr = code().qrText
        val lifetime = Pairing.CODE_LIFETIME_SECONDS + Pairing.CLOCK_SKEW_SECONDS
        assertEquals(null, scan(qr, at = now + lifetime).reason())
        assertEquals(PairingFailure.EXPIRED, scan(qr, at = now + lifetime + 1).reason())
        // A code dated far ahead of this device's clock is refused too.
        assertEquals(null, scan(qr, at = now - Pairing.CLOCK_SKEW_SECONDS).reason())
        assertEquals(PairingFailure.EXPIRED, scan(qr, at = now - Pairing.CLOCK_SKEW_SECONDS - 1).reason())
    }

    @Test
    fun theShownKeysMustMatchTheRoster() {
        val qr = code().qrText
        roster.remove(d.deviceId)
        assertEquals(PairingFailure.UNKNOWN_DEVICE, scan(qr).reason())
        roster[d.deviceId] = DeviceKeys.generate().publicKeys
        assertEquals(PairingFailure.KEYS_DIFFER, scan(qr).reason())
    }

    @Test
    fun theScannersKeysMustMatchTheRoster() {
        val code = code()
        val hello = scan(code.qrText).value().hello
        roster[s.deviceId] = DeviceKeys.generate().publicKeys
        assertEquals(PairingFailure.KEYS_DIFFER, answer(code, hello).reason())
        roster.remove(s.deviceId)
        val other = code()
        val otherHello = Pairing.scan(s, other.qrText, { d.keys.publicKeys }, now).value().hello
        assertEquals(PairingFailure.UNKNOWN_DEVICE, answer(other, otherHello).reason())
    }

    @Test
    fun aDamagedCodeFails() {
        val code = code()
        val bytes = Base64.getUrlDecoder().decode(code.qrText.substringAfter(':'))
        for (i in 2 until bytes.size) {
            val damaged = "SELFPUSH-PAIR:" + Base64.getUrlEncoder().withoutPadding().encodeToString(flip(bytes, i))
            // A changed nonce or expiry still reads as a code, but the showing device then refuses the hello.
            val failed = when (val scanned = scan(damaged)) {
                is PairingResult.Failure -> true
                is PairingResult.Success -> answer(code, scanned.value.hello) is PairingResult.Failure
            }
            assertTrue("byte $i accepted", failed)
        }
    }

    @Test
    fun aDamagedHelloFails() {
        val size = scan(code().qrText).value().hello.size
        for (i in 2 until size step 5) {
            val code = code()
            val hello = scan(code.qrText).value().hello
            assertTrue("byte $i accepted", answer(code, flip(hello, i)) is PairingResult.Failure)
        }
    }

    @Test
    fun aDamagedAnswerFails() {
        val size = run {
            val code = code()
            answer(code, scan(code.qrText).value().hello).value().answer.size
        }
        for (i in 2 until size step 5) {
            val code = code()
            val scanned = scan(code.qrText).value()
            val answered = answer(code, scanned.hello).value()
            assertTrue("byte $i accepted", Pairing.finish(scanned, d.deviceId, flip(answered.answer, i), now) is PairingResult.Failure)
        }
    }

    @Test
    fun aCodeAcceptsOneHello() {
        val code = code()
        val first = scan(code.qrText).value().hello
        val second = scan(code.qrText).value().hello
        answer(code, first).value()
        assertEquals(PairingFailure.ALREADY_USED, answer(code, second).reason())
        // A hello for another code doesn't use this one up.
        val other = code()
        assertEquals(PairingFailure.WRONG_OFFER, answer(other, first).reason())
        answer(other, scan(other.qrText).value().hello).value()
    }

    @Test
    fun aScanFinishesOnlyWithItsOwnAnswerOnce() {
        val code = code()
        val first = scan(code.qrText).value()
        val second = scan(code().qrText).value()
        val answered = answer(code, first.hello).value()

        assertEquals(PairingFailure.WRONG_OFFER, Pairing.finish(second, d.deviceId, answered.answer, now).reason())
        Pairing.finish(first, d.deviceId, answered.answer, now).value()
        assertEquals(PairingFailure.ALREADY_USED, Pairing.finish(first, d.deviceId, answered.answer, now).reason())
    }

    @Test
    fun messagesMustComeFromTheDeviceTheyName() {
        val code = code()
        val scanned = scan(code.qrText).value()
        // The server says a third device sent the hello.
        assertEquals(PairingFailure.NOT_FOR_THIS_DEVICE, answer(code, scanned.hello, from = "dev_x").reason())
        val answered = answer(code, scanned.hello).value()
        assertEquals(PairingFailure.NOT_FOR_THIS_DEVICE, Pairing.finish(scanned, "dev_x", answered.answer, now).reason())
    }

    @Test
    fun lateMessagesFail() {
        val code = code()
        val scanned = scan(code.qrText).value()
        assertEquals(PairingFailure.EXPIRED, answer(code, scanned.hello, at = now + Pairing.CODE_LIFETIME_SECONDS + 1).reason())

        val code2 = code()
        val scanned2 = scan(code2.qrText).value()
        val answered = answer(code2, scanned2.hello).value()
        val late = now + Pairing.CODE_LIFETIME_SECONDS + Pairing.CLOCK_SKEW_SECONDS + 1
        assertEquals(PairingFailure.EXPIRED, Pairing.finish(scanned2, d.deviceId, answered.answer, late).reason())
    }

    @Test
    fun theServerCantSubstituteTheScannersKeys() {
        // The server forwards a hello from its own keys under S's device ID, and lists those keys in the roster.
        val code = code()
        val real = scan(code.qrText).value()
        val impostor = PairingIdentity("instance-1", "mehyar", "dev_s", DeviceKeys.generate())
        roster[s.deviceId] = impostor.keys.publicKeys
        val fake = Pairing.scan(impostor, code.qrText, roster::get, now).value()
        val answered = answer(code, fake.hello).value()
        // D talks to the impostor, but S can't accept D's answer, so S never shows words.
        assertTrue(Pairing.finish(real, d.deviceId, answered.answer, now) is PairingResult.Failure)
    }

    @Test
    fun aHelloSignedByOtherKeysFails() {
        val code = code()
        val impostor = PairingIdentity("instance-1", "mehyar", "dev_s", DeviceKeys.generate())
        // The roster still lists S's real keys, which the impostor puts in its hello but can't sign with.
        val hello = Pairing.scan(impostor, code.qrText, roster::get, now).value().hello
        val swapped = withKeys(hello, s.keys.publicKeys)
        assertEquals(PairingFailure.INVALID, answer(code, swapped).reason())
    }

    @Test
    fun stepsCantBeSwapped() {
        val code = code()
        val scanned = scan(code.qrText).value()
        val other = code()
        val answered = answer(other, scan(other.qrText).value().hello).value()
        assertEquals(PairingFailure.WRONG_STEP, answer(code, answered.answer).reason())
        assertEquals(PairingFailure.WRONG_STEP, Pairing.finish(scanned, d.deviceId, scanned.hello, now).reason())
        assertTrue(Pairing.looksLikeCode(code.qrText))
        assertFalse(Pairing.looksLikeCode("https://example.com"))
        assertEquals(PairingFailure.NOT_A_PAIRING_CODE, scan("selfpush://enroll?key=x").reason())
        assertEquals(PairingFailure.NOT_A_PAIRING_CODE, scan("SELFPUSH-PAIR:!!").reason())
        assertEquals(PairingFailure.NOT_A_PAIRING_CODE, scan("SELFPUSH-PAIR:AgE").reason())
        // A version 1 code is no longer accepted.
        assertEquals(PairingFailure.NOT_A_PAIRING_CODE, scan("SELFPUSH-PAIR:AQE").reason())
    }

    @Test
    fun vouchesVerifyOnlyForTheirExactStatement() {
        val subject = PairedPeer("dev_n", DeviceKeys.generate().publicKeys)
        val signature = Vouching.vouch(d, subject)
        val dKeys = d.keys.publicKeys
        assertTrue(Vouching.verify("instance-1", "mehyar", d.deviceId, dKeys, subject, signature))

        assertFalse(Vouching.verify("instance-2", "mehyar", d.deviceId, dKeys, subject, signature))
        assertFalse(Vouching.verify("instance-1", "other", d.deviceId, dKeys, subject, signature))
        assertFalse(Vouching.verify("instance-1", "mehyar", s.deviceId, dKeys, subject, signature))
        assertFalse(Vouching.verify("instance-1", "mehyar", d.deviceId, s.keys.publicKeys, subject, signature))
        assertFalse(Vouching.verify("instance-1", "mehyar", d.deviceId, dKeys, subject.copy(deviceId = "dev_m"), signature))
        assertFalse(
            Vouching.verify("instance-1", "mehyar", d.deviceId, dKeys, subject.copy(keys = DeviceKeys.generate().publicKeys), signature),
        )
        assertFalse(Vouching.verify("instance-1", "mehyar", d.deviceId, dKeys, subject, flip(signature, 0)))
        // A vouch isn't a pairing signature, and the reverse.
        assertFalse(DeviceCrypto.verify(dKeys, SignatureDomain.PAIRING_TRANSCRIPT, ByteArray(0), signature))
    }

    @Test
    fun wordsFollowTheFixedDerivation() {
        // Computed independently in Python from the EFF list and the length-prefixed fields.
        val words = Pairing.words("transcript".encodeToByteArray(), ByteArray(32), ByteArray(32) { 1 })
        assertEquals(listOf("mud", "rail", "delay", "craft", "hump", "disco"), words)
    }

    @Test
    fun theWordListIsTheEffShortList() {
        assertEquals(1296, pairingWords.size)
        assertEquals(1296, pairingWords.toSet().size)
        val digest = MessageDigest.getInstance("SHA-256").digest((pairingWords.joinToString("\n") + "\n").encodeToByteArray())
        assertEquals("36ecca49e4fa20ca84b176c32f2e9c82f98f446585190e75f9879a95c08247bf", digest.toHexString())
    }

    @Test
    fun fieldsRoundTripAndRejectTruncation() {
        val encoded = fields("a".encodeToByteArray(), ByteArray(0), ByteArray(300) { 7 })
        val decoded = readFields(encoded)!!
        assertEquals(3, decoded.size)
        assertEquals(300, decoded[2].size)
        assertEquals(null, readFields(encoded.copyOf(encoded.size - 1)))
        assertEquals(null, readFields(encoded + 0))
    }

    /** A hello with its keys replaced, everything else unchanged. */
    private fun withKeys(hello: ByteArray, keys: PublicKeys): ByteArray {
        val parts = readFields(hello, 2)!!.toMutableList()
        parts[1] = keys.encryption
        parts[2] = keys.signing
        return hello.copyOfRange(0, 2) + fields(*parts.toTypedArray())
    }

    private fun ByteArray.containsRun(run: ByteArray): Boolean =
        (0..size - run.size).any { start -> run.indices.all { this[start + it] == run[it] } }
}
