package local.tv.client

import org.junit.Assert.*
import org.junit.Test

class PhoneNumberTest {
    @Test fun russianMobileHasOneCountryCode() {
        for (raw in listOf("8 (912) 345-67-89", "79123456789", "+7 912 345 67 89", "9123456789")) {
            assertEquals("+79123456789", phoneNumber(raw))
        }
    }

    @Test fun invalidOrIncompleteNumbersAreRejectedInsteadOfRewritten() {
        for (raw in listOf("", "+7", "891", "7912345678", "8912345678", "+7912345678",
            "+791234567890", "791234567890", "8 912 345 67 890", "0000000000", "91234567890", "+01234567890",
            "++79123456789", "79+123456789", "abc9123456789", "9123456789#1", "+1234567890123456")) {
            assertNull(raw, phoneNumber(raw))
        }
    }

    @Test fun explicitInternationalNumbersKeepTheirCountryCode() {
        assertEquals("+995555123456", phoneNumber("+995 555 123 456"))
        assertEquals("+819012345678", phoneNumber("+81 90 1234 5678"))
        assertEquals("+33123456789", phoneNumber("+33 1 23 45 67 89"))
        assertEquals("+4512345678", phoneNumber("+45 12 34 56 78"))
    }
}
