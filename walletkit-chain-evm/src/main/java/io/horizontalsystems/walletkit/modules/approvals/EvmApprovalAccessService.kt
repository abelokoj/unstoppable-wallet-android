package io.horizontalsystems.walletkit.modules.approvals

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.horizontalsystems.ethereumkit.models.TransactionSource
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.managers.EvmKitManagerRegistry
import io.horizontalsystems.walletkit.core.managers.evmTransactionSource
import io.horizontalsystems.walletkit.core.managers.requirePriceHttpProxy
import io.horizontalsystems.walletkit.entities.Account
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.evmAddress
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.EvmTransactionData
import io.horizontalsystems.walletkit.modules.settings.privacy.tor.TorStatus
import io.horizontalsystems.walletkit.modules.unlistedprice.EvmOnChainDexPriceService
import io.horizontalsystems.walletkit.modules.unlistedprice.EvmOnChainDexPriceService.Multicall3Call
import io.horizontalsystems.walletkit.modules.unlistedprice.EvmOnChainDexPriceService.Multicall3Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.QueryMap
import retrofit2.http.Streaming
import retrofit2.http.Url
import java.math.BigInteger
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Uses on-chain logs and fresh address history. No stored wallet history or remote transaction calldata. */
class EvmApprovalAccessService private constructor(
    private val account: Account,
    private val blockchainType: BlockchainType,
    override val owner: String,
) : ApprovalAccessService {
    private val mutex = Mutex()
    // shortcut: session-only progress; persist per account if scans need to survive closing this page.
    private val candidates = linkedMapOf<String, ApprovalTarget>()
    private val history = ApprovalLogScan()
    private val remoteHistory = ApprovalHistoryScan()
    private var historyKeyIndex = 0
    private var logScanUnsupported = false

    @Volatile
    private var cachedMetadataRpc: Rpc? = null

    override suspend fun scan(onProgress: (Long) -> Unit): ApprovalScan = mutex.withLock {
        val bsc = blockchainType == BlockchainType.BinanceSmartChain
        val rpc = openRpc(withFallback = true)
        cachedMetadataRpc = rpc
        val head = quantity(rpc.call("eth_blockNumber", minConfirmingProviders = 1)).longValueExact()
        var historyError = false
        if (!bsc && !logScanUnsupported) {
            try {
                history.scan(head, { from, to -> remember(fetchRange(rpc, from, to)) }, onProgress)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ApprovalLogUnsupportedError) {
                logScanUnsupported = true
                historyError = true
            } catch (_: Exception) {
                historyError = true
            }
        }
        val useAddressHistory = bsc || logScanUnsupported || historyError
        if (useAddressHistory) {
            try {
                remoteHistory.scanBatched(
                    latest = head,
                    fetch = { snapshot, page -> historyPage(rpc, snapshot, page) },
                    batchSize = RECEIPT_BATCH_SIZE,
                    readReceipts = { txBatch ->
                        val receipts = rpc.batchReceipts(txBatch)
                        val ownerTopic = "0x" + ApprovalAbi.addressWord(owner)
                        for (tx in txBatch) {
                            val receipt = requireNotNull(receipts[tx.hash]) { "Transaction receipt is unavailable" }
                            remember(parseReceipt(receipt, tx.hash, ownerTopic, tx.block))
                        }
                    },
                    onProgress = onProgress,
                )
                historyError = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (privacy: ApprovalHistoryTorRequired) {
                throw privacy
            } catch (_: Exception) {
                historyError = true
            }
        }
        val (active, failed) = checkCandidates(rpc, candidates.values.toList())
        ApprovalScan(
            active,
            if (useAddressHistory) remoteHistory.oldestBlock.takeUnless { remoteHistory.complete } else history.nextBlock,
            if (useAddressHistory) remoteHistory.head else history.scannedHead,
            failed,
            head,
            historyError,
            transactionHistoryOnly = useAddressHistory,
        )
    }

    override suspend fun check(target: ApprovalTarget): ActiveApproval? = mutex.withLock {
        ApprovalAbi.validate(target)
        val checked = check(openRpc(withFallback = true), target)
        remember(listOf(target))
        checked
    }

    override suspend fun revokeData(target: ApprovalTarget): EvmTransactionData = mutex.withLock {
        require(!account.isWatchAccount) { "Watch-only wallet cannot sign" }
        requireNotNull(check(openRpc(), target)) { "This approval is no longer active" }
        // No remote calldata is ever accepted. All revocations are zero-value allowlisted calls.
        ApprovalAbi.revoke(target)
    }

    override suspend fun metadata(target: ApprovalTarget): ApprovalAssetMetadata? {
        ApprovalAbi.validate(target)
        val rpc = cachedMetadataRpc?.takeIf { it.isStillValid() }
            ?: openRpc(withFallback = true).also { cachedMetadataRpc = it }

        // Pack name(), symbol(), and decimals() into one Multicall3 call; fall back to single eth_call if unavailable.
        val batched = try {
            val calls = buildList {
                add(Multicall3Call(target.contract, allowFailure = true, callData = SELECTOR_NAME_BYTES))
                add(Multicall3Call(target.contract, allowFailure = true, callData = SELECTOR_SYMBOL_BYTES))
                if (target.kind == ApprovalKind.Token) {
                    add(Multicall3Call(target.contract, allowFailure = true, callData = SELECTOR_DECIMALS_BYTES))
                }
            }
            val results = rpc.multicall3(calls)
            parseMetadataMulticall(target.kind, results)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (batched != null) return batched

        suspend fun text(selector: String, maxLength: Int): String? = try {
            ApprovalMetadataParser.text(rpc.contractCall(target.contract, selector).asString, maxLength)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val name = text("06fdde03", 128)
        val symbol = text("95d89b41", 32)
        if (name == null && symbol == null) return null
        val decimals = if (target.kind == ApprovalKind.Token) try {
            word(rpc.contractCall(target.contract, "313ce567")).intValueExact().takeIf { it in 0..255 }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } else null
        return ApprovalAssetMetadata(name ?: symbol!!, symbol ?: "", decimals)
    }

    private fun historyUsesTor(): Boolean {
        val torMode = App.localStorage.approvalScanTorMode
        val fullTor = App.torKitManager.isTorEnabled
        val usesTor = approvalScanUsesTor(torMode, fullTor)
        if (usesTor) {
            val ready = if (fullTor) {
                App.torKitManager.torStatusFlow.value == TorStatus.Connected &&
                    App.torKitManager.priceTorStatusFlow.value == TorStatus.Connected
            } else {
                App.torKitManager.priceTorStatusFlow.value == TorStatus.Connected
            }
            if (!ready || App.torKitManager.priceHttpProxy() == null) throw ApprovalHistoryTorRequired()
        }
        return usesTor
    }

    private suspend fun historyPage(rpc: Rpc, snapshot: Long, page: Int): List<ApprovalHistoryTransaction> {
        val torEnabled = historyUsesTor()
        rpc.guard(torEnabled)
        val source = evmTransactionSource(blockchainType, App.appConfigProvider).type as TransactionSource.SourceType.Etherscan
        val keys = source.apiKeys.filter { it.isNotBlank() }
        require(keys.isNotEmpty()) { "History provider is unavailable" }
        val historyApi = if (torEnabled) api(App.torKitManager.requirePriceHttpProxy()) else directApi
        repeat(keys.size) { attempt ->
            currentCoroutineContext().ensureActive()
            historyUsesTor()
            rpc.guard(torEnabled)
            val keyIndex = (historyKeyIndex + attempt) % keys.size
            try {
                val response = historyApi.history(source.apiBaseUrl + "api", mapOf(
                    "module" to "account", "action" to "txlist", "chainid" to requireNotNull(App.evmBlockchainManager.getChainId(blockchainType)).toString(),
                    "address" to owner, "startblock" to "0", "endblock" to snapshot.toString(),
                    "page" to page.toString(), "offset" to remoteHistory.pageSize.toString(), "sort" to "desc", "apikey" to keys[keyIndex],
                )).use { body ->
                    val bytes = body.source()
                    bytes.request(4L * 1024 * 1024 + 1)
                    require(bytes.buffer.size <= 4L * 1024 * 1024) { "History response is too large" }
                    JsonParser.parseString(bytes.readUtf8()).asJsonObject
                }
                historyUsesTor()
                rpc.guard(torEnabled)
                val transactions = parseApprovalHistory(response, owner, snapshot, remoteHistory.pageSize)
                historyKeyIndex = keyIndex
                return transactions
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (privacy: ApprovalHistoryTorRequired) {
                throw privacy
            } catch (_: Exception) {
                if (attempt == keys.lastIndex) error("History provider could not complete the request")
                delay(350)
            }
        }
        error("History provider is unavailable")
    }

    private fun remember(targets: List<ApprovalTarget>) {
        require((candidates.keys + targets.map { it.key }).size <= 5000) {
            "Too many permissions to scan in one session"
        }
        targets.forEach { candidates[it.key] = it }
    }

    /**
     * Checks all candidates in bulk via Multicall3 on the primary provider, then cross-checks any
     * zero-allowance results in one Multicall3 call against an independent backup provider so a
     * stale/pruned primary RPC cannot hide active approvals. Falls back to per-target calls when
     * Multicall3 is unavailable or a subcall fails.
     */
    private suspend fun checkCandidates(
        rpc: Rpc,
        targets: List<ApprovalTarget>,
    ): Pair<List<ActiveApproval>, Int> {
        if (targets.isEmpty()) return emptyList<ActiveApproval>() to 0
        val activeByKey = linkedMapOf<String, ActiveApproval>()
        val fallbackTargets = mutableListOf<ApprovalTarget>()
        val zeroTargets = mutableListOf<ApprovalTarget>()

        var primaryProviderId: String? = null
        var multicallWorked = true

        for (chunk in targets.chunked(MULTICALL_CHECK_CHUNK_SIZE)) {
            currentCoroutineContext().ensureActive()
            val encodedCalls = encodeAllowanceChecks(owner, chunk)
            val outcome = try {
                rpc.multicall3WithProvider(encodedCalls.calls)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                multicallWorked = false
                break
            }
            primaryProviderId = outcome.first
            val results = outcome.second
            val decoded = decodeAllowanceCheckChunk(owner, chunk, encodedCalls.slices, results)
            decoded.active.forEach { activeByKey[it.target.key] = it }
            zeroTargets += decoded.inactive
            fallbackTargets += decoded.failed
        }

        if (!multicallWorked) {
            activeByKey.clear()
            zeroTargets.clear()
            fallbackTargets.clear()
            fallbackTargets += targets
        } else if (zeroTargets.isNotEmpty() && primaryProviderId != null) {
            // Cross-check zero results on 1 independent healthy backup provider if available.
            val backupProvider = rpc.firstAlternateProvider(primaryProviderId)
            if (backupProvider != null) {
                for (chunk in zeroTargets.chunked(MULTICALL_CHECK_CHUNK_SIZE)) {
                    currentCoroutineContext().ensureActive()
                    val encodedCalls = encodeAllowanceChecks(owner, chunk)
                    val backupResults = try {
                        rpc.multicall3OnProvider(backupProvider, encodedCalls.calls)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (backupResults != null) {
                        val decoded = decodeAllowanceCheckChunk(owner, chunk, encodedCalls.slices, backupResults)
                        decoded.active.forEach { activeByKey[it.target.key] = it }
                    }
                }
            }
        }

        var failed = 0
        if (fallbackTargets.isNotEmpty()) {
            val semaphore = Semaphore(4)
            val outcomes = coroutineScope {
                fallbackTargets.map { target ->
                    async {
                        semaphore.withPermit {
                            try {
                                Result.success(check(rpc, target))
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                Result.failure(error)
                            }
                        }
                    }
                }.awaitAll()
            }
            for (outcome in outcomes) {
                if (outcome.isSuccess) {
                    outcome.getOrNull()?.let { activeByKey[it.target.key] = it }
                } else {
                    failed++
                }
            }
        }

        return activeByKey.values.toList() to failed
    }

    private suspend fun check(rpc: Rpc, target: ApprovalTarget): ActiveApproval? {
        ApprovalAbi.validate(target)
        val ownerWord = ApprovalAbi.addressWord(owner)
        val spenderWord = ApprovalAbi.addressWord(target.spender)
        val activeAmount = when (target.kind) {
            ApprovalKind.Token -> {
                val amount = word(rpc.contractCall(target.contract, "dd62ed3e$ownerWord$spenderWord"))
                if (amount.signum() > 0) amount.toString() else null
            }
            ApprovalKind.NftCollection -> {
                val approved = word(rpc.contractCall(target.contract, "e985e9c5$ownerWord$spenderWord"))
                require(approved == BigInteger.ZERO || approved == BigInteger.ONE)
                if (approved == BigInteger.ONE) "1" else null
            }
            ApprovalKind.Nft -> {
                val tokenWord = ApprovalAbi.uintWord(target.tokenId!!)
                // Transfers invalidate token-specific NFT approvals; check both current owner and spender.
                val currentOwner = word(rpc.contractCall(target.contract, "6352211e$tokenWord"))
                val approved = word(rpc.contractCall(target.contract, "081812fc$tokenWord"))
                if (currentOwner == BigInteger(ownerWord, 16) && approved == BigInteger(spenderWord, 16)) "1" else null
            }
        }
        return activeAmount?.let { ActiveApproval(target, it) }
    }

    private suspend fun fetchRange(rpc: Rpc, from: Long, to: Long): List<ApprovalTarget> {
        val ownerTopic = "0x" + ApprovalAbi.addressWord(owner)
        // Prefer 1 combined OR-topic query (2x faster); fall back to 2 separate queries if a node rejects OR arrays.
        if (rpc.supportsOrTopicLogs()) {
            try {
                val filter = JsonObject().apply {
                    addProperty("fromBlock", "0x${from.toString(16)}")
                    addProperty("toBlock", "0x${to.toString(16)}")
                    add("topics", JsonArray().apply {
                        add(JsonArray().apply { add(APPROVAL_TOPIC); add(APPROVAL_ALL_TOPIC) })
                        add(ownerTopic)
                    })
                }
                val logs = rpc.call("eth_getLogs", JsonArray().apply { add(filter) }).asJsonArray
                if (logs.size() >= 10000) throw ApprovalLogRangeError()
                return logs.mapNotNull { entry ->
                    val log = entry.asJsonObject
                    val signature = log.getAsJsonArray("topics")?.firstOrNull()?.asString?.lowercase()
                        ?: throw IllegalArgumentException("Missing log signature")
                    require(signature == APPROVAL_TOPIC || signature == APPROVAL_ALL_TOPIC)
                    parseLog(log, ownerTopic, signature, from, to)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unsupported: ApprovalLogUnsupportedError) {
                throw unsupported
            } catch (range: ApprovalLogRangeError) {
                if (range.suggestedChunkSize != null) throw range
                // Some RPCs return -32602 for OR-topic arrays without a range hint; disable OR topics and retry split.
                rpc.disableOrTopicLogs()
            } catch (_: Exception) {
                rpc.disableOrTopicLogs()
            }
        }

        return listOf(APPROVAL_TOPIC, APPROVAL_ALL_TOPIC).flatMap { signature ->
            val filter = JsonObject().apply {
                addProperty("fromBlock", "0x${from.toString(16)}")
                addProperty("toBlock", "0x${to.toString(16)}")
                add("topics", JsonArray().apply { add(signature); add(ownerTopic) })
            }
            val logs = rpc.call("eth_getLogs", JsonArray().apply { add(filter) }).asJsonArray
            if (logs.size() >= 10000) throw ApprovalLogRangeError()
            logs.mapNotNull { log -> parseLog(log.asJsonObject, ownerTopic, signature, from, to) }
        }
    }

    private suspend fun ensureTorReadyIfNeeded(torMode: ApprovalScanTorMode, fullTorEnabled: Boolean): Boolean {
        val usesTor = approvalScanUsesTor(torMode, fullTorEnabled)
        if (!usesTor) return false
        if (fullTorEnabled) {
            if (App.torKitManager.torStatusFlow.value != TorStatus.Connected ||
                App.torKitManager.priceTorStatusFlow.value != TorStatus.Connected ||
                App.torKitManager.priceHttpProxy() == null
            ) {
                throw ApprovalHistoryTorRequired()
            }
            return true
        }
        if (App.torKitManager.priceTorStatusFlow.value == TorStatus.Connected &&
            App.torKitManager.priceHttpProxy() != null
        ) {
            return true
        }
        App.torKitManager.ensureAuxiliaryTorStarted()
        var sawConnecting = App.torKitManager.priceTorStatusFlow.value == TorStatus.Connecting
        val terminal = withTimeoutOrNull(AUX_TOR_CONNECT_TIMEOUT_MS) {
            App.torKitManager.priceTorStatusFlow.first { status ->
                when (status) {
                    TorStatus.Connected -> true
                    TorStatus.Connecting -> {
                        sawConnecting = true
                        false
                    }
                    TorStatus.Failed -> true
                    TorStatus.Closed -> sawConnecting
                }
            }
        }
        if (terminal != TorStatus.Connected || App.torKitManager.priceHttpProxy() == null) {
            throw ApprovalHistoryTorRequired()
        }
        return true
    }

    private suspend fun openRpc(withFallback: Boolean = false): Rpc {
        require(App.accountManager.activeAccount?.id == account.id) { "Wallet changed. Reopen Revoke Access." }
        val expectedChain = requireNotNull(App.evmBlockchainManager.getChainId(blockchainType))
        val selected = App.evmSyncSourceManager.getSyncSource(blockchainType)
        val torMode = App.localStorage.approvalScanTorMode
        val fullTorEnabled = App.torKitManager.isTorEnabled
        val usesTor = ensureTorReadyIfNeeded(torMode, fullTorEnabled)
        val providers = approvalRpcProviders(
            selected,
            if (withFallback) App.evmSyncSourceManager.allSyncSources(blockchainType) else emptyList(),
        )
        return Rpc(
            providers, expectedChain.toBigInteger(), account.id, blockchainType, selected.id,
            torMode, fullTorEnabled, usesTor,
        ).also { it.call("eth_chainId", minConfirmingProviders = 1) }
    }

    private class Rpc(
        private val providers: List<ApprovalRpcProvider>,
        private val chainId: BigInteger,
        private val accountId: String,
        private val network: BlockchainType,
        private val sourceId: String,
        private val torMode: ApprovalScanTorMode,
        private val fullTorEnabled: Boolean,
        private val usesTor: Boolean,
    ) {
        private val endpoints = providers.flatMap { it.endpoints }
        private val verified = ConcurrentHashMap.newKeySet<ApprovalRpcEndpoint>()
        private val failures = ConcurrentHashMap<Pair<ApprovalRpcEndpoint, String>, Exception>()
        private val prunedReceiptProviders = ConcurrentHashMap.newKeySet<String>()
        private val batchUnsupported = ConcurrentHashMap.newKeySet<ApprovalRpcEndpoint>()
        private val orTopicsDisabled = AtomicBoolean(false)

        fun supportsOrTopicLogs(): Boolean = !orTopicsDisabled.get()
        fun disableOrTopicLogs() { orTopicsDisabled.set(true) }

        fun isStillValid(): Boolean = try {
            guard(usesTor)
            true
        } catch (_: Exception) {
            false
        }

        fun guard(torEnabled: Boolean) {
            require(App.accountManager.activeAccount?.id == accountId) { "Wallet changed. Reopen Revoke Access." }
            require(App.evmSyncSourceManager.getSyncSource(network).id == sourceId) { "Network provider changed" }
            val configured = App.evmSyncSourceManager.allSyncSources(network).flatMap { source ->
                source.uris.map { ApprovalRpcEndpoint(it.toString(), source.auth, source.id) }
            }.map { it.url to it.auth }.toSet()
            require(endpoints.all { (it.url to it.auth) in configured }) { "Network providers changed. Retry the scan." }
            require(
                App.localStorage.approvalScanTorMode == torMode &&
                    App.torKitManager.isTorEnabled == fullTorEnabled &&
                    torEnabled == usesTor
            ) { "Privacy settings changed" }
            if (usesTor) {
                if (fullTorEnabled) {
                    check(App.torKitManager.torStatusFlow.value == TorStatus.Connected) { "Wait for Tor to connect" }
                }
                App.torKitManager.requirePriceHttpProxy()
            }
        }

        fun firstAlternateProvider(excludeSourceId: String): ApprovalRpcProvider? =
            providers.firstOrNull { it.sourceId != excludeSourceId }

        suspend fun batchReceipts(txs: List<ApprovalHistoryTransaction>): Map<String, JsonObject> {
            if (txs.isEmpty()) return emptyMap()
            val found = linkedMapOf<String, JsonObject>()
            val remaining = txs.toMutableList()
            // Try providers not known to be pruned first so old-block batches skip BlockRazor/48club after 1 miss.
            val orderedProviders = providers.sortedBy { if (it.sourceId in prunedReceiptProviders) 1 else 0 }
            var lastError: Exception? = null

            for (provider in orderedProviders) {
                if (remaining.isEmpty()) break
                var providerSucceeded = false
                for (endpoint in provider.endpoints) {
                    currentCoroutineContext().ensureActive()
                    guard(usesTor)
                    val key = endpoint to "eth_getTransactionReceipt"
                    if (failures.containsKey(key)) continue
                    try {
                        ensureVerified(endpoint)
                        val batchMap = fetchReceiptsFromEndpoint(endpoint, remaining)
                        providerSucceeded = true
                        var missedAny = false
                        val stillMissing = mutableListOf<ApprovalHistoryTransaction>()
                        for (tx in remaining) {
                            val receipt = batchMap[tx.hash]
                            if (receipt != null) {
                                found[tx.hash] = receipt
                            } else {
                                missedAny = true
                                stillMissing += tx
                            }
                        }
                        remaining.clear()
                        remaining.addAll(stillMissing)
                        if (missedAny) {
                            prunedReceiptProviders.add(provider.sourceId)
                        }
                        break
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        guard(usesTor)
                        if (isTransportFailure(error)) {
                            failures[key] = error
                        }
                        lastError = error
                    }
                }
                if (!providerSucceeded && remaining.isEmpty()) break
            }

            if (remaining.isNotEmpty()) {
                lastError?.let { throw it }
                error("Transaction receipt is unavailable")
            }
            return found
        }

        private suspend fun fetchReceiptsFromEndpoint(
            endpoint: ApprovalRpcEndpoint,
            txs: List<ApprovalHistoryTransaction>,
        ): Map<String, JsonObject?> {
            val isHttp = !endpoint.url.startsWith("ws://") && !endpoint.url.startsWith("wss://")
            if (isHttp && txs.size > 1 && endpoint !in batchUnsupported) {
                try {
                    return requestReceiptBatchHttp(endpoint, txs)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    guard(usesTor)
                    if (isTransportFailure(error)) throw error
                    batchUnsupported.add(endpoint)
                }
            }

            val semaphore = Semaphore(4)
            return coroutineScope {
                txs.map { tx ->
                    async {
                        semaphore.withPermit {
                            val params = JsonArray().apply { add(tx.hash) }
                            val result = request(endpoint, "eth_getTransactionReceipt", params, allowMissing = true)
                            validateReceiptResult(tx.hash, result)
                            tx.hash to result.takeUnless { it.isJsonNull }?.asJsonObject
                        }
                    }
                }.awaitAll().toMap()
            }
        }

        private suspend fun requestReceiptBatchHttp(
            endpoint: ApprovalRpcEndpoint,
            txs: List<ApprovalHistoryTransaction>,
        ): Map<String, JsonObject?> {
            guard(usesTor)
            val batch = JsonArray()
            txs.forEachIndexed { index, tx ->
                batch.add(JsonObject().apply {
                    addProperty("jsonrpc", "2.0")
                    addProperty("id", index + 1)
                    addProperty("method", "eth_getTransactionReceipt")
                    add("params", JsonArray().apply { add(tx.hash) })
                })
            }
            val auth = endpoint.auth?.let { Credentials.basic("", it) }
            val api = if (usesTor) api(App.torKitManager.requirePriceHttpProxy()) else directApi
            val raw = api.callBatch(endpoint.url, auth, batch)
            guard(usesTor)
            require(raw.isJsonArray) { "Endpoint rejected JSON-RPC batch" }
            val responses = raw.asJsonArray
            require(responses.size() == txs.size) { "Batch response size mismatch" }
            val byId = mutableMapOf<Int, JsonObject>()
            for (elem in responses) {
                val obj = elem.asJsonObject
                require(!obj.has("error")) { "Batch item error" }
                val id = obj.get("id")?.asInt ?: error("Missing batch response id")
                byId[id] = obj
            }
            val out = linkedMapOf<String, JsonObject?>()
            txs.forEachIndexed { index, tx ->
                val obj = requireNotNull(byId[index + 1]) { "Missing batch response for index $index" }
                val result = obj.get("result") ?: throw RpcFailure()
                validateReceiptResult(tx.hash, result)
                out[tx.hash] = result.takeUnless { it.isJsonNull }?.asJsonObject
            }
            return out
        }

        suspend fun multicall3(calls: List<Multicall3Call>): List<Multicall3Result> =
            multicall3WithProvider(calls).second

        suspend fun multicall3WithProvider(calls: List<Multicall3Call>): Pair<String, List<Multicall3Result>> {
            val encoded = EvmOnChainDexPriceService.encodeAggregate3(calls)
            val params = JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("to", EvmOnChainDexPriceService.MULTICALL3_ADDRESS)
                    addProperty("data", encoded)
                })
                add("latest")
            }
            var lastError: Exception? = null
            for (provider in providers) {
                for (endpoint in provider.endpoints) {
                    currentCoroutineContext().ensureActive()
                    guard(usesTor)
                    val key = endpoint to "eth_call"
                    if (failures.containsKey(key)) continue
                    try {
                        ensureVerified(endpoint)
                        val result = request(endpoint, "eth_call", params, allowMissing = false)
                        val decoded = EvmOnChainDexPriceService.decodeAggregate3Results(result.asString)
                        require(decoded.size == calls.size) { "Multicall3 result count mismatch" }
                        return provider.sourceId to decoded
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        guard(usesTor)
                        if (isTransportFailure(error)) {
                            failures[key] = error
                        }
                        lastError = error
                    }
                }
            }
            throw lastError ?: RpcFailure()
        }

        suspend fun multicall3OnProvider(
            provider: ApprovalRpcProvider,
            calls: List<Multicall3Call>,
        ): List<Multicall3Result> {
            val encoded = EvmOnChainDexPriceService.encodeAggregate3(calls)
            val params = JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("to", EvmOnChainDexPriceService.MULTICALL3_ADDRESS)
                    addProperty("data", encoded)
                })
                add("latest")
            }
            var lastError: Exception? = null
            for (endpoint in provider.endpoints) {
                currentCoroutineContext().ensureActive()
                guard(usesTor)
                val key = endpoint to "eth_call"
                if (failures.containsKey(key)) continue
                try {
                    ensureVerified(endpoint)
                    val result = request(endpoint, "eth_call", params, allowMissing = false)
                    val decoded = EvmOnChainDexPriceService.decodeAggregate3Results(result.asString)
                    require(decoded.size == calls.size) { "Multicall3 result count mismatch" }
                    return decoded
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    guard(usesTor)
                    if (isTransportFailure(error)) {
                        failures[key] = error
                    }
                    lastError = error
                }
            }
            throw lastError ?: RpcFailure()
        }

        suspend fun call(
            method: String,
            params: JsonArray = JsonArray(),
            allowMissing: Boolean = false,
            minConfirmingProviders: Int = if (method == "eth_getTransactionReceipt") providers.size.coerceAtLeast(1) else 2,
            tolerateBackupErrors: Boolean = (method == "eth_call"),
        ): JsonElement = readApprovalRpcProviders(
            providers = providers,
            guard = { guard(usesTor) },
            isEmpty = { result -> isEmptyApprovalRpcResult(method, result) },
            minConfirmingProviders = minConfirmingProviders,
            tolerateBackupErrors = tolerateBackupErrors,
        ) { endpoint ->
            val key = endpoint to method
            failures[key]?.let { throw it }
            try {
                ensureVerified(endpoint)
                val result = request(endpoint, method, params, allowMissing)
                when (method) {
                    "eth_chainId" -> require(quantity(result) == chainId)
                    "eth_blockNumber" -> require(quantity(result).signum() > 0)
                    "eth_getLogs" -> require(result.isJsonArray)
                    "eth_getTransactionReceipt" -> validateReceiptResult(params[0].asString, result)
                }
                result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Cache transport outages only; range limits and contract errors depend on query parameters.
                if (isTransportFailure(error)) {
                    failures[key] = error
                }
                throw error
            }
        }

        private suspend fun ensureVerified(endpoint: ApprovalRpcEndpoint) {
            if (endpoint in verified) return
            // Validate every endpoint before disclosing any owner/contract query to it.
            require(quantity(request(endpoint, "eth_chainId", JsonArray(), false)) == chainId) {
                "RPC network does not match the selected network"
            }
            verified.add(endpoint)
        }

        private fun validateReceiptResult(expectedHash: String, result: JsonElement) {
            if (!result.isJsonNull) {
                require(result.isJsonObject)
                require(result.asJsonObject.get("transactionHash")?.asString?.equals(expectedHash, true) == true)
                requireNotNull(result.asJsonObject.getAsJsonArray("logs"))
            }
        }

        private fun isTransportFailure(error: Exception): Boolean =
            error is java.io.IOException ||
                (error is HttpException && error.code() in listOf(401, 403, 429, 502, 503, 504))

        private suspend fun request(
            endpoint: ApprovalRpcEndpoint,
            method: String,
            params: JsonArray,
            allowMissing: Boolean,
        ): JsonElement {
            guard(usesTor)
            val body = JsonObject().apply {
                addProperty("jsonrpc", "2.0"); addProperty("id", 1)
                addProperty("method", method); add("params", params)
            }
            val auth = endpoint.auth?.let { Credentials.basic("", it) }
            val response = try {
                if (endpoint.url.startsWith("ws://") || endpoint.url.startsWith("wss://")) {
                    websocketCall(endpoint.url, auth, body, usesTor)
                } else {
                    val api = if (usesTor) api(App.torKitManager.requirePriceHttpProxy()) else directApi
                    api.call(endpoint.url, auth, body)
                }
            } catch (error: HttpException) {
                if (method == "eth_getLogs" && error.code() in listOf(400, 413, 504)) throw ApprovalLogRangeError()
                throw error
            } catch (error: java.io.InterruptedIOException) {
                currentCoroutineContext().ensureActive()
                if (method == "eth_getLogs") throw ApprovalLogRangeError()
                throw error
            }
            guard(usesTor)
            if (response.has("error")) {
                if (method == "eth_getLogs") {
                    val errObj = response.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
                    val code = errObj?.get("code")?.takeIf { it.isJsonPrimitive }?.asInt
                    val msg = errObj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                    if (isUnfilteredLogUnsupported(code, msg)) throw ApprovalLogUnsupportedError()
                    throw ApprovalLogRangeError(parseLogRangeHint(msg))
                }
                throw RpcFailure()
            }
            require(response.get("id")?.asInt == 1) { "Invalid RPC response identity" }
            val result = response.get("result") ?: throw RpcFailure()
            if (result.isJsonNull && !allowMissing) throw RpcFailure()
            return result
        }

        suspend fun contractCall(contract: String, data: String) = call(
            "eth_call",
            JsonArray().apply {
                add(JsonObject().apply { addProperty("to", ApprovalAbi.address(contract)); addProperty("data", "0x$data") })
                add("latest")
            },
        )
    }

    private class RpcFailure : Exception("The selected RPC could not complete the request")

    private interface Api {
        @POST suspend fun call(@Url url: String, @Header("Authorization") auth: String?, @Body body: JsonObject): JsonObject
        @POST suspend fun callBatch(@Url url: String, @Header("Authorization") auth: String?, @Body body: JsonArray): JsonElement
        @Streaming @GET suspend fun history(@Url url: String, @QueryMap params: Map<String, String>): ResponseBody
    }

    internal data class EncodedAllowanceChecks(
        val calls: List<Multicall3Call>,
        val slices: List<IntRange>,
    )

    internal data class DecodedAllowanceChunk(
        val active: List<ActiveApproval>,
        val inactive: List<ApprovalTarget>,
        val failed: List<ApprovalTarget>,
    )

    companion object {
        internal const val APPROVAL_TOPIC = "0x8c5be1e5ebec7d5bd14f71427d1e84f3dd0314c0f7b2291e5b200ac8c7c3b925"
        internal const val APPROVAL_ALL_TOPIC = "0x17307eab39ab6107e8899845ad3d59bd9653f200f220920489ca2b5937696c31"

        private const val RECEIPT_BATCH_SIZE = 15
        private const val MULTICALL_CHECK_CHUNK_SIZE = 40
        private const val AUX_TOR_CONNECT_TIMEOUT_MS = 45_000L

        internal fun approvalScanUsesTor(mode: ApprovalScanTorMode, fullTorEnabled: Boolean): Boolean =
            fullTorEnabled || mode == ApprovalScanTorMode.OnDemand

        private val SELECTOR_NAME_BYTES = EvmOnChainDexPriceService.hexToBytes("0x06fdde03")
        private val SELECTOR_SYMBOL_BYTES = EvmOnChainDexPriceService.hexToBytes("0x95d89b41")
        private val SELECTOR_DECIMALS_BYTES = EvmOnChainDexPriceService.hexToBytes("0x313ce567")

        // Reuse the pool during large scans, including clients bound to the current Tor port.
        private val rpcClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()

        private fun api(proxy: Proxy? = null): Api {
            // Deliberately no request/body logging. Reject redirects instead of disclosing address queries.
            val client = rpcClient.newBuilder().apply { proxy?.let(::proxy) }.build()
            return Retrofit.Builder().baseUrl("https://localhost/").client(client)
                .addConverterFactory(GsonConverterFactory.create()).build().create(Api::class.java)
        }

        private suspend fun websocketCall(url: String, auth: String?, body: JsonObject, usesTor: Boolean): JsonObject =
            withTimeoutOrNull(30_000) {
                suspendCancellableCoroutine { continuation ->
                    val finished = AtomicBoolean(false)
                    fun finish(result: Result<JsonObject>) {
                        if (finished.compareAndSet(false, true)) continuation.resumeWith(result)
                    }
                    val client = rpcClient.newBuilder().apply {
                        if (usesTor) proxy(App.torKitManager.requirePriceHttpProxy())
                    }.build()
                    val request = Request.Builder().url(url).apply {
                        auth?.let { header("Authorization", it) }
                    }.build()
                    val socket = client.newWebSocket(request, object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            if (!webSocket.send(body.toString())) {
                                finish(Result.failure(RpcFailure()))
                                webSocket.cancel()
                            }
                        }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            finish(runCatching {
                                require(text.length <= 4 * 1024 * 1024) { "RPC response is too large" }
                                JsonParser.parseString(text).asJsonObject
                            })
                            webSocket.close(1000, null)
                        }
                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            if (bytes.size > 4 * 1024 * 1024) {
                                finish(Result.failure(RpcFailure()))
                                webSocket.cancel()
                            } else onMessage(webSocket, bytes.utf8())
                        }
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            finish(Result.failure(RpcFailure()))
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                            finish(Result.failure(RpcFailure()))
                        }
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            finish(Result.failure(RpcFailure()))
                        }
                    })
                    continuation.invokeOnCancellation { finished.set(true); socket.cancel() }
                }
            } ?: throw RpcFailure()

        private val directApi by lazy { api() }

        fun create(account: Account, blockchainType: BlockchainType): EvmApprovalAccessService? {
            val owner = when (val type = account.type) {
                is AccountType.EvmAddress -> type.address
                else -> type.evmAddress(EvmKitManagerRegistry.getChain(blockchainType))?.hex
            } ?: return null
            return EvmApprovalAccessService(account, blockchainType, ApprovalAbi.address(owner))
        }

        internal fun encodeAllowanceChecks(owner: String, targets: List<ApprovalTarget>): EncodedAllowanceChecks {
            val ownerWord = ApprovalAbi.addressWord(owner)
            val calls = mutableListOf<Multicall3Call>()
            val slices = mutableListOf<IntRange>()
            for (target in targets) {
                ApprovalAbi.validate(target)
                val contract = ApprovalAbi.address(target.contract)
                val spenderWord = ApprovalAbi.addressWord(target.spender)
                val start = calls.size
                when (target.kind) {
                    ApprovalKind.Token -> {
                        calls += Multicall3Call(contract, true, EvmOnChainDexPriceService.hexToBytes("0xdd62ed3e$ownerWord$spenderWord"))
                    }
                    ApprovalKind.NftCollection -> {
                        calls += Multicall3Call(contract, true, EvmOnChainDexPriceService.hexToBytes("0xe985e9c5$ownerWord$spenderWord"))
                    }
                    ApprovalKind.Nft -> {
                        val tokenWord = ApprovalAbi.uintWord(target.tokenId!!)
                        calls += Multicall3Call(contract, true, EvmOnChainDexPriceService.hexToBytes("0x6352211e$tokenWord"))
                        calls += Multicall3Call(contract, true, EvmOnChainDexPriceService.hexToBytes("0x081812fc$tokenWord"))
                    }
                }
                slices += start until calls.size
            }
            return EncodedAllowanceChecks(calls, slices)
        }

        internal fun decodeAllowanceCheckChunk(
            owner: String,
            targets: List<ApprovalTarget>,
            slices: List<IntRange>,
            results: List<Multicall3Result>,
        ): DecodedAllowanceChunk {
            val ownerWord = BigInteger(ApprovalAbi.addressWord(owner), 16)
            val active = mutableListOf<ActiveApproval>()
            val inactive = mutableListOf<ApprovalTarget>()
            val failed = mutableListOf<ApprovalTarget>()

            targets.forEachIndexed { index, target ->
                val range = slices[index]
                try {
                    when (target.kind) {
                        ApprovalKind.Token -> {
                            val res = results[range.first]
                            require(res.success && res.returnData.size == 32)
                            val amount = BigInteger(1, res.returnData)
                            if (amount.signum() > 0) active += ActiveApproval(target, amount.toString())
                            else inactive += target
                        }
                        ApprovalKind.NftCollection -> {
                            val res = results[range.first]
                            require(res.success && res.returnData.size == 32)
                            val approved = BigInteger(1, res.returnData)
                            require(approved == BigInteger.ZERO || approved == BigInteger.ONE)
                            if (approved == BigInteger.ONE) active += ActiveApproval(target, "1")
                            else inactive += target
                        }
                        ApprovalKind.Nft -> {
                            val ownerRes = results[range.first]
                            val approvedRes = results[range.first + 1]
                            require(ownerRes.success && ownerRes.returnData.size == 32)
                            require(approvedRes.success && approvedRes.returnData.size == 32)
                            val currentOwner = BigInteger(1, ownerRes.returnData)
                            val approved = BigInteger(1, approvedRes.returnData)
                            val spenderWord = BigInteger(ApprovalAbi.addressWord(target.spender), 16)
                            if (currentOwner == ownerWord && approved == spenderWord) active += ActiveApproval(target, "1")
                            else inactive += target
                        }
                    }
                } catch (_: Exception) {
                    failed += target
                }
            }
            return DecodedAllowanceChunk(active, inactive, failed)
        }

        internal fun parseMetadataMulticall(
            kind: ApprovalKind,
            results: List<Multicall3Result>,
        ): ApprovalAssetMetadata? {
            fun hexOf(res: Multicall3Result): String =
                "0x" + res.returnData.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

            val name = results.getOrNull(0)?.takeIf { it.success && it.returnData.isNotEmpty() }
                ?.let { ApprovalMetadataParser.text(hexOf(it), 128) }
            val symbol = results.getOrNull(1)?.takeIf { it.success && it.returnData.isNotEmpty() }
                ?.let { ApprovalMetadataParser.text(hexOf(it), 32) }
            if (name == null && symbol == null) return null
            val decimals = if (kind == ApprovalKind.Token) {
                results.getOrNull(2)?.takeIf { it.success && it.returnData.size == 32 }
                    ?.let { BigInteger(1, it.returnData).takeIf { v -> v <= BigInteger.valueOf(255) }?.toInt() }
            } else null
            return ApprovalAssetMetadata(name ?: symbol!!, symbol ?: "", decimals)
        }

        private fun quantity(value: JsonElement): BigInteger {
            val text = value.asString
            require(text.matches(Regex("^0x[0-9a-fA-F]{1,64}$")))
            return text.removePrefix("0x").toBigInteger(16)
        }

        private fun word(value: JsonElement): BigInteger {
            require(value.asString.matches(Regex("^0x[0-9a-fA-F]{64}$"))) { "Contract returned invalid approval data" }
            return quantity(value)
        }

        internal fun parseReceipt(receipt: JsonObject, hash: String, ownerTopic: String, block: Long): List<ApprovalTarget> {
            require(receipt.get("transactionHash")?.asString?.equals(hash, true) == true)
            require(quantity(requireNotNull(receipt.get("blockNumber"))).longValueExact() == block)
            receipt.get("status")?.takeUnless { it.isJsonNull }?.let {
                val status = quantity(it)
                require(status == BigInteger.ZERO || status == BigInteger.ONE)
                if (status == BigInteger.ZERO) return emptyList()
            }
            val logs = requireNotNull(receipt.getAsJsonArray("logs"))
            require(logs.size() < 10000)
            return logs.mapNotNull { entry ->
                val log = entry.asJsonObject
                val topics = log.getAsJsonArray("topics") ?: return@mapNotNull null
                if (topics.size() < 2) return@mapNotNull null
                val signature = topics[0].asString.lowercase()
                if (signature != APPROVAL_TOPIC && signature != APPROVAL_ALL_TOPIC) return@mapNotNull null
                if (!topics[1].asString.equals(ownerTopic, true)) return@mapNotNull null
                if (log.get("removed")?.asBoolean == true) return@mapNotNull null
                require(log.get("transactionHash")?.asString?.equals(hash, true) == true)
                parseLog(log, ownerTopic, signature, block, block)
            }
        }

        internal fun parseLog(log: JsonObject, ownerTopic: String, signature: String, from: Long, to: Long): ApprovalTarget? {
            if (log.get("removed")?.asBoolean == true) return null
            require(quantity(log.get("blockNumber")).longValueExact() in from..to)
            val topics = log.getAsJsonArray("topics").map { it.asString.lowercase() }
            require(topics.size in 3..4 && topics[0] == signature && topics[1] == ownerTopic)
            require(topics[2].matches(Regex("^0x0{24}[0-9a-f]{40}$")))
            val spender = "0x" + topics[2].takeLast(40)
            if (spender == "0x" + "0".repeat(40)) return null
            val contract = ApprovalAbi.address(log.get("address").asString)
            return when {
                signature == APPROVAL_ALL_TOPIC -> {
                    require(topics.size == 3)
                    word(log.get("data"))
                    ApprovalTarget(contract, spender, ApprovalKind.NftCollection)
                }
                topics.size == 4 -> {
                    require(log.get("data").asString == "0x")
                    val id = word(com.google.gson.JsonPrimitive(topics[3])).toString()
                    ApprovalTarget(contract, spender, ApprovalKind.Nft, id)
                }
                else -> {
                    word(log.get("data"))
                    ApprovalTarget(contract, spender, ApprovalKind.Token)
                }
            }
        }
    }
}
