package com.spends.app.core

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.spends.app.core.money.Money
import com.spends.app.data.settings.SettingsRepository
import com.spends.app.data.settings.SettingsState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** Minimal state for [QuickAddActivity] — just the theme settings so the overlay matches the app's theme. */
@HiltViewModel
class QuickAddHostViewModel @Inject constructor(
    settingsRepository: SettingsRepository,
) : ViewModel() {
    val settings: StateFlow<SettingsState> =
        settingsRepository.settings
            // The widget's "+" can start the app cold, where nothing else has set the currency yet.
            .onEach { Money.displayCurrency = it.baseCurrency }
            .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsState())
}
