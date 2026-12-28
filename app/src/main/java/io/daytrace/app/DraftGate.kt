package io.daytrace.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Called on the UI dispatcher. A refresh and the first tap share one read.
 * Subsequent taps don't replace the selected date or open a second editor. */
internal class DraftGate(
    private val scope: CoroutineScope,
    private val load: suspend () -> Entry?,
    private val observed: (Entry?) -> Unit,
    private val fail: (Throwable) -> Unit
) {
    private var loading = false
    private var waiting: ((Entry?) -> Unit)? = null

    fun read(action: ((Entry?) -> Unit)? = null) {
        if (waiting == null) waiting = action
        if (loading) return
        loading = true
        scope.launch {
            try {
                val value = load()
                observed(value)
                waiting?.invoke(value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            } finally {
                waiting = null
                loading = false
            }
        }
    }
}

internal fun lockDue(enabled: Boolean, leftAt: Long?, now: Long, delaySeconds: Int): Boolean =
    enabled && leftAt != null && (now < leftAt || now - leftAt >= delaySeconds * 1000L)
