package dev.kotrace

import kotlin.coroutines.CoroutineContext

actual interface ThreadMirrorElement<S> : CoroutineContext.Element {
    actual fun updateThreadContext(context: CoroutineContext): S
    actual fun restoreThreadContext(context: CoroutineContext, oldState: S)
}
