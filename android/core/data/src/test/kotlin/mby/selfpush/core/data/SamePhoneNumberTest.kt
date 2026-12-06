package mby.selfpush.core.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SamePhoneNumberTest {
    @Test
    fun internationalAndNationalFormsMatch() {
        assertTrue(samePhoneNumber("+49 151 23456789", "015123456789"))
        assertTrue(samePhoneNumber("+4915123456789", "+49 (151) 234-56789"))
    }

    @Test
    fun differentNumbersDoNot() {
        assertFalse(samePhoneNumber("+4915123456789", "+4915123456780"))
    }

    @Test
    fun shortCodesAndNamedSendersMatchOnlyAsWritten() {
        assertTrue(samePhoneNumber("DHL", "dhl"))
        assertFalse(samePhoneNumber("22000", "0022000"))
        assertFalse(samePhoneNumber("Bank1234567", "1234567"))
    }
}
