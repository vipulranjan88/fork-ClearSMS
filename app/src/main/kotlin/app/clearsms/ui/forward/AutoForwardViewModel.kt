package app.clearsms.ui.forward

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.clearsms.data.forward.ForwardRule
import app.clearsms.data.forward.ForwardRuleStore
import app.clearsms.di.IoDispatcher
import app.clearsms.sms.SimInfo
import app.clearsms.sms.SubscriptionSource
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AutoForwardUiState(
    val loaded: Boolean = false,
    val rules: List<ForwardRule> = emptyList(),
    /** SIMs in the phone right now; empty when unknown. */
    val sims: List<SimInfo> = emptyList(),
)

/** The list of auto-forwards: switch, delete, open. */
@HiltViewModel
class AutoForwardViewModel
    @Inject
    constructor(
        private val store: ForwardRuleStore,
        subscriptions: SubscriptionSource,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : ViewModel() {
        val uiState: StateFlow<AutoForwardUiState> =
            store.rules
                .map { AutoForwardUiState(loaded = true, rules = it, sims = subscriptions.activeSims()) }
                .flowOn(ioDispatcher)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AutoForwardUiState())

        fun setEnabled(
            id: String,
            enabled: Boolean,
        ) {
            viewModelScope.launch(ioDispatcher) { store.setEnabled(id, enabled) }
        }

        fun delete(id: String) {
            viewModelScope.launch(ioDispatcher) { store.delete(id) }
        }
    }
