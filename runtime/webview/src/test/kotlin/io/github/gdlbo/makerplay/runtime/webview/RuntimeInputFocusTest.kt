package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.runtime.webview.internal.input.RuntimeInputFocus
import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeInputFocusTest {
    @Test
    fun `focus is restored once when input becomes enabled and after overlays close`() {
        val pending = mutableListOf<Runnable>()
        var requests = 0
        var clears = 0
        val focus = RuntimeInputFocus(
            post = { pending.add(it) },
            remove = { pending.remove(it) },
            requestFocus = { requests++ },
            clearFocus = { clears++ },
        )

        focus.update(false)
        focus.update(false)
        assertEquals(1, clears)
        focus.update(true)
        focus.update(true)
        assertEquals(1, pending.size)
        pending.removeAt(0).run()
        assertEquals(1, requests)

        focus.update(true)
        assertEquals(0, pending.size)
        focus.update(false)
        focus.update(true)
        pending.removeAt(0).run()
        assertEquals(2, clears)
        assertEquals(2, requests)
    }

    @Test
    fun `disabled or released view cannot restore pending focus`() {
        val pending = mutableListOf<Runnable>()
        var requests = 0
        val focus = RuntimeInputFocus(
            post = { pending.add(it) },
            remove = { pending.remove(it) },
            requestFocus = { requests++ },
            clearFocus = {},
        )

        focus.update(true)
        val stale = pending.single()
        focus.update(false)
        assertEquals(0, pending.size)
        stale.run()
        assertEquals(0, requests)

        focus.update(true)
        focus.dispose()
        assertEquals(0, pending.size)
        stale.run()
        assertEquals(0, requests)
    }
}
