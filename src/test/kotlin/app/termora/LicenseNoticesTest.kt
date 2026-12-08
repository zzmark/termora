package app.termora

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LicenseNoticesTest {
    @Test
    fun loadsBundledLicenseAndThirdPartyNotices() {
        val license = LicenseNotices.load("LICENSE")
        assertTrue("GNU AFFERO GENERAL PUBLIC LICENSE" in license)
        assertTrue("Version 3" in license)

        val thirdParty = LicenseNotices.load("THIRDPARTY")
        assertTrue("aircompressor-v3" in thirdParty)
        assertFalse("mixpanel-java" in thirdParty)
    }
}
