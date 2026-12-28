package io.daytrace.app

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Requires the actual Android Keystore provider and an isolated debug installation. */
@RunWith(AndroidJUnit4::class)
class DeviceLockTest {
    @Test fun verifierSurvivesRecreateAndRejectsWrongInput() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var guard: Guard
            scenario.onActivity { activity ->
                check(activity.packageName.endsWith(".debug"))
                guard = Guard(activity)
            }
            check(!guard.enabled) { "Requires a disposable test installation with no lock" }
            val before = guard.prefs.all
            check("biometric" !in before || before["biometric"] == false)
            val password = UUID.randomUUID().toString()
            try {
                runBlocking { guard.enable(password) }
                assertTrue(guard.enabled)
                assertTrue(guard.hide)
                assertFalse(guard.prefs.all.values.any { it.toString().contains(password) })
                scenario.recreate()
                scenario.onActivity { guard = Guard(it) }
                assertTrue(guard.enabled)
                runBlocking {
                    assertFalse(guard.checkPassword(password + "x"))
                    assertTrue(guard.checkPassword(password))
                }
            } finally {
                runBlocking { guard.disable() }
                val edit = guard.prefs.edit()
                if ("hide" in before) edit.putBoolean("hide", before["hide"] as Boolean)
                else edit.remove("hide")
                if ("biometric" in before) edit.putBoolean("biometric", false)
                check(edit.commit())
            }
            assertFalse(guard.enabled)
        }
    }
}
