package com.gmch.codexremote

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gmch.codexremote.app.EnvironmentStore
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run on opposite sides of an upgrade with -e fromVersion and -e toVersion.
 * Only synthetic pairing records are used. A wrong version is a failure, not a pass. */
@RunWith(AndroidJUnit4::class)
class StoreUpgradeDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
    private val namespace = "pairing_upgrade"
    private val app = TestPrefsApp(namespace).also { it.attach(context) }
    private val vault = Vault(app)
    private val profile = ConnectionProfile("fixture", true, "jump.invalid", 22, "device",
        "work.invalid", 22, "user", "/work", environmentId = "upgrade", configVersion = 2)

    private fun expect(arg: String) {
        assumeTrue("Explicit two-package upgrade fixture required", args.containsKey("fromVersion") && args.containsKey("toVersion"))
        assertNotEquals(args.getString("fromVersion"), args.getString("toVersion"))
        assertEquals(args.getString(arg), version)
    }

    @Test fun seedPairing() {
        expect("fromVersion")
        vault.put("profile", profile.json().toString())
        vault.put(DeviceIdentity.SLOT, DeviceIdentity("fixture-private", "fixture-public").json())
        vault.put("host:jump.invalid", "jump-pin")
        vault.put("host:work.invalid", "target-pin")
        vault.put("upgrade-source", version)
    }

    @Test fun verifyPairing() {
        expect("toVersion")
        try {
            assertEquals(args.getString("fromVersion"), vault.get("upgrade-source"))
            val settings = EnvironmentStore.forApp(app).refresh()
            assertTrue(settings.saved)
            assertEquals(profile, settings.profile)
            assertEquals("fixture-public", DeviceIdentity.read(vault)?.publicKey)
            assertEquals("fixture-private", DeviceIdentity.read(vault)?.privateKey)
            assertEquals("jump-pin", vault.get("host:jump.invalid"))
            assertEquals("target-pin", vault.get("host:work.invalid"))
        } finally {
            app.noBackupFilesDir.deleteRecursively()
            context.deleteSharedPreferences("pockethelm_test_$namespace-vault")
        }
    }
}
