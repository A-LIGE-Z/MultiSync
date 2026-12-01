package dev.multisync.core

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** A weak or missing validator cannot establish that the cached record bytes are unchanged. */
internal fun RemoteEntry.strongEtag(): String? = etag?.takeIf { it.length >= 2 && it.first() == '"' && it.last() == '"' }

internal fun <T> forEachCatalogParallel(items: List<T>, parallelism: Int, block: (Int, T) -> Unit) {
    if (items.isEmpty()) return
    val threads = parallelism.coerceIn(1, items.size)
    if (threads == 1) { items.forEachIndexed(block); return }
    val pool = Executors.newFixedThreadPool(threads)
    val next = AtomicInteger()
    try {
        val workers = List(threads) {
            pool.submit(Callable {
                while (true) {
                    checkCancellation()
                    val index = next.getAndIncrement()
                    if (index >= items.size) break
                    block(index, items[index])
                }
            })
        }
        for (worker in workers) try { worker.get() }
        catch (exception: ExecutionException) { throw exception.cause ?: exception }
    } finally { pool.shutdownNow() }
}
