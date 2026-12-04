package com.intellij.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.jetbrains.annotations.ApiStatus
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

@ApiStatus.Internal
object IntelliJCoroutinesFacade {

    val canUseIntelliJCoroutines: Boolean = false

    fun currentThreadCoroutineContext(): CoroutineContext? {
        return null
    }

    @Throws(InterruptedException::class)
    fun <T> runBlockingWithParallelismCompensation(
        context: CoroutineContext,
        block: suspend CoroutineScope.() -> T
    ): T {
        @Suppress("RAW_RUN_BLOCKING")
        return runBlocking(context, block)
    }

    fun <T> runAndCompensateParallelism(timeout: Duration, action: () -> T): T {
        return action()
    }
}
