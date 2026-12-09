package io.horizontalsystems.walletkit.core.managers

import io.horizontalsystems.walletkit.core.ITorManager
import io.horizontalsystems.walletkit.modules.settings.privacy.tor.TorStatus
import java.net.InetSocketAddress
import java.net.Proxy

fun ITorManager.requireSocksProxy(): Proxy {
    check(isTorEnabled && torStatusFlow.value == TorStatus.Connected) { "Wait for Tor to connect" }
    val host = System.getProperty("socksProxyHost")
    val port = System.getProperty("socksProxyPort")?.toIntOrNull()
    check(host == "127.0.0.1" && port != null && port in 2..65535) { "Tor proxy is unavailable" }
    return Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
}

/**
 * Returns the explicit Tor HTTP CONNECT proxy (remote DNS, zero clearnet fallback) for Tor-routed
 * features (full-wallet Tor or auxiliary on-demand Tor).
 */
fun ITorManager.requirePriceHttpProxy(): Proxy {
    check(priceTorStatusFlow.value == TorStatus.Connected) { "Wait for Tor to connect" }
    val proxy = priceHttpProxy()
    val address = proxy?.address() as? InetSocketAddress
    check(
        proxy != null &&
            proxy.type() == Proxy.Type.HTTP &&
            address != null &&
            address.hostString == "127.0.0.1" &&
            address.port in 2..65535
    ) { "Tor HTTP tunnel proxy is unavailable" }
    return proxy
}
