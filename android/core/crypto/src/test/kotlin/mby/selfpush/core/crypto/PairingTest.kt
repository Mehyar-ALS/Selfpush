package mby.selfpush.core.crypto

import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PairingTest {
    private val now = 1_800_000_000L
    private val a = PairingIdentity("instance-1", "mehyar", "dev_a", DeviceKeys.generate())
    private val b = PairingIdentity("instance-1", "mehyar", "dev_b", DeviceKeys.generate())
    private val roster = mutableMapOf(a.deviceId to a.keys.publicKeys, b.deviceId to b.keys.publicKeys)

    private fun offer(from: PairingIdentity = a, to: PairingIdentity = b, at: Long = now) =
        Pairing.offer(from, to.deviceId, roster.getValue(to.deviceId), at)

    private fun answer(qr: String, me: PairingIdentity = b, at: Long = now) = Pairing.answer(me, qr, roster::get, at)

    private fun <T> PairingResult<T>.value(): T = when (this) {
        is PairingResult.Success -> value
        is PairingResult.Failure -> fail("pairing failed: $reason") as Nothing
    }

    private fun PairingResult<*>.reason() = (this as? PairingResult.Failure)?.reason

    @Test
    fun bothPhonesDeriveTheSameWordsAndPeers() {
        val offer = offer()
        val answer = answer(offer.qrText).value()
        val done = Pairing.finish(offer, answer.qrText, now + 60).value()

        assertEquals(Pairing.WORD_COUNT, done.words.size)
        assertEquals(answer.words, done.words)
        assertTrue(done.words.all { it in pairingWords })
        assertEquals(PairedPeer(b.deviceId, b.keys.publicKeys), done.peer)
        assertEquals(PairedPeer(a.deviceId, a.keys.publicKeys), answer.peer)
    }

    @Test
    fun separateRunsGiveDifferentWords() {
        val first = answer(offer().qrText).value()
        val second = answer(offer().qrText).value()
        assertNotEquals(first.words, second.words)
    }

    @Test
    fun codesCarryNoPrivateKeys() {
        val offer = offer()
        val answer = answer(offer.qrText).value()
        for (qr in listOf(offer.qrText, answer.qrText)) {
            val bytes = Base64.getUrlDecoder().decode(qr.substringAfter(':'))
            for (keys in listOf(a.keys, b.keys)) {
                val private = keys.encode()
                assertFalse(bytes.containsRun(private.copyOfRange(1, 33)))
                assertFalse(bytes.containsRun(private.copyOfRange(33, 65)))
            }
        }
    }

    @Test
    fun anOfferIsCheckedAgainstThisPhone() {
        val other = PairingIdentity("instance-1", "mehyar", "dev_c", DeviceKeys.generate())
        roster[other.deviceId] = other.keys.publicKeys
        val qr = offer().qrText

        assertEquals(PairingFailure.WRONG_SERVER, answer(qr, PairingIdentity("instance-2", "mehyar", "dev_b", b.keys)).reason())
        assertEquals(PairingFailure.WRONG_ACCOUNT, answer(qr, PairingIdentity("instance-1", "other", "dev_b", b.keys)).reason())
        assertEquals(PairingFailure.NOT_FOR_THIS_DEVICE, answer(qr, other).reason())
        // The initiator scanning its own offer.
        assertEquals(PairingFailure.NOT_FOR_THIS_DEVICE, answer(qr, a).reason())
    }

    @Test
    fun anOfferMustBeCurrent() {
        val qr = offer().qrText
        val lifetime = Pairing.OFFER_LIFETIME_SECONDS + Pairing.CLOCK_SKEW_SECONDS
        assertEquals(null, answer(qr, at = now + lifetime).reason())
        assertEquals(PairingFailure.EXPIRED, answer(qr, at = now + lifetime + 1).reason())
        // An offer dated far ahead of this phone's clock is refused too.
        assertEquals(null, answer(qr, at = now - Pairing.CLOCK_SKEW_SECONDS).reason())
        assertEquals(PairingFailure.EXPIRED, answer(qr, at = now - Pairing.CLOCK_SKEW_SECONDS - 1).reason())
    }

    @Test
    fun theInitiatorsKeysMustMatchTheRoster() {
        val qr = offer().qrText
        roster.remove(a.deviceId)
        assertEquals(PairingFailure.UNKNOWN_DEVICE, answer(qr).reason())
        roster[a.deviceId] = DeviceKeys.generate().publicKeys
        assertEquals(PairingFailure.KEYS_DIFFER, answer(qr).reason())
    }

    @Test
    fun anOfferForOtherKeysThanThisPhonesFails() {
        // The initiator's roster listed substituted keys for B.
        val substituted = DeviceKeys.generate()
        val qr = Pairing.offer(a, b.deviceId, substituted.publicKeys, now).qrText
        assertEquals(PairingFailure.INVALID, answer(qr).reason())
    }

    @Test
    fun aDamagedOfferFails() {
        val qr = offer().qrText
        val bytes = Base64.getUrlDecoder().decode(qr.substringAfter(':'))
        for (i in 2 until bytes.size) {
            val damaged = bytes.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            val result = answer("SELFPUSH-PAIR:" + Base64.getUrlEncoder().withoutPadding().encodeToString(damaged))
            assertTrue("byte $i accepted", result is PairingResult.Failure)
        }
    }

    @Test
    fun aDamagedReplyFails() {
        val bytes = run {
            val offer = offer()
            Base64.getUrlDecoder().decode(answer(offer.qrText).value().qrText.substringAfter(':'))
        }
        // Each damaged byte gets a fresh exchange, since a checked reply uses up its offer.
        for (i in 2 until bytes.size step 7) {
            val offer = offer()
            val reply = Base64.getUrlDecoder().decode(answer(offer.qrText).value().qrText.substringAfter(':'))
            reply[i] = (reply[i].toInt() xor 0x01).toByte()
            val result = Pairing.finish(offer, "SELFPUSH-PAIR:" + Base64.getUrlEncoder().withoutPadding().encodeToString(reply), now)
            assertTrue("byte $i accepted", result is PairingResult.Failure)
        }
    }

    @Test
    fun aReplyFinishesOnlyItsOwnOfferOnce() {
        val first = offer()
        val second = offer()
        val reply = answer(first.qrText).value().qrText

        assertEquals(PairingFailure.WRONG_OFFER, Pairing.finish(second, reply, now).reason())
        Pairing.finish(first, reply, now).value()
        assertEquals(PairingFailure.ALREADY_USED, Pairing.finish(first, reply, now).reason())
    }

    @Test
    fun aLateReplyFails() {
        val offer = offer()
        val reply = answer(offer.qrText).value().qrText
        assertEquals(PairingFailure.EXPIRED, Pairing.finish(offer, reply, now + Pairing.OFFER_LIFETIME_SECONDS + 1).reason())
    }

    @Test
    fun aReplyFromOtherKeysFails() {
        // Someone with the right device ID but other keys answers instead of B.
        val impostor = PairingIdentity("instance-1", "mehyar", "dev_b", DeviceKeys.generate())
        val offer = offer()
        roster[impostor.deviceId] = b.keys.publicKeys
        val wrong = Pairing.answer(impostor, offer.qrText, roster::get, now)
        // It can't read the challenge, which was sealed to B's real key, nor match B's signature.
        assertEquals(PairingFailure.INVALID, wrong.reason())
    }

    @Test
    fun stepsCantBeSwapped() {
        val offer = offer()
        val reply = answer(offer.qrText).value().qrText
        assertEquals(PairingFailure.WRONG_STEP, answer(reply).reason())
        assertEquals(PairingFailure.WRONG_STEP, Pairing.finish(offer(), offer.qrText, now).reason())
        assertTrue(Pairing.isOffer(offer.qrText))
        assertFalse(Pairing.isOffer(reply))
        assertEquals(PairingFailure.NOT_A_PAIRING_CODE, answer("selfpush://enroll?key=x").reason())
        assertEquals(PairingFailure.NOT_A_PAIRING_CODE, answer("SELFPUSH-PAIR:!!").reason())
        assertEquals(PairingFailure.NOT_A_PAIRING_CODE, answer("SELFPUSH-PAIR:AQE").reason())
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

    private fun ByteArray.containsRun(run: ByteArray): Boolean =
        (0..size - run.size).any { start -> run.indices.all { this[start + it] == run[it] } }
}
