package io.horizontalsystems.walletkit.modules.approvals

import com.google.gson.JsonElement
import io.horizontalsystems.walletkit.entities.EvmSyncSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class ApprovalRpcEndpoint(
    val url: String,
    val auth: String?,
    val sourceId: String = url,
)

internal data class ApprovalRpcProvider(
    val sourceId: String,
    val endpoints: List<ApprovalRpcEndpoint>,
)

internal fun approvalRpcEndpoints(selected: EvmSyncSource, available: List<EvmSyncSource>): List<ApprovalRpcEndpoint> =
    (listOf(selected) + available).flatMap { source ->
        source.uris.map { ApprovalRpcEndpoint(it.toString(), source.auth, source.id) }
    }.distinctBy { it.url to it.auth }

/**
 * Groups endpoints by distinct [EvmSyncSource] provider so mirror pools (e.g. 13 Binance dataseed
 * URLs) act as fault-tolerant mirrors of one provider rather than 13 separate cross-checks.
 * HTTP(S) URLs are preferred ahead of WebSocket URLs within each provider.
 */
internal fun approvalRpcProviders(
    selected: EvmSyncSource,
    available: List<EvmSyncSource>,
): List<ApprovalRpcProvider> {
    val seenProviders = linkedMapOf<String, MutableList<ApprovalRpcEndpoint>>()
    val seenUrlAuth = mutableSetOf<Pair<String, String?>>()
    for (source in listOf(selected) + available) {
        val bucket = seenProviders.getOrPut(source.id) { mutableListOf() }
        val orderedUris = source.uris.sortedBy { uri ->
            val scheme = uri.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") 0 else 1
        }
        for (uri in orderedUris) {
            val url = uri.toString()
            if (seenUrlAuth.add(url to source.auth)) {
                bucket += ApprovalRpcEndpoint(url, source.auth, source.id)
            }
        }
    }
    return seenProviders.entries
        .filter { it.value.isNotEmpty() }
        .map { (sourceId, endpoints) -> ApprovalRpcProvider(sourceId, endpoints) }
}

internal fun isEmptyApprovalRpcResult(method: String, result: JsonElement): Boolean =
    result.isJsonNull || (method == "eth_getLogs" && result.asJsonArray.size() == 0) ||
        (method == "eth_call" && result.asString.matches(Regex("^0x0{64}$")))

/** A negative result is final only after every configured endpoint has been checked. */
internal suspend fun <S, T : Any> readApprovalRpcSources(
    sources: List<S>,
    guard: () -> Unit,
    isEmpty: (T) -> Boolean,
    read: suspend (S) -> T,
): T {
    var empty: T? = null
    var failure: Exception? = null
    for (source in sources) {
        currentCoroutineContext().ensureActive()
        guard()
        val result = try { read(source) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            guard()
            failure = error
            continue
        }
        guard()
        if (!isEmpty(result)) return result
        empty = result
    }
    failure?.let { throw it }
    return requireNotNull(empty) { "No approval RPC is available" }
}

/**
 * Reads across distinct [ApprovalRpcProvider] groups, failing over within a provider's mirror URLs
 * only on error. A non-empty result returns immediately; an empty result is accepted as soon as
 * [minConfirmingProviders] distinct providers agree (avoiding dead/redundant public endpoints), or
 * if [tolerateBackupErrors] is true and at least one verified provider returned a clean empty result.
 */
internal suspend fun <T : Any> readApprovalRpcProviders(
    providers: List<ApprovalRpcProvider>,
    guard: () -> Unit,
    isEmpty: (T) -> Boolean,
    minConfirmingProviders: Int = 2,
    tolerateBackupErrors: Boolean = false,
    read: suspend (ApprovalRpcEndpoint) -> T,
): T {
    require(minConfirmingProviders >= 1)
    var empty: T? = null
    var emptyConfirmations = 0
    var failure: Exception? = null
    val requiredConfirmations = minOf(minConfirmingProviders, providers.size)

    for (provider in providers) {
        var providerResult: T? = null
        var providerFailure: Exception? = null
        for (endpoint in provider.endpoints) {
            currentCoroutineContext().ensureActive()
            guard()
            val result = try { read(endpoint) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                guard()
                providerFailure = error
                continue
            }
            guard()
            providerResult = result
            break
        }
        if (providerResult != null) {
            if (!isEmpty(providerResult)) return providerResult
            empty = providerResult
            emptyConfirmations++
            if (emptyConfirmations >= requiredConfirmations) return providerResult
        } else if (providerFailure != null) {
            failure = providerFailure
        }
    }

    if (empty != null && tolerateBackupErrors) return empty
    failure?.let { throw it }
    return requireNotNull(empty) { "No approval RPC is available" }
}
