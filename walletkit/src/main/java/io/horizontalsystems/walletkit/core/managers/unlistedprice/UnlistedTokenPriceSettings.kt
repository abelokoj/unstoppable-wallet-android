package io.horizontalsystems.walletkit.core.managers.unlistedprice

import androidx.annotation.StringRes
import io.horizontalsystems.walletkit.R
import java.math.BigDecimal

enum class UnlistedTokenPriceRoute(
    val raw: String,
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int,
) {
    Auto(
        raw = "auto",
        titleRes = R.string.UnlistedPrice_Route_Auto,
        descriptionRes = R.string.UnlistedPrice_Route_Auto_Description,
    ),
    OnChainDex(
        raw = "on_chain_dex",
        titleRes = R.string.UnlistedPrice_Route_OnChainDex,
        descriptionRes = R.string.UnlistedPrice_Route_OnChainDex_Description,
    ),
    DexScreenerTor(
        raw = "dexscreener_tor",
        titleRes = R.string.UnlistedPrice_Route_DexScreenerTor,
        descriptionRes = R.string.UnlistedPrice_Route_DexScreenerTor_Description,
    ),
    GeckoTerminalTor(
        raw = "geckoterminal_tor",
        titleRes = R.string.UnlistedPrice_Route_GeckoTerminalTor,
        descriptionRes = R.string.UnlistedPrice_Route_GeckoTerminalTor_Description,
    ),
    DefiLlamaTor(
        raw = "defillama_tor",
        titleRes = R.string.UnlistedPrice_Route_DefiLlamaTor,
        descriptionRes = R.string.UnlistedPrice_Route_DefiLlamaTor_Description,
    ),
    Off(
        raw = "off",
        titleRes = R.string.UnlistedPrice_Route_Off,
        descriptionRes = R.string.UnlistedPrice_Route_Off_Description,
    );

    val usesOnChainDex: Boolean
        get() = this == Auto || this == OnChainDex

    val usesTorFallback: Boolean
        get() = this == Auto || this == DexScreenerTor || this == GeckoTerminalTor || this == DefiLlamaTor

    companion object {
        val default: UnlistedTokenPriceRoute = Auto

        fun fromRaw(raw: String?): UnlistedTokenPriceRoute =
            entries.firstOrNull { it.raw == raw } ?: default
    }
}

enum class UnlistedPriceTorMode(
    val raw: String,
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int,
) {
    OnDemand(
        raw = "on_demand",
        titleRes = R.string.UnlistedPrice_TorMode_OnDemand,
        descriptionRes = R.string.UnlistedPrice_TorMode_OnDemand_Description,
    ),
    RequireFullTor(
        raw = "require_full_tor",
        titleRes = R.string.UnlistedPrice_TorMode_RequireFullTor,
        descriptionRes = R.string.UnlistedPrice_TorMode_RequireFullTor_Description,
    );

    companion object {
        val default: UnlistedPriceTorMode = OnDemand

        fun fromRaw(raw: String?): UnlistedPriceTorMode =
            entries.firstOrNull { it.raw == raw } ?: default
    }
}

data class UnlistedTokenPriceResult(
    val usdPrice: BigDecimal,
    val change24h: BigDecimal? = null,
    val route: UnlistedTokenPriceRoute,
    val liquidityUsd: BigDecimal? = null,
    val fetchedAtMillis: Long = System.currentTimeMillis(),
)
