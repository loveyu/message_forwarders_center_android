package info.loveyu.mfca.queue

import info.loveyu.mfca.config.models.BackoffType
import info.loveyu.mfca.config.models.MemoryQueueConfig
import info.loveyu.mfca.config.models.OverflowStrategy
import info.loveyu.mfca.deadletter.DeadLetterHandler
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 内存队列实现（有界容量 + 异步退避重入，避免单 Worker 队头阻塞）。
 */
class MemoryQueue(
    override val name: String,
    private val config: MemoryQueueConfig,
) : Queue {

    override val type: QueueType = QueueType.memory

    private val queueLock = Object()
    private val queue =
        PriorityBlockingQueue<QueueItem>(
            config.capacity.coerceAtLeast(1),
            compareByDescending<QueueItem> { it.priority }.thenBy { it.enqueuedAt },
        )

    private val lifecycleLock = Any()
    private val counter = AtomicInteger(0)
    private val pendingRetryCount = AtomicInteger(0)
    private val clearGeneration = AtomicLong(0L)
    private var pendingScope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val started = AtomicBoolean(false)
    @Volatile private var stopped = false
    @Volatile private var consumer: QueueConsumer? = null
    @Volatile private var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val workers = mutableListOf<Job>()
    @Volatile private var wakeSignal = Channel<Unit>(Channel.CONFLATED)

    companion object {
        private const val BLOCK_ENQUEUE_TIMEOUT_MS = 5_000L
    }

    override fun enqueue(item: QueueItem): Boolean {
        val delayMs = item.nextAttemptAt - System.currentTimeMillis()
        if (delayMs > 0L) {
            return scheduleDelayedEnqueue(item, delayMs)
        }
        return enqueueInternal(item, releasePendingSlot = null)
    }

    /** 尊重 QueueItem.nextAttemptAt（如 queue.delay / onFailureQueue.delay），异步延迟后再投入就绪队列。 */
    private fun scheduleDelayedEnqueue(item: QueueItem, delayMs: Long): Boolean {
        if (item.isDeadLetter) {
            LogManager.logWarn("QUEUE", "Rejected dead-letter item in queue $name")
            return false
        }
        val cap = config.capacity.coerceAtLeast(1)
        val expectedGen: Long
        val targetPendingScope: CoroutineScope
        synchronized(queueLock) {
            if (stopped) return false
            if (counter.get() + pendingRetryCount.get() >= cap) {
                if (config.overflow == OverflowStrategy.dropOldest) {
                    val dropped = queue.poll() ?: return false
                    counter.decrementAndGet()
                } else {
                    LogManager.logWarn("QUEUE", "Memory queue $name dropped delayed item (overflow)")
                    return false
                }
            }
            pendingRetryCount.incrementAndGet()
            expectedGen = clearGeneration.get()
            targetPendingScope = pendingScope
        }
        val slotHeld = AtomicBoolean(true)
        fun releaseSlotLocked() {
            if (slotHeld.compareAndSet(true, false)) {
                pendingRetryCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                queueLock.notifyAll()
            }
        }
        fun releaseSlot() {
            if (slotHeld.get()) {
                synchronized(queueLock) { releaseSlotLocked() }
            }
        }
        val job =
            targetPendingScope.launch {
                try {
                    delay(delayMs)
                    if (stopped || clearGeneration.get() != expectedGen) return@launch
                    enqueueInternal(
                        item.copy(nextAttemptAt = System.currentTimeMillis()),
                        releasePendingSlot = ::releaseSlotLocked,
                        expectedClearGen = expectedGen,
                    )
                } finally {
                    releaseSlot()
                }
            }
        job.invokeOnCompletion { releaseSlot() }
        return true
    }

    private fun enqueueInternal(
        item: QueueItem,
        releasePendingSlot: (() -> Unit)?,
        expectedClearGen: Long? = null,
    ): Boolean {
        if (item.isDeadLetter) {
            LogManager.logWarn("QUEUE", "Rejected dead-letter item in queue $name")
            return false
        }
        val cap = config.capacity.coerceAtLeast(1)
        synchronized(queueLock) {
            releasePendingSlot?.invoke()
            if (stopped) return false
            if (expectedClearGen != null && clearGeneration.get() != expectedClearGen) return false
            if (counter.get() + pendingRetryCount.get() >= cap) {
                when (config.overflow) {
                    OverflowStrategy.dropOldest -> {
                        val dropped = queue.poll()
                        if (dropped == null) {
                            LogManager.logWarn("QUEUE", "Memory queue $name dropped item (all slots held by pending retries)")
                            return false
                        }
                        counter.decrementAndGet()
                        queue.offer(item)
                        counter.incrementAndGet()
                    }
                    OverflowStrategy.dropNew -> {
                        LogManager.logWarn("QUEUE", "Memory queue $name dropped item (overflow)")
                        return false
                    }
                    OverflowStrategy.block -> {
                        // 在队列满时限时等待消费者释放槽位，防止无界膨胀导致 OOM
                        val deadline = System.currentTimeMillis() + BLOCK_ENQUEUE_TIMEOUT_MS
                        while (counter.get() + pendingRetryCount.get() >= cap && !stopped) {
                            val remain = deadline - System.currentTimeMillis()
                            if (remain <= 0L) {
                                LogManager.logWarn("QUEUE", "Memory queue $name block enqueue timed out, dropping item")
                                return false
                            }
                            try {
                                queueLock.wait(remain)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return false
                            }
                        }
                        if (stopped) return false
                        queue.offer(item)
                        counter.incrementAndGet()
                    }
                }
            } else {
                queue.offer(item)
                counter.incrementAndGet()
            }
            wakeSignal.trySend(Unit)
            return true
        }
    }

    internal fun pendingRetryCount(): Int = pendingRetryCount.get()

    override fun dequeue(): QueueItem? {
        synchronized(queueLock) {
            val item = queue.poll()
            if (item != null) {
                counter.decrementAndGet()
                queueLock.notifyAll()
            }
            return item
        }
    }

    override fun dequeueByTag(tags: List<String>): QueueItem? {
        if (tags.isEmpty()) return dequeue()
        synchronized(queueLock) {
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.tag in tags) {
                    iterator.remove()
                    counter.decrementAndGet()
                    queueLock.notifyAll()
                    return item
                }
            }
        }
        return null
    }

    override fun peek(): QueueItem? = synchronized(queueLock) { queue.peek() }

    override fun size(): Int = counter.get()

    override fun isEmpty(): Boolean = counter.get() == 0

    override fun clear() {
        val oldPending: CoroutineScope
        synchronized(queueLock) {
            clearGeneration.incrementAndGet()
            oldPending = pendingScope
            pendingScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            queue.clear()
            counter.set(0)
            queueLock.notifyAll()
        }
        oldPending.cancel()
    }

    override fun start() {
        var oldPending: CoroutineScope? = null
        synchronized(lifecycleLock) {
            if (!started.compareAndSet(false, true)) return
            stopped = false
            // 取消 start() 前可能挂在初始 scope 上的遗留延迟任务，避免脱离后续 stop() 控制
            scope.cancel()
            synchronized(queueLock) {
                clearGeneration.incrementAndGet()
                oldPending = pendingScope
                pendingScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            }
            val activeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val activeSignal = Channel<Unit>(Channel.CONFLATED)
            scope = activeScope
            wakeSignal = activeSignal
            val workerCount = config.workers.coerceAtLeast(1)
            repeat(workerCount) { workerId ->
                val worker =
                    activeScope.launch {
                        while (isActive) {
                            val item = dequeue()
                            if (item != null) {
                                processItem(workerId, item)
                            } else {
                                try {
                                    activeSignal.receive()
                                } catch (_: CancellationException) {
                                    break
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                workers.add(worker)
            }
            LogManager.logDebug("QUEUE", "Memory queue $name started with $workerCount workers")
        }
        oldPending?.cancel()
    }

    private suspend fun processItem(workerId: Int, item: QueueItem) {
        try {
            val success = consumer?.invoke(item) ?: false
            if (!success) {
                handleFailure(workerId, item, "Consumer returned false")
            }
        } catch (e: CancellationException) {
            // 停机取消时不再误入死信，直接放行取消异常
            throw e
        } catch (e: NonRetryableQueueException) {
            finalizeFailedItem(item, item.retryCount + 1, e.message ?: "Non-retryable error", nonRetryable = true)
        } catch (e: Exception) {
            LogManager.logWarn("QUEUE", "Worker $workerId error in queue $name: ${e.message}")
            handleFailure(workerId, item, e.message ?: "Unknown error")
        }
    }

    private fun handleFailure(workerId: Int, item: QueueItem, error: String) {
        if (stopped) return
        val nextRetry = item.retryCount + 1
        if (nextRetry >= config.maxRetry) {
            finalizeFailedItem(item, nextRetry, error, nonRetryable = false)
            return
        }

        // 异步延迟重入，避免在 worker 协程内长时间 delay 导致整条队列队头阻塞；
        // 同时将退避中的消息计入 pendingRetryCount，防止高失败率下绕过容量限制无限堆积协程
        val backoffMs = info.loveyu.mfca.output.applyRetryJitterMs(calculateBackoff(item.retryCount))
        LogManager.logDebug(
            "QUEUE",
            "Worker $workerId scheduling retry in ${backoffMs}ms (attempt $nextRetry/${config.maxRetry})",
        )
        val expectedGen: Long
        val targetPendingScope: CoroutineScope
        synchronized(queueLock) {
            if (stopped) return
            pendingRetryCount.incrementAndGet()
            expectedGen = clearGeneration.get()
            targetPendingScope = pendingScope
        }
        val slotHeld = AtomicBoolean(true)
        fun releaseSlotLocked() {
            if (slotHeld.compareAndSet(true, false)) {
                pendingRetryCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                queueLock.notifyAll()
            }
        }
        fun releaseSlot() {
            if (slotHeld.get()) {
                synchronized(queueLock) { releaseSlotLocked() }
            }
        }
        val retryJob =
            targetPendingScope.launch {
                try {
                    delay(backoffMs)
                    if (stopped || clearGeneration.get() != expectedGen) return@launch
                    val reEnqueued =
                        enqueueInternal(
                            item.copy(retryCount = nextRetry),
                            releasePendingSlot = ::releaseSlotLocked,
                            expectedClearGen = expectedGen,
                        )
                    if (!reEnqueued && !stopped && clearGeneration.get() == expectedGen) {
                        finalizeFailedItem(
                            item,
                            nextRetry,
                            "Retry re-enqueue rejected (queue full): $error",
                            nonRetryable = false,
                        )
                    }
                } finally {
                    releaseSlot()
                }
            }
        retryJob.invokeOnCompletion { releaseSlot() }
    }

    private fun finalizeFailedItem(
        item: QueueItem,
        attempts: Int,
        error: String,
        nonRetryable: Boolean,
    ) {
        val reasonPrefix =
            if (nonRetryable) {
                "Queue $name item failed with non-retryable error"
            } else {
                "Queue $name item exhausted after $attempts retries"
            }
        if (DeadLetterHandler.isEnabled()) {
            LogManager.logWarn("QUEUE", "$reasonPrefix, moving to dead letter ($error)")
            DeadLetterHandler.handle(item.copy(retryCount = attempts), name, error)
        } else {
            LogManager.logWarn("QUEUE", "$reasonPrefix, dropped (deadLetter disabled): $error")
        }
    }

    internal fun calculateBackoff(retryCount: Int): Long {
        val backoff = config.backoff
        val initial = config.retryInterval.millis.coerceAtLeast(100L)
        return if (backoff == null) {
            initial
        } else {
            val initMs = backoff.initial.millis.coerceAtLeast(100L)
            val maxMs = backoff.max.millis.coerceAtLeast(initMs)
            val computed =
                when (backoff.type) {
                    BackoffType.exponential -> {
                        val shift = retryCount.coerceIn(0, 30)
                        val mult = 1L shl shift
                        if (initMs > Long.MAX_VALUE / mult) maxMs else initMs * mult
                    }
                    BackoffType.linear -> {
                        val factor = (retryCount + 1).coerceAtLeast(1).toLong()
                        if (initMs > Long.MAX_VALUE / factor) maxMs else initMs * factor
                    }
                }
            minOf(computed, maxMs)
        }
    }

    override fun stop() {
        val oldPending: CoroutineScope
        synchronized(lifecycleLock) {
            stopped = true
            started.set(false)
            val remaining = counter.get()
            if (remaining > 0) {
                LogManager.logWarn("QUEUE", "Memory queue $name stopping with $remaining unprocessed items")
            }
            workers.forEach { it.cancel() }
            workers.clear()
            scope.cancel()
            wakeSignal.close()
        }
        synchronized(queueLock) {
            clearGeneration.incrementAndGet()
            oldPending = pendingScope
            pendingScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            queueLock.notifyAll()
        }
        oldPending.cancel()
        LogManager.logDebug("QUEUE", "Memory queue $name stopped")
    }

    override fun setConsumer(consumer: QueueConsumer) {
        this.consumer = consumer
    }
}
