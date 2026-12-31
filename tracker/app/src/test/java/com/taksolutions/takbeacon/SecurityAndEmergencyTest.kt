package com.taksolutions.takbeacon

import com.taksolutions.takbeacon.bridge.AtakProfile
import com.taksolutions.takbeacon.bridge.ProfileTrust
import com.taksolutions.takbeacon.data.BeaconSettings
import com.taksolutions.takbeacon.data.ServerConfig
import com.taksolutions.takbeacon.data.Transport
import com.taksolutions.takbeacon.mdm.ManagedConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndEmergencyTest {

    // --- emergency_enabled (issue #2) -----------------------------------------

    @Test fun emergencyKeyParses() {
        val off = ManagedConfig.parse(mapOf("emergency_enabled" to false)) { null }!!
        assertEquals(false, off.emergencyEnabled)
        assertTrue(ManagedConfig.FIELD_EMERGENCY_ENABLED in off.managedFields)
        assertEquals(false, ManagedConfig.parse(mapOf("emergency_enabled" to "false")) { null }!!.emergencyEnabled)
        assertEquals(true, ManagedConfig.parse(mapOf("emergency_enabled" to true)) { null }!!.emergencyEnabled)
        // Unset is "not managed": the app treats it as on.
        val unset = ManagedConfig.parse(mapOf("show_contacts" to true)) { null }!!
        assertNull(unset.emergencyEnabled)
        assertFalse(ManagedConfig.FIELD_EMERGENCY_ENABLED in unset.managedFields)
    }

    @Test fun emergenciesOnByDefault() {
        assertTrue(BeaconSettings(uid = "u", callsign = "c").emergencyEnabled)
    }

    // --- profiles from ATAK: what an approved ATAK may change silently -------

    private fun profile(host: String = "tak.example.com", port: Int = 8089, uid: String? = "ANDROID-1") = AtakProfile(
        serverName = "TAK", host = host, port = port, transport = Transport.SSL,
        clientP12 = byteArrayOf(1), clientPassword = "pw", trustP12 = null, trustPassword = null,
        callsign = "Alpha", uid = uid, team = null, role = null,
    )

    private fun server(source: String = ProfileTrust.SOURCE_ATAK, managed: Boolean = false) =
        ServerConfig(id = "s1", name = "TAK", host = "tak.example.com", port = 8089, source = source, managed = managed)

    @Test fun approvedAtakUpdatesItsOwnServerSilently() {
        assertTrue(ProfileTrust.appliesSilently(true, server(), "ANDROID-1", profile()))
        // No UID in the push leaves the beacon's alone.
        assertTrue(ProfileTrust.appliesSilently(true, server(), "ANDROID-1", profile(uid = null)))
    }

    @Test fun newServersAlwaysNeedReview() {
        // Any plugin in ATAK runs as ATAK: approval must not let one add a server.
        assertFalse(ProfileTrust.appliesSilently(true, null, "ANDROID-1", profile(host = "evil.example.net")))
        assertFalse(ProfileTrust.appliesSilently(false, null, "ANDROID-1", profile()))
    }

    @Test fun serversNotFromAtakNeedReview() {
        assertFalse(ProfileTrust.appliesSilently(true, server(source = "manual"), "ANDROID-1", profile()))
        assertFalse(ProfileTrust.appliesSilently(true, server(source = "QR"), "ANDROID-1", profile()))
        assertFalse(ProfileTrust.appliesSilently(true, server(managed = true), "ANDROID-1", profile()))
    }

    @Test fun uidChangeNeedsReview() {
        assertFalse(ProfileTrust.appliesSilently(true, server(), "ANDROID-1", profile(uid = "SPOOFED")))
    }

    @Test fun unapprovedAtakAlwaysNeedsReview() {
        assertFalse(ProfileTrust.appliesSilently(false, server(), "ANDROID-1", profile()))
    }
}
