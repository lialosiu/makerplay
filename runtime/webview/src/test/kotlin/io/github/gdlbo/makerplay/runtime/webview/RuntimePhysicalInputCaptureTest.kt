package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.input.GameAction
import io.github.gdlbo.makerplay.input.LogicalInputSnapshot
import io.github.gdlbo.makerplay.input.PhysicalKeyAction
import io.github.gdlbo.makerplay.runtime.webview.internal.input.RuntimePhysicalInputCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimePhysicalInputCaptureTest {
    @Test
    fun `disabled gamepad mapping ignores buttons dpad and axes but preserves keyboard input`() {
        val snapshots = mutableListOf<LogicalInputSnapshot>()
        val capture = RuntimePhysicalInputCapture(
            gamepadMappingEnabled = false,
            onChanged = snapshots::add,
        )

        assertTrue(capture.onKey("keyboard", 21, PhysicalKeyAction.DOWN, 0, source = 0x00000101))
        val keyboardSnapshot = snapshots.single()
        for (action in PhysicalKeyAction.entries) {
            assertFalse(capture.onKey("pad", 96, action, 0))
            assertFalse(capture.onKey("pad", 21, action, 0, source = 0x00000401))
            assertFalse(capture.onKey("pad", 66, action, 0, source = 0x01000010))
            assertFalse(capture.onKey("pad", 19, action, 0, source = 0x00000201))
        }
        assertFalse(capture.onAxes("pad", x = 1f, y = -1f, hatX = -1f, hatY = 1f))
        assertFalse(capture.onAxes("pad", x = 0f, y = 0f))
        assertEquals(listOf(keyboardSnapshot), snapshots)
        assertEquals(setOf(GameAction.LEFT), keyboardSnapshot.pressedActions)
        assertEquals(setOf(21), keyboardSnapshot.pressedKeyCodes)

        assertTrue(capture.onKey("keyboard", 21, PhysicalKeyAction.UP, 0, source = 0x00000101))
        assertTrue(snapshots.last().pressedActions.isEmpty())
        assertTrue(snapshots.last().pressedKeyCodes.isEmpty())
    }

    @Test
    fun `gamepad mapping remains enabled by default`() {
        val snapshots = mutableListOf<LogicalInputSnapshot>()
        val capture = RuntimePhysicalInputCapture(onChanged = snapshots::add)

        assertTrue(capture.onKey("pad", 96, PhysicalKeyAction.DOWN, 0, source = 0x00000401))
        assertTrue(capture.onAxes("pad", x = 1f, y = 0f))
        assertEquals(setOf(GameAction.OK, GameAction.RIGHT), snapshots.last().pressedActions)

        capture.onKey("pad", 96, PhysicalKeyAction.UP, 0, source = 0x00000401)
        capture.onAxes("pad", x = 0f, y = 0f)
        assertTrue(snapshots.last().pressedActions.isEmpty())
        assertTrue(snapshots.last().pressedKeyCodes.isEmpty())
    }

    @Test
    fun `supported events publish merged snapshots and clear releases them`() {
        val snapshots = mutableListOf<LogicalInputSnapshot>()
        val capture = RuntimePhysicalInputCapture(onChanged = snapshots::add)

        assertTrue(capture.onKey("device:1", 21, PhysicalKeyAction.DOWN, repeatCount = 0))
        assertTrue(capture.onAxes("device:2", x = 0f, y = 0.8f))
        assertEquals(setOf(GameAction.LEFT, GameAction.DOWN), snapshots.last().pressedActions)

        capture.clearAll()

        assertEquals(emptySet<GameAction>(), snapshots.last().pressedActions)
    }

    @Test
    fun `unknown key is observed without publishing a state change`() {
        val snapshots = mutableListOf<LogicalInputSnapshot>()
        val capture = RuntimePhysicalInputCapture(onChanged = snapshots::add)

        assertFalse(capture.onKey("device:1", 999, PhysicalKeyAction.DOWN, repeatCount = 0))

        assertTrue(snapshots.isEmpty())
    }

    @Test
    fun `repeat and unchanged axis samples do not republish logical state`() {
        val snapshots = mutableListOf<LogicalInputSnapshot>()
        val capture = RuntimePhysicalInputCapture(onChanged = snapshots::add)

        capture.onKey("device:1", 21, PhysicalKeyAction.DOWN, repeatCount = 0)
        capture.onKey("device:1", 21, PhysicalKeyAction.DOWN, repeatCount = 1)
        capture.onAxes("device:2", x = 0.8f, y = 0f)
        capture.onAxes("device:2", x = 0.8f, y = 0f)

        assertEquals(2, snapshots.size)
    }
}
