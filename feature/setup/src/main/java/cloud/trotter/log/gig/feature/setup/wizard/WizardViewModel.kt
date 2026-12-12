package cloud.trotter.log.gig.feature.setup.wizard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.feed.RulesFeedSwitch
import cloud.trotter.log.gig.core.data.fuel.FetchedGasPrice
import cloud.trotter.log.gig.core.data.fuel.FuelPriceRepository
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.data.state.AppStateRepository
import cloud.trotter.log.gig.core.data.strategy.StrategyRepository
import cloud.trotter.log.gig.core.data.vehicle.ActivateOn
import cloud.trotter.log.gig.core.data.vehicle.GarageRepository
import cloud.trotter.log.gig.core.data.vehicle.VehiclesUnreadableException
import cloud.trotter.log.gig.core.data.vehicle.VehicleRepository
import cloud.trotter.log.gig.domain.config.OfferStrategy
import cloud.trotter.log.gig.domain.evaluation.EconomyField
import cloud.trotter.log.gig.domain.evaluation.MetricType
import cloud.trotter.log.gig.domain.evaluation.ScoringRule
import cloud.trotter.log.gig.domain.evaluation.EconomyFieldGroups
import cloud.trotter.log.gig.domain.model.vehicle.FuelType
import cloud.trotter.log.gig.domain.model.vehicle.*
import cloud.trotter.log.gig.feature.setup.wizard.model.GasPriceSource
import cloud.trotter.log.gig.feature.setup.wizard.model.SaveFailure
import cloud.trotter.log.gig.feature.setup.wizard.model.SaveStatus
import cloud.trotter.log.gig.feature.setup.wizard.model.VehicleSaveChoice
import cloud.trotter.log.gig.feature.setup.wizard.model.WizardState
import cloud.trotter.log.gig.feature.setup.wizard.model.WizardStep
import cloud.trotter.log.gig.feature.setup.wizard.model.toEconomyDraft
import cloud.trotter.log.gig.feature.setup.wizard.model.toVehicleProfile
import cloud.trotter.log.gig.feature.setup.wizard.model.withTypeDefaults
import cloud.trotter.log.gig.feature.setup.wizard.vehicle.VehicleDraft
import cloud.trotter.log.gig.feature.setup.wizard.vehicle.VehicleDraftState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** Wizard-layer sentinel for vehicle pickers (#364) — moved out of the data layer. */
const val VEHICLE_NOT_LISTED = "Not Listed"

@HiltViewModel
class WizardViewModel @Inject constructor(
    private val strategyRepository: StrategyRepository,
    private val appPreferencesRepository: AppPreferencesRepository,
    private val appStateRepository: AppStateRepository,
    private val vehicleRepository: VehicleRepository,
    private val gasPriceRepository: FuelPriceRepository,
    private val garageRepository: GarageRepository,
    /** #640: "Keep recognition rules up to date", asked in setup and saved with the rest. */
    private val rulesFeedSwitch: RulesFeedSwitch,
) : ViewModel() {

    private val _state = MutableStateFlow(WizardState())
    val state = _state.asStateFlow()
    val vehicleDraft = VehicleDraft(
        vehicleRepository, viewModelScope, VehicleDraftState(),
        onShapeChanged = ::applyVehicleShapeDefaults,
        onTrimDetails = ::applyTrimDetails,
        onTypeChanged = ::applyVehicleTypeDefaults,
    )
    val steps = vehicleDraft.state.map { vehicle ->
        WizardStep.entries.filter { it != WizardStep.GAS_PRICE || EconomyField.GAS_PRICE in EconomyFieldGroups.fieldsFor(vehicle.profile) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, WizardStep.entries)

    private fun applyVehicleShapeDefaults() {
        _state.update { it.withTypeDefaults(vehicleDraft.state.value) }
    }

    private fun applyVehicleTypeDefaults() {
        _state.update {
            it.copy(userSetEconomyFields = it.userSetEconomyFields -
                (EconomyFieldGroups.vehicleFields - VehicleDraftState.fields))
                .withTypeDefaults(vehicleDraft.state.value)
        }
    }

    private val _saveStatus = MutableStateFlow<SaveStatus>(SaveStatus.Idle)
    /** The save's outcome (#1473): the completion sheet opens only on [SaveStatus.Saved] or [SaveStatus.Failed]. */
    val saveStatus = _saveStatus.asStateFlow()

    /**
     * The Garage's active vehicle, live (#1474). With one, the save asks the dasher whether setup updates it or adds
     * a new vehicle; null on a first run with nothing active, where the save adds one and makes it active.
     */
    val activeVehicle: StateFlow<Vehicle?> = garageRepository.garage.map { it.active }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The vehicle choice of the last save, so a Retry writes the same vehicle. */
    private var vehicleChoice: VehicleSaveChoice? = null

    private var garageDraftLoaded = false

    init {
        Timber.tag("WizardViewModel").v("Initializing WizardViewModel")
        loadExistingSettings()
    }

    private fun loadExistingSettings() {
        viewModelScope.launch {
            val garage = garageRepository.garage.first()
            val activeProfile = garage.active?.profile
            val storedEconomy = appPreferencesRepository.userEconomy.first()
            // Provide safe defaults for the nullable DataStore flows!
            val currentYear = if (activeProfile != null) activeProfile.year.orEmpty() else appPreferencesRepository.vehicleYear.first().orEmpty()
            val currentMake = if (activeProfile != null) activeProfile.make.orEmpty() else appPreferencesRepository.vehicleMake.first().orEmpty()
            val currentModel = if (activeProfile != null) activeProfile.model.orEmpty() else appPreferencesRepository.vehicleModel.first().orEmpty()
            val currentTrim = if (activeProfile != null) "" else appPreferencesRepository.vehicleTrim.first().orEmpty()
            val currentMpg = if (activeProfile != null) {
                (activeProfile.gasMpg?.takeIf { it > 0 } ?: storedEconomy.vehicleMpg).toFloat()
            } else {
                appPreferencesRepository.estimatedMpg.first()?.takeIf { it > 0f }
                    ?: storedEconomy.vehicleMpg.toFloat()
            }
            val currentFuelType =
                activeProfile?.gasFuel ?: appPreferencesRepository.fuelType.first()
            val currentGasAuto = appPreferencesRepository.isGasPriceAuto.first()
            val currentKeepRules = rulesFeedSwitch.current()
            val currentGasPrice = appPreferencesRepository.gasPrice.first() ?: WizardState().gasPrice
            val currentGasStamp = appPreferencesRepository.gasPriceStamp.first()

            val currentProtectMode = strategyRepository.protectStatsMode.first()
            val currentStrategy =
                if (currentProtectMode) OfferStrategy.PROTECT_STATUS else OfferStrategy.CHERRY_PICKER

            val rules = strategyRepository.scoringRules.first()
            val minPayoutRule = rules.filterIsInstance<ScoringRule.MetricRule>()
                .find { it.metricType == MetricType.PAYOUT }
            val targetHourlyRule = rules.filterIsInstance<ScoringRule.MetricRule>()
                .find { it.metricType == MetricType.ACTIVE_HOURLY }
            val maxDistanceRule = rules.filterIsInstance<ScoringRule.MetricRule>()
                .find { it.metricType == MetricType.MAX_DISTANCE }
            val maxItemsRule = rules.filterIsInstance<ScoringRule.MetricRule>()
                .find { it.metricType == MetricType.ITEM_COUNT }

            // The currently-stored UserEconomy already merges class-derived defaults
            // with persisted user-set values, so just snapshot it for the wizard.
            vehicleDraft.load(VehicleDraftState.from(
                profile = activeProfile, economy = storedEconomy,
                year = currentYear, make = currentMake, model = currentModel, trim = currentTrim,
                mpg = currentMpg, lookupAllowed = vehicleDraft.state.value.lookupAllowed,
            ))
            _state.update { currentState ->
                currentState.copy(
                    fuelType = currentFuelType,
                    isGasPriceAuto = currentGasAuto,
                    keepRulesUpToDate = currentKeepRules,
                    gasPrice = currentGasPrice,
                    gasPriceSource = GasPriceSource.stored(currentGasAuto, currentGasStamp),
                    strategy = currentStrategy,

                    enforceMinPayout = minPayoutRule?.autoDeclineOnFail ?: false,
                    minPayout = minPayoutRule?.targetValue ?: 5.0f,
                    enforceTargetHourly = targetHourlyRule?.autoDeclineOnFail ?: false,
                    targetHourly = targetHourlyRule?.targetValue ?: 20.0f,
                    enforceMaxDistance = maxDistanceRule?.autoDeclineOnFail ?: false,
                    maxDistance = maxDistanceRule?.targetValue ?: 10.0f,
                    maxItems = maxItemsRule?.targetValue ?: 15.0f,

                    // Personal Economy v2 (#145)
                    wear = storedEconomy.wear,
                    fixed = storedEconomy.fixed,
                    phonePlanTotal = storedEconomy.phonePlanTotal,
                    phonePlanLines = storedEconomy.phonePlanLines,
                    phoneBusinessPercent = storedEconomy.phoneBusinessPercent,
                    avgMinutesPerMile = storedEconomy.avgMinutesPerMile,
                    basePickupMinutes = storedEconomy.basePickupMinutes,
                    userSetEconomyFields = storedEconomy.userSetFields - VehicleDraftState.fields,
                )
            }
            garageDraftLoaded = true
            // Wait for saved preferences before any startup gas price request.
            attemptAutoGasPriceFetch()
            val vehicleLookupAllowed = appPreferencesRepository.vehicleLookupAllowed.first()
            if (vehicleLookupAllowed) vehicleDraft.allowLookup()
        }
    }

    fun allowVehicleLookup() {
        viewModelScope.launch {
            appPreferencesRepository.setVehicleLookupAllowed(true)
            vehicleDraft.allowLookup()
        }
    }

    fun updateChainCost(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(chainCost = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.CHAIN_COST)
    }

    fun updateChainLifetime(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(chainLifeMi = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.CHAIN_LIFETIME)
    }

    fun updateBatteryCost(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(batteryCost = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.BATTERY_COST)
    }

    fun updateBatteryLifetime(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(batteryLifeMi = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.BATTERY_LIFETIME)
    }

    fun updateBeltCost(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(beltCost = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.BELT_COST)
    }

    fun updateBeltLifetime(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(beltLifeMi = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.BELT_LIFETIME)
    }

    fun updateTireCost(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(tireSetCost = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.TIRE_COST)
    }

    fun updateTireLifetime(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(tireLifetimeMi = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.TIRE_LIFETIME)
    }

    fun updateOilCost(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(oilCost = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.OIL_COST)
    }

    fun updateOilInterval(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(oilIntervalMi = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.OIL_INTERVAL)
    }

    fun updateBrakesCost(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(brakesCost = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.BRAKES_COST)
    }

    fun updateBrakesInterval(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(brakesIntervalMi = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.BRAKES_INTERVAL)
    }

    fun updateFluidsCost(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(fluidsCost = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.FLUIDS_COST)
    }

    fun updateFluidsInterval(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(fluidsIntervalMi = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.FLUIDS_INTERVAL)
    }

    fun updateMiscYearly(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(miscYearly = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.MISC_YEARLY)
    }

    fun updateMiscMiles(value: Double) = _state.update {
        it.copy(wear = it.wear.copy(miscYearlyMi = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.MISC_YEARLY_MI)
    }

    fun updateDepreciationInclude(value: Boolean) = _state.update {
        it.copy(fixed = it.fixed.copy(includeDepreciation = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.INCLUDE_DEPRECIATION)
    }

    fun updatePurchasePrice(value: Double) = _state.update {
        it.copy(fixed = it.fixed.copy(purchasePrice = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.PURCHASE_PRICE)
    }

    fun updateLifetimeMiles(value: Double) = _state.update {
        it.copy(fixed = it.fixed.copy(totalLifetimeMi = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.TOTAL_LIFETIME_MI)
    }

    fun updateInsuranceDelta(value: Double) = _state.update {
        it.copy(fixed = it.fixed.copy(insuranceDeltaPerMonth = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.INSURANCE_DELTA)
    }

    fun updateRegistrationDelta(value: Double) = _state.update {
        it.copy(fixed = it.fixed.copy(registrationDeltaPerYear = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.REGISTRATION_DELTA)
    }

    fun updateExpectedAnnualMiles(value: Double) = _state.update {
        it.copy(fixed = it.fixed.copy(expectedAnnualMiles = value), userSetEconomyFields = it.userSetEconomyFields + EconomyField.EXPECTED_ANNUAL_MI)
    }

    fun updatePhoneTotal(value: Double) = _state.update {
        it.copy(phonePlanTotal = value, userSetEconomyFields = it.userSetEconomyFields + EconomyField.PHONE_PLAN_TOTAL)
    }

    fun updatePhoneLines(value: Int) = _state.update {
        it.copy(phonePlanLines = value, userSetEconomyFields = it.userSetEconomyFields + EconomyField.PHONE_PLAN_LINES)
    }

    fun updatePhoneShare(value: Double) = _state.update {
        it.copy(phoneBusinessPercent = value, userSetEconomyFields = it.userSetEconomyFields + EconomyField.PHONE_BUSINESS_PERCENT)
    }

    fun updatePace(value: Double) = _state.update {
        it.copy(avgMinutesPerMile = value, userSetEconomyFields = it.userSetEconomyFields + EconomyField.AVG_MIN_PER_MILE)
    }

    fun updatePickup(value: Double) = _state.update {
        it.copy(basePickupMinutes = value, userSetEconomyFields = it.userSetEconomyFields + EconomyField.BASE_PICKUP_MIN)
    }

    /** With auto on, a fuel whose price a lookup already returned shows that price and its stamp. */
    private fun WizardState.withFuel(type: FuelType): WizardState {
        val cached = fetchedGasPrices[type]
        return if (isGasPriceAuto && cached != null) {
            copy(fuelType = type, gasPrice = cached.price,
                gasPriceSource = GasPriceSource.Lookup(cached.stamp), gasPriceLookupFailed = false)
        } else {
            copy(fuelType = type)
        }
    }

    /** Whether a lookup has returned in this wizard; its map holds every gas fuel the area's chain prices. */
    private var lookedUp = false

    /** The lookup in flight, shared by every caller until it returns; cancelled when auto turns off. */
    private var lookup: Job? = null

    /**
     * Stops a lookup in flight: a one-shot grant dies with its coroutine, so no request is sent after auto turns off
     * or a typed price replaces the figure.
     */
    private fun cancelLookup() {
        lookup?.cancel()
        lookup = null
        _state.update { it.copy(isFetchingGasPrice = false) }
    }

    private fun applyTrimDetails(details: VehicleDetails) {
        _state.update { it.withFuel(details.fuelType) }
    }

    /**
     * A fuel switch reads the last lookup's map, which holds every gas fuel: a fuel missing from it has no price in
     * the area's chain. Only with auto on and no lookup returned yet does it look up.
     */
    fun updateFuelType(type: FuelType) {
        _state.update { it.withFuel(type) }
        if (type == FuelType.ELECTRICITY || !_state.value.isGasPriceAuto || _state.value.fetchedGasPrices[type] != null) return
        if (lookedUp) _state.update { it.withLookup(type, null) } else attemptAutoGasPriceFetch()
    }

    /**
     * Applies a lookup's answer for [type] to the shown figure: a price is shown as a lookup; nothing keeps the
     * figure and its source and marks the lookup failed. Ignored once auto is off or the fuel changed.
     */
    private fun WizardState.withLookup(type: FuelType, fetched: FetchedGasPrice?): WizardState = when {
        !isGasPriceAuto || fuelType != type -> this
        fetched != null -> copy(gasPrice = fetched.price,
            gasPriceSource = GasPriceSource.Lookup(fetched.stamp), gasPriceLookupFailed = false)
        else -> copy(gasPriceLookupFailed = true)
    }

    fun toggleAutoGasPrice(isAuto: Boolean) {
        if (!isAuto) cancelLookup()
        _state.update {
            if (isAuto) it.copy(isGasPriceAuto = true, gasPriceLookupFailed = false)
            else it.copy(isGasPriceAuto = false, gasPriceSource = GasPriceSource.Typed, gasPriceLookupFailed = false)
        }
        if (isAuto) attemptAutoGasPriceFetch()
    }

    /** A typed price turns auto off, as the Costs screen's manual price does (#722), so no lookup replaces it. */
    fun updateGasPrice(price: Float) {
        cancelLookup()
        _state.update {
            it.copy(gasPrice = price, isGasPriceAuto = false, gasPriceSource = GasPriceSource.Typed, gasPriceLookupFailed = false)
        }
    }

    fun attemptAutoGasPriceFetch() {
        if (!_state.value.isGasPriceAuto || EconomyField.GAS_PRICE !in EconomyFieldGroups.fieldsFor(vehicleDraft.state.value.profile)) return
        // One lookup serves every fuel type, and its answer is applied to the fuel selected when it returns.
        if (lookup?.isActive == true) return

        // The launched coroutine is the dasher's act: a one-shot grant minted inside lookUp lives no longer than it.
        lookup = viewModelScope.launch {
            _state.update { it.copy(isFetchingGasPrice = true) }
            val fetched = try {
                gasPriceRepository.lookUp().prices
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.tag("Wizard").w("Gas price lookup failed: %s", error.javaClass.simpleName)
                emptyMap()
            }
            lookedUp = true

            _state.update { currentState ->
                currentState.copy(fetchedGasPrices = fetched, isFetchingGasPrice = false)
                    .withLookup(currentState.fuelType, fetched[currentState.fuelType])
            }
        }
    }

    fun updateStrategy(strategy: OfferStrategy) {
        _state.update { it.copy(strategy = strategy) }
    }

    fun toggleEnforcement(step: WizardStep, enforce: Boolean) {
        _state.update {
            when (step) {
                WizardStep.MIN_PAYOUT -> it.copy(enforceMinPayout = enforce)
                WizardStep.TARGET_HOURLY -> it.copy(enforceTargetHourly = enforce)
                WizardStep.MAX_DISTANCE -> it.copy(enforceMaxDistance = enforce)
                else -> it
            }
        }
    }

    fun updateMinPayout(amount: Float) {
        _state.update { it.copy(minPayout = amount) }
    }

    fun updateTargetHourly(amount: Float) {
        _state.update { it.copy(targetHourly = amount) }
    }

    fun updateMaxDistance(miles: Float) {
        _state.update { it.copy(maxDistance = miles) }
    }

    fun updateMaxItems(items: Float) {
        _state.update { it.copy(maxItems = items) }
    }

    /**
     * Skip = a true skip (#347): mark first-run complete and write NOTHING else.
     * A later re-run + Skip must never reset tuned strategy/economy settings —
     * the old path funneled Skip through the save, silently restoring
     * hardcoded automation defaults.
     */
    fun skipAndFinish(onComplete: () -> Unit) {
        viewModelScope.launch {
            appStateRepository.setFirstRunComplete()
            onComplete()
        }
    }

    /**
     * Runs the save and reports its outcome in [saveStatus] (#1473). A second call while one runs is ignored. A
     * vehicle failure still writes the targets and costs and reports [SaveFailure.VEHICLE]; any other write that
     * throws reports [SaveFailure.SETTINGS]. A failed save leaves [state] and the vehicle draft as they were, so a
     * Retry (no [choice]) runs the same save with the last choice: a vehicle the failed try already added is updated
     * instead of a second one added.
     *
     * #1474: with an [activeVehicle], nothing is saved until the dasher has made a [choice]; a first run with none
     * adds a vehicle and makes it active.
     */
    fun save(choice: VehicleSaveChoice? = null) {
        if (!garageDraftLoaded || _saveStatus.value == SaveStatus.Saving) return
        val target = choice ?: vehicleChoice
            ?: if (activeVehicle.value == null) VehicleSaveChoice.AddNew else return
        vehicleChoice = target
        _saveStatus.value = SaveStatus.Saving
        val finalState = _state.value
        val vehicle = vehicleDraft.state.value
        if (!finalState.isGasPriceAuto) cancelLookup()
        // #640: an off answer turns the rules feed off now, before any write, and is saved first; an on answer is
        // saved last, so a write that fails or never finishes can never leave the feed on.
        if (!finalState.keepRulesUpToDate) rulesFeedSwitch.forgetNow()
        viewModelScope.launch {
            _saveStatus.value = try {
                if (!finalState.keepRulesUpToDate) saveRulesChoice(false)
                val vehicleSaved = saveVehicle(finalState, vehicle, target)
                saveSettings(finalState, vehicle)
                if (vehicleSaved) SaveStatus.Saved else SaveStatus.Failed(SaveFailure.VEHICLE)
            } catch (cancelled: CancellationException) {
                _saveStatus.value = SaveStatus.Idle
                throw cancelled
            } catch (error: Exception) {
                Timber.tag("Wizard").w("Setup save failed: %s", error.javaClass.simpleName)
                SaveStatus.Failed(SaveFailure.SETTINGS)
            }
        }
    }

    /** #640: the rules question's answer; saved by [save], so Skip leaves the switch as it was. */
    fun setKeepRulesUpToDate(on: Boolean) {
        _state.update { it.copy(keepRulesUpToDate = on) }
    }

    private suspend fun saveRulesChoice(on: Boolean) {
        check(rulesFeedSwitch.set(on)) { "rules updates choice not saved" }
    }

    /** The dasher closed a failure to go back to setup; their answers are still in [state]. */
    fun dismissSaveFailure() {
        if (_saveStatus.value is SaveStatus.Failed) _saveStatus.value = SaveStatus.Idle
    }

    /**
     * True when the wizard's vehicle was written to the vehicle [choice] names; a failure is logged by class name
     * only. The target is fixed when the save starts, so a switch during it does not redirect this draft.
     */
    private suspend fun saveVehicle(
        finalState: WizardState, vehicle: VehicleDraftState, choice: VehicleSaveChoice,
    ): Boolean = try {
        if (!garageRepository.garage.first().readable) throw VehiclesUnreadableException()
        val profile = finalState.toVehicleProfile(vehicle).withGas(fuelType = finalState.fuelType)
        when (choice) {
            is VehicleSaveChoice.Update -> check(garageRepository.updateProfile(choice.vehicleId, profile))
            VehicleSaveChoice.AddNew -> {
                val added = garageRepository.addVehicle(null, System.currentTimeMillis(), profile, ActivateOn.ALWAYS)
                // A Retry updates the vehicle this save added instead of adding a second one.
                vehicleChoice = VehicleSaveChoice.Update(added.id)
            }
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Timber.tag("Wizard").w("%s", error.javaClass.simpleName)
        false
    }

    private suspend fun saveSettings(finalState: WizardState, vehicle: VehicleDraftState) {
        appPreferencesRepository.mirrorFuelType(finalState.fuelType)
        appPreferencesRepository.mirrorVehicleClass(vehicle.vehicleClass)
        appPreferencesRepository.mirrorUserSetEconomy(finalState.toEconomyDraft(vehicle))

        appPreferencesRepository.mirrorEconomySettings(
            vehicle.year, vehicle.make,
            vehicle.model, vehicle.trim,
            vehicle.mpg, finalState.isGasPriceAuto, finalState.gasPrice,
            stamp = (finalState.gasPriceSource as? GasPriceSource.Lookup)?.stamp,
        )

        val isProtectStatus = finalState.strategy == OfferStrategy.PROTECT_STATUS

        strategyRepository.setProtectStatsMode(isProtectStatus)
        // allowShopping is NOT collected by any wizard step (SHOPPING collects
        // maxItems only) — settings own that toggle; the wizard must not touch it.

        val currentRules = strategyRepository.scoringRules.first().toMutableList()
        val updatedRules = currentRules.map { rule ->
            if (rule is ScoringRule.MetricRule) {
                when (rule.metricType) {
                    MetricType.PAYOUT -> rule.copy(
                        isEnabled = true,
                        targetValue = finalState.minPayout,
                        autoDeclineOnFail = finalState.enforceMinPayout
                    )

                    MetricType.ACTIVE_HOURLY -> rule.copy(
                        isEnabled = true,
                        targetValue = finalState.targetHourly,
                        autoDeclineOnFail = finalState.enforceTargetHourly
                    )

                    MetricType.MAX_DISTANCE -> rule.copy(
                        isEnabled = true,
                        targetValue = finalState.maxDistance,
                        autoDeclineOnFail = finalState.enforceMaxDistance
                    )

                    MetricType.ITEM_COUNT -> rule.copy(
                        isEnabled = true,
                        targetValue = finalState.maxItems,
                        autoDeclineOnFail = false
                    )

                    else -> rule
                }
            } else rule
        }

        strategyRepository.updateRules(updatedRules)
        if (finalState.keepRulesUpToDate) saveRulesChoice(true)
        appStateRepository.setFirstRunComplete()
    }
}
