package org.kotlinlsp.common

import com.intellij.openapi.diagnostic.ExceptionWithAttachments
import com.intellij.openapi.progress.util.AbstractProgressIndicatorBase
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

private val key = Key.create<ReentrantReadWriteLock>("org.kotlinlsp.rwlock")
private val lock = ReentrantReadWriteLock()

fun Project.registerRWLock() {
    putUserData(key, lock)
}

fun <T> Project.read(fn: () -> T): T {
    val lock = getUserData(key)!!
    return lock.read { withAttachmentsLogged(fn) }
}

private inline fun <T> withAttachmentsLogged(fn: () -> T): T = try {
    fn()
} catch (e: Throwable) {
    if (e is ExceptionWithAttachments) {
        e.attachments.forEach { warn("${e.message} [${it.path}]: ${it.displayText.take(2000)}") }
    }
    throw e
}

fun Project.readHeldWhileWriteWaits(): Boolean {
    val lock = getUserData(key)!!
    return lock.readHoldCount > 0 && lock.hasQueuedThreads()
}

fun <T> Project.write(fn: () -> T): T {
    val lock = getUserData(key)!!
    cancelBackgroundReads()
    return lock.write(fn)
}

private val backgroundReads: MutableSet<AbstractProgressIndicatorBase> = ConcurrentHashMap.newKeySet()

fun <T> Project.cancellableRead(isCanceled: () -> Boolean = { false }, fn: () -> T): T {
    val indicator = object : AbstractProgressIndicatorBase() {
        override fun isCanceled(): Boolean = super.isCanceled() || isCanceled()
    }
    backgroundReads += indicator
    try {
        var result: Result<T>? = null
        ProgressManager.getInstance().executeProcessUnderProgress({ result = runCatching { read(fn) } }, indicator)
        return result!!.getOrThrow()
    } finally {
        backgroundReads -= indicator
    }
}

fun cancelBackgroundReads() {
    backgroundReads.forEach { it.cancel() }
}

fun isCancellation(e: Throwable): Boolean =
    generateSequence(e) { it.cause }.take(10).any { it is ProcessCanceledException || it is java.util.concurrent.CancellationException }
