package io.horizontalsystems.walletkit.modules.approvals

import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class ApprovalHistoryTransaction(
    val hash: String,
    val block: Long,
    val mayEmitApproval: Boolean = true,
)

/** Session pagination only: every new scan starts from remote address history, never the wallet database. */
internal class ApprovalHistoryScan(val pageSize: Int = 50) {
    var head: Long = 0
        private set
    var complete = false
        private set
    var oldestBlock: Long = 0
        private set
    private var started = false
    private var page = 1
    private var pending: List<ApprovalHistoryTransaction>? = null
    private var next = 0

    suspend fun scan(
        latest: Long,
        fetch: suspend (Long, Int) -> List<ApprovalHistoryTransaction>,
        readReceipt: suspend (ApprovalHistoryTransaction) -> Unit,
        onProgress: (Long) -> Unit,
    ) {
        scanBatched(latest, fetch, batchSize = 1, readReceipts = { batch ->
            batch.forEach { readReceipt(it) }
        }, onProgress = onProgress)
    }

    suspend fun scanBatched(
        latest: Long,
        fetch: suspend (Long, Int) -> List<ApprovalHistoryTransaction>,
        batchSize: Int = 15,
        readReceipts: suspend (List<ApprovalHistoryTransaction>) -> Unit,
        onProgress: (Long) -> Unit,
    ) {
        require(latest >= 0 && pageSize in 1..100 && batchSize >= 1)
        if (!started || complete || latest < head) {
            head = latest
            oldestBlock = latest
            started = true
            complete = false
            page = 1
            pending = null
            next = 0
        }
        val rows = pending ?: fetch(head, page).also {
            require(it.size <= pageSize)
            require(it.all { row -> row.block in 0..head })
            pending = it
        }
        while (next < rows.size) {
            currentCoroutineContext().ensureActive()
            // Skip plain native transfers and failed transactions immediately (cannot emit approvals).
            while (next < rows.size && !rows[next].mayEmitApproval) {
                oldestBlock = minOf(oldestBlock, rows[next].block)
                next++
                onProgress(oldestBlock)
            }
            if (next >= rows.size) break

            val chunk = mutableListOf<ApprovalHistoryTransaction>()
            var cursor = next
            while (cursor < rows.size && chunk.size < batchSize) {
                if (rows[cursor].mayEmitApproval) {
                    chunk += rows[cursor]
                }
                cursor++
            }
            readReceipts(chunk)
            for (i in next until cursor) {
                oldestBlock = minOf(oldestBlock, rows[i].block)
            }
            next = cursor
            onProgress(oldestBlock)
        }
        complete = rows.size < pageSize
        if (!complete) page++
        pending = null
        next = 0
    }
}

internal fun parseApprovalHistory(response: JsonObject, owner: String, head: Long, limit: Int): List<ApprovalHistoryTransaction> {
    val status = response.get("status")?.asString
    val result = response.get("result")
    require(result != null && result.isJsonArray) { "Address history is unavailable" }
    val rows = result.asJsonArray
    require(rows.size() <= limit)
    require(status == "1" || (status == "0" && response.get("message")?.asString == "No transactions found" && rows.size() == 0))
    val parsed = rows.map { item ->
        val tx = item.asJsonObject
        val hash = tx.get("hash")?.asString ?: error("Missing transaction identity")
        require(hash.matches(Regex("^0x[0-9a-fA-F]{64}$")))
        val block = tx.get("blockNumber")?.asString?.toLongOrNull()
        require(block != null && block in 0..head)
        require(tx.get("from")?.asString?.equals(owner, true) == true || tx.get("to")?.asString?.equals(owner, true) == true)
        val isError = tx.get("isError")?.takeUnless { it.isJsonNull }?.asString
        val receiptStatus = tx.get("txreceipt_status")?.takeUnless { it.isJsonNull }?.asString
        val input = tx.get("input")?.takeUnless { it.isJsonNull }?.asString?.trim()
        val failed = isError == "1" || receiptStatus == "0"
        val emptyCalldata = input != null && (input.isEmpty() || input.equals("0x", ignoreCase = true))
        ApprovalHistoryTransaction(hash.lowercase(), block, mayEmitApproval = !failed && !emptyCalldata)
    }
    require(parsed.map { it.hash }.distinct().size == parsed.size)
    require(parsed.zipWithNext().all { (a, b) -> a.block >= b.block })
    return parsed
}

internal fun approvalHistoryUsesTor(enabled: Boolean, connected: Boolean): Boolean {
    if (enabled && !connected) throw ApprovalHistoryTorRequired()
    return enabled
}
