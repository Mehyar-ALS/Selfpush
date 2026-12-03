package mby.selfpush.core.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvelopesTest {
    private val now = 1_800_000_000L
    private val a = PairingIdentity("instance-1", "mehyar", "dev_a", DeviceKeys.generate())
    private val b = PairingIdentity("instance-1", "mehyar", "dev_b", DeviceKeys.generate())
    private val c = PairingIdentity("instance-1", "mehyar", "dev_c", DeviceKeys.generate())
    private val accepted = mutableMapOf(a.deviceId to a.keys.publicKeys, c.deviceId to c.keys.publicKeys)
    private val id = Envelopes.newMessageId()
    private val payload = Payload("test", "hello".encodeToByteArray())

    private fun seal(to: PairingIdentity = b, from: PairingIdentity = a, issued: Long = now, expires: Long = now + 3600) =
        Envelopes.seal(from, PairedPeer(to.deviceId, to.keys.publicKeys), id, issued, expires, payload)

    private fun open(
        envelope: ByteArray,
        me: PairingIdentity = b,
        from: String = a.deviceId,
        messageId: ByteArray = id,
        at: Long = now,
    ) = Envelopes.open(me, from, messageId, envelope, accepted::get, at)

    private fun EnvelopeResult.reason() = (this as? EnvelopeResult.Failed)?.reason

    @Test
    fun theRecipientOpensWhatTheSenderSealed() {
        val opened = (open(seal()) as EnvelopeResult.Opened).envelope
        assertEquals("dev_a", opened.senderId)
        assertArrayEquals(id, opened.messageId)
        assertEquals("test", opened.payload.type)
        assertEquals("hello", opened.payload.body.decodeToString())
        assertEquals(now + 3600, opened.expiresAt)
    }

    @Test
    fun eachRecipientGetsItsOwnEnvelope() {
        val toB = seal(to = b)
        val toC = seal(to = c)
        assertFalse(toB.contentEquals(toC))
        // B's envelope can't be opened by C, and reports that it was meant for someone else.
        assertEquals(EnvelopeFailure.NOT_FOR_THIS_DEVICE, open(toB, me = c).reason())
        accepted[b.deviceId] = b.keys.publicKeys
        assertTrue(open(toC, me = c) is EnvelopeResult.Opened)
    }

    @Test
    fun theServersRoutingMustMatchTheEnvelope() {
        val envelope = seal()
        assertEquals(EnvelopeFailure.NOT_FOR_THIS_DEVICE, open(envelope, from = "dev_c").reason())
        assertEquals(EnvelopeFailure.NOT_FOR_THIS_DEVICE, open(envelope, messageId = Envelopes.newMessageId()).reason())
        val elsewhere = PairingIdentity("instance-2", "mehyar", "dev_b", b.keys)
        assertEquals(EnvelopeFailure.NOT_FOR_THIS_DEVICE, open(envelope, me = elsewhere).reason())
    }

    @Test
    fun onlyAcceptedSendersAreBelieved() {
        val envelope = seal()
        accepted.remove(a.deviceId)
        assertEquals(EnvelopeFailure.UNKNOWN_SENDER, open(envelope).reason())
        // The sender's ID with other keys, as a server substituting keys would present it.
        accepted[a.deviceId] = DeviceKeys.generate().publicKeys
        assertEquals(EnvelopeFailure.UNKNOWN_SENDER, open(envelope).reason())
    }

    @Test
    fun aForgedEnvelopeFails() {
        // C signs an envelope claiming to come from A.
        val impostor = PairingIdentity("instance-1", "mehyar", "dev_a", c.keys)
        val forged = Envelopes.seal(impostor, PairedPeer(b.deviceId, b.keys.publicKeys), id, now, now + 3600, payload)
        assertEquals(EnvelopeFailure.UNKNOWN_SENDER, open(forged).reason())
    }

    @Test
    fun everyChangedByteFails() {
        val envelope = seal()
        for (i in envelope.indices) {
            val changed = envelope.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            assertTrue("byte $i accepted", open(changed) is EnvelopeResult.Failed)
        }
        assertEquals(EnvelopeFailure.MALFORMED, open(envelope.copyOf(envelope.size - 1)).reason())
        assertEquals(EnvelopeFailure.MALFORMED, open(envelope + 0).reason())
        assertEquals(EnvelopeFailure.MALFORMED, open(ByteArray(0)).reason())
    }

    @Test
    fun envelopesExpire() {
        val envelope = seal(expires = now + 60)
        assertTrue(open(envelope, at = now + 60 + Envelopes.CLOCK_SKEW_SECONDS) is EnvelopeResult.Opened)
        assertEquals(EnvelopeFailure.EXPIRED, open(envelope, at = now + 61 + Envelopes.CLOCK_SKEW_SECONDS).reason())
        // Issued too far ahead of this device's clock.
        assertEquals(EnvelopeFailure.EXPIRED, open(envelope, at = now - Envelopes.CLOCK_SKEW_SECONDS - 1).reason())
    }

    @Test
    fun anEnvelopeIsNotAPairingMessage() {
        val envelope = seal()
        val signature = readFields(envelope, 1)!!.last()
        assertFalse(DeviceCrypto.verify(a.keys.publicKeys, SignatureDomain.PAIRING_TRANSCRIPT, envelope, signature))
        assertEquals(PairingFailure.NOT_A_PAIRING_CODE, Pairing.scan(b, "SELFPUSH-PAIR:" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(envelope), accepted::get, now).let { (it as PairingResult.Failure).reason })
    }

    @Test
    fun payloadsAreBounded() {
        val big = Payload("test", ByteArray(Envelopes.MAX_BODY_SIZE + 1))
        val failed = runCatching {
            Envelopes.seal(a, PairedPeer(b.deviceId, b.keys.publicKeys), id, now, now + 60, big)
        }
        assertTrue(failed.isFailure)
        assertTrue(runCatching { Payload("Test Type", ByteArray(0)) }.isFailure)
    }
}
