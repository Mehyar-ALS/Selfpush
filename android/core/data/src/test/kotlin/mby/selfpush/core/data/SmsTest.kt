package mby.selfpush.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmsTest {
    @Test
    fun findsOneTimeCodes() {
        assertEquals("482913", SmsCodes.find("Your verification code is 482913"))
        assertEquals("579165", SmsCodes.find("eBay: Ihr Sicherheitscode lautet 579165. Bitte nicht weitergeben."))
        assertEquals("839076", SmsCodes.find("Dein Ring Sicherheitscode lautet: 839076."))
        assertEquals("123456", SmsCodes.find("123-456 is your code"))
        assertEquals("4821", SmsCodes.find("PIN 4821"))
    }

    @Test
    fun ignoresNumbersThatAreNotCodes() {
        assertNull(SmsCodes.find("Hi there, how are you?"))
        assertNull(SmsCodes.find("Call +447464918085 back"))
        assertNull(SmsCodes.find("Missed call 2026-09-26 15:11"))
        assertNull(SmsCodes.find("Texts cost GBP1.40/min or 10.50 a month"))
        assertNull(SmsCodes.find("Your parcel 123456789012 is on its way"))
    }
}
