package io.github.gdlbo.makerplay.runtime.webview.internal.input

internal class RuntimeInputFocus(
    private val post: (Runnable) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val requestFocus: () -> Unit,
    private val clearFocus: () -> Unit,
) {
    private var enabled: Boolean? = null
    private val restoreFocus = Runnable {
        if (enabled == true) requestFocus()
    }

    fun update(inputEnabled: Boolean) {
        if (enabled == inputEnabled) return
        enabled = inputEnabled
        remove(restoreFocus)
        if (inputEnabled) {
            post(restoreFocus)
        } else {
            clearFocus()
        }
    }

    fun dispose() {
        enabled = false
        remove(restoreFocus)
    }
}
