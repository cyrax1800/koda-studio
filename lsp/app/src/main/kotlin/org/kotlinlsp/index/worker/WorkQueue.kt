package org.kotlinlsp.index.worker

import java.util.LinkedList
import java.util.Queue
import java.util.Stack
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class WorkQueue<T> {
    private val scanQueue: Queue<T> = LinkedList()
    private val editQueue: Stack<T> = Stack()
    private val indexQueue: Queue<T> = LinkedList()
    private val mutex = ReentrantLock()
    private val notEmpty = mutex.newCondition()
    private val notFullEdit = mutex.newCondition()
    private val notFullIndex = mutex.newCondition()
    private val notFullScan = mutex.newCondition()
    private var stopped = false
    private var stopItem: T? = null

    companion object {
        const val MAX_EDIT_SIZE = 20
        const val MAX_INDEX_SIZE = 100
        const val MAX_SCAN_SIZE = 100
    }

    fun stop(item: T) {
        mutex.withLock {
            stopped = true
            stopItem = item
            scanQueue.clear()
            editQueue.clear()
            indexQueue.clear()
            notEmpty.signalAll()
            notFullEdit.signalAll()
            notFullIndex.signalAll()
            notFullScan.signalAll()
        }
    }

    fun putEditQueue(item: T) {
        mutex.withLock {
            while (!stopped && editQueue.size >= MAX_EDIT_SIZE) {
                notFullEdit.await()
            }
            if (stopped) return
            editQueue.push(item)
            notEmpty.signal()
        }
    }

    fun putIndexQueue(item: T) {
        mutex.withLock {
            while (!stopped && indexQueue.size >= MAX_INDEX_SIZE) {
                notFullIndex.await()
            }
            if (stopped) return
            indexQueue.offer(item)
            notEmpty.signal()
        }
    }

    fun putScanQueue(item: T) {
        mutex.withLock {
            while (!stopped && scanQueue.size >= MAX_SCAN_SIZE) {
                notFullScan.await()
            }
            if (stopped) return
            scanQueue.offer(item)
            notEmpty.signal()
        }
    }

    fun take(): T = mutex.withLock {
        while (!stopped && editQueue.isEmpty() && indexQueue.isEmpty() && scanQueue.isEmpty()) {
            notEmpty.await()
        }

        if (stopped) {
            return@withLock stopItem!!
        }

        if (scanQueue.isNotEmpty()) {
            val item = scanQueue.poll()
            notFullScan.signal()
            return@withLock item
        }

        if (editQueue.isNotEmpty()) {
            val item = editQueue.pop()
            notFullEdit.signal()
            return@withLock item
        }

        val item = indexQueue.poll()
        notFullIndex.signal()
        return@withLock item
    }
}
