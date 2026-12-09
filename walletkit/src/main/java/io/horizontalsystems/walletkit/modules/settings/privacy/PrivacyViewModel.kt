package io.horizontalsystems.walletkit.modules.settings.privacy

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.ILocalStorage
import io.horizontalsystems.walletkit.core.ViewModelUiState
import io.horizontalsystems.walletkit.core.managers.unlistedprice.UnlistedTokenPriceRoute
import io.horizontalsystems.walletkit.modules.approvals.ApprovalScanTorMode
import io.horizontalsystems.walletkit.core.providers.IAppConfigProvider
import io.horizontalsystems.walletkit.core.stats.StatsManager
import kotlinx.coroutines.launch
import java.util.Calendar

class PrivacyViewModel(
    private val statsManager: StatsManager,
    private val appConfig: IAppConfigProvider,
    private val localStorage: ILocalStorage,
) : ViewModelUiState<PrivacyUiState>() {
    private var uiStatsEnabled = statsManager.uiStatsEnabledFlow.value
    private var unlistedTokenPriceRoute = localStorage.unlistedTokenPriceRouteFlow.value
    private var approvalScanTorMode = localStorage.approvalScanTorModeFlow.value
    private val currentYear: Int = Calendar.getInstance().get(Calendar.YEAR)
    val nymVpnLink by lazy { appConfig.nymVpnLink }

    init {
        viewModelScope.launch {
            statsManager.uiStatsEnabledFlow.collect {
                uiStatsEnabled = it
                emitState()
            }
        }
        viewModelScope.launch {
            localStorage.unlistedTokenPriceRouteFlow.collect {
                unlistedTokenPriceRoute = it
                emitState()
            }
        }
        viewModelScope.launch {
            localStorage.approvalScanTorModeFlow.collect {
                approvalScanTorMode = it
                emitState()
            }
        }
    }

    override fun createState() = PrivacyUiState(
        uiStatsEnabled = uiStatsEnabled,
        currentYear = currentYear,
        unlistedTokenPriceRoute = unlistedTokenPriceRoute,
        approvalScanTorMode = approvalScanTorMode,
    )

    fun toggleUiStats(enabled: Boolean) {
        statsManager.toggleUiStats(enabled)
    }

    class Factory : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return PrivacyViewModel(App.statsManager, App.appConfigProvider, App.localStorage) as T
        }
    }

}

data class PrivacyUiState(
    val uiStatsEnabled: Boolean,
    val currentYear: Int,
    val unlistedTokenPriceRoute: UnlistedTokenPriceRoute,
    val approvalScanTorMode: ApprovalScanTorMode,
)
