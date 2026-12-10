package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.permissions.PermissionsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read app name from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Game Macro", appName)
    }

    @Test
    fun `compatibility diagnostics reports accurate Android 14 plus capabilities`() {
        val report = PermissionsManager.getCompatibilityReport()
        assertTrue(report.supportsGestureDispatch)
        assertTrue(report.supportsAccessibilityMotionCapture)
        assertFalse(report.supportsPassiveGlobalCapture)
        assertTrue(report.maxSimultaneousStrokes > 0)
    }
}
