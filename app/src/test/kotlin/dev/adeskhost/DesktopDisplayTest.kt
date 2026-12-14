package dev.adeskhost

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopDisplayTest {
    @Test
    fun stagingWaitsForNativeLauncherOnExactlyTheSelectedSecondaryDisplay() {
        val gate = DesktopDisplayGate()
        assertThrows(IllegalArgumentException::class.java) { gate.select(0) }
        gate.select(4)
        assertFalse(gate.accepts(0))
        assertFalse(gate.accepts(4))
        assertFalse(gate.activate(IDesktopAccess.DESKTOP_UNAVAILABLE))
        assertFalse(gate.activate(IDesktopAccess.LAUNCHER_WRONG_DISPLAY))
        assertFalse(gate.activate(0))
        assertFalse(gate.activate(5))
        assertFalse(gate.accepts(4))
        assertTrue(gate.activate(4))
        assertTrue(gate.accepts(4))
        assertFalse(gate.accepts(0))
        assertFalse(gate.accepts(5))
        gate.close()
        assertFalse(gate.accepts(4))
    }

    @Test
    fun nativeModeLossClosesTheGateUntilANewDesktopOpens() {
        val gate = DesktopDisplayGate()
        gate.select(4)
        assertTrue(gate.activate(4))
        assertFalse(gate.confirmMode(5, false))
        assertTrue(gate.confirmMode(4, true))
        assertFalse(gate.confirmMode(4, false))
        assertFalse(gate.accepts(4))
        assertFalse(gate.confirmMode(4, true))
        assertFalse(gate.activate(4))
    }

    @Test
    fun translatesRfbButtonsAndWheelWithoutHoldingScrollBits() {
        assertEquals(DesktopPointer(1, 0), desktopPointer(0, 1))
        assertEquals(DesktopPointer(2, 1), desktopPointer(0, 4 or 8))
        assertEquals(DesktopPointer(4, 0), desktopPointer(8, 2 or 8))
        assertEquals(DesktopPointer(0, -1), desktopPointer(0, 16))
    }

    @Test
    fun mapsTypingAndNavigationAndExcludesPhoneControls() {
        assertEquals(DesktopKey(KeyEvent.KEYCODE_A, shift = true), DesktopKeys.fromKeysym('A'.code))
        assertEquals(DesktopKey(KeyEvent.KEYCODE_1, shift = true), DesktopKeys.fromKeysym('!'.code))
        assertEquals(DesktopKey(KeyEvent.KEYCODE_BACKSLASH, shift = true), DesktopKeys.fromKeysym('|'.code))
        assertEquals(DesktopKey(KeyEvent.KEYCODE_MOVE_HOME), DesktopKeys.fromKeysym(0xff50))
        assertNull(DesktopKeys.fromKeysym(0x1008ff2a))
        assertFalse(DesktopKeys.allowed(KeyEvent.KEYCODE_POWER))
        assertFalse(DesktopKeys.allowed(KeyEvent.KEYCODE_HOME))
        assertFalse(DesktopKeys.allowed(KeyEvent.KEYCODE_APP_SWITCH))
    }
}
