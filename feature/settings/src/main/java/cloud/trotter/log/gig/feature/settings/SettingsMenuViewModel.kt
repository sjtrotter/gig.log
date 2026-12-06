package cloud.trotter.log.gig.feature.settings

import cloud.trotter.log.gig.core.data.vehicle.GarageRepository
import cloud.trotter.log.gig.core.data.location.StoreLegSwitch
import cloud.trotter.log.gig.core.data.census.CensusCredentialStore
import cloud.trotter.log.gig.core.data.census.CensusIdentityResetter
import cloud.trotter.log.gig.core.data.di.CensusEnvelopeSpool
import cloud.trotter.log.gig.core.data.census.CensusSpool
import cloud.trotter.log.gig.domain.census.CensusUploadScheduler
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.data.settings.DevSettingsRepository
import cloud.trotter.log.gig.core.data.strategy.StrategyRepository
import cloud.trotter.log.gig.domain.model.bubble.BubbleSessionMode
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsMenuViewModel @Inject constructor(
    private val appPreferencesRepository: AppPreferencesRepository,
    private val devSettingsRepository: DevSettingsRepository,
    private val strategyRepository: StrategyRepository,
    garageRepository: GarageRepository,
    credentials: CensusCredentialStore,
    spool: CensusSpool,
    @CensusEnvelopeSpool envelopeSpool: CensusSpool,
    private val censusResetter: CensusIdentityResetter,
    private val censusScheduler: CensusUploadScheduler,
    private val storeLegSwitch: StoreLegSwitch,
) : ViewModel() {

    val garage = garageRepository.garage

    val censusTestBuild = devSettingsRepository.censusTestBuild
    val censusUploadEnabled = devSettingsRepository.censusUploadEnabled
    val censusHost = devSettingsRepository.censusBaseUrl.map { it.removePrefix("https://") }
    val censusInstallIdPrefix = credentials.installIdPrefix
    val censusInstallId = credentials.installId
    val censusLastRun = devSettingsRepository.censusLastRun
    val censusQueued = spool.queued
    val censusEnvelopesQueued = envelopeSpool.queued
    val censusShareCaptures = devSettingsRepository.censusShareCaptures

    fun setCensusShareCaptures(enabled: Boolean) = viewModelScope.launch {
        devSettingsRepository.setCensusShareCaptures(enabled)
    }

    /** The test build's Upload now; it keeps to the Wi-Fi only choice like the daily run. */
    fun uploadCensusNow() = viewModelScope.launch {
        censusScheduler.enqueueNow(devSettingsRepository.censusChoices.first().wifiOnly)
    }

    /** #1185 — forget this phone's census identity; runs on the application scope so Back cannot cancel it half-done. */
    fun resetCensusIdentity() {
        censusResetter.resetAsync()
    }

    // Pass-through flows for the UI
    val evidenceConfig = strategyRepository.evidenceConfig
    val appTheme = appPreferencesRepository.appTheme
    /** Driving / glance mode (#318) — surfaced on General settings. */
    val glanceMode = appPreferencesRepository.glanceMode
    val odometerPrompts = appPreferencesRepository.odometerPrompts
    fun setOdometerPrompts(enabled: Boolean) = viewModelScope.launch { appPreferencesRepository.setOdometerPrompts(enabled) }
    /** #1729: "Store distance lookup", off by default; every write goes through the switch, which closes first. */
    val storeLegLookup = storeLegSwitch.stored
    fun setStoreLegLookup(enabled: Boolean) = viewModelScope.launch { storeLegSwitch.set(enabled) }
    /** Spoken-offer language override (#428 Half B) — surfaced on General settings; null ⇒ system. */
    val ttsLanguageTag = appPreferencesRepository.ttsLanguageTag
    /** Surfaced on Settings home so the Personal Economy nav row shows live $/mi. */
    val userEconomy = appPreferencesRepository.userEconomy

    // Re-using the debug flag from repo as the "Unlock" state
    val isDevModeUnlocked = devSettingsRepository.isDevModeUnlocked

    /** #867 — the bubble's session-presentation experiment switch (Developer Options). */
    val addOnSpeech = devSettingsRepository.addOnSpeech
    fun setAddOnSpeech(value: cloud.trotter.log.gig.domain.offer.story.AddOnSpeech) = viewModelScope.launch {
        devSettingsRepository.setAddOnSpeech(value)
    }

    val bubbleSessionMode = devSettingsRepository.bubbleSessionMode

    private val _versionClickCount = MutableStateFlow(0)
    val versionClickCount = _versionClickCount.asStateFlow()

    fun onVersionClicked() {
        val current = _versionClickCount.value
        if (current < 7) {
            _versionClickCount.value = current + 1
        }
    }

    fun unlockDeveloperMode() = viewModelScope.launch {
        devSettingsRepository.setDevModeUnlocked(true)
    }

    /** #867 — persist the bubble session-presentation mode; the HUD reads it reactively. */
    fun setBubbleSessionMode(mode: BubbleSessionMode) = viewModelScope.launch {
        devSettingsRepository.setBubbleSessionMode(mode)
    }

    // --- Actions ---

    fun setEvidenceMaster(enabled: Boolean) = viewModelScope.launch {
        strategyRepository.setEvidenceMaster(enabled)
    }

    fun updateEvidenceConfig(offers: Boolean, delivery: Boolean, dash: Boolean) =
        viewModelScope.launch {
            strategyRepository.updateEvidenceConfig(offers, delivery, dash)
        }

    fun setTheme(theme: String) = viewModelScope.launch {
        appPreferencesRepository.setTheme(theme)
    }

    fun setGlanceMode(enabled: Boolean) = viewModelScope.launch {
        appPreferencesRepository.setGlanceMode(enabled)
    }

    /** #428 Half B — set (or clear, null ⇒ system) the spoken-offer language override. */
    fun setTtsLanguage(tag: String?) = viewModelScope.launch {
        appPreferencesRepository.setTtsLanguageTag(tag)
    }
}
