package cloud.trotter.log.gig.core.data.settings

import cloud.trotter.log.gig.core.datastore.settings.StoredPreference
import cloud.trotter.log.gig.core.datastore.settings.StoredGasPrice
import cloud.trotter.log.gig.core.datastore.settings.SaveCapture
import cloud.trotter.log.gig.core.datastore.settings.AppPreferencesDataSource
import cloud.trotter.log.gig.core.datastore.settings.SimplePrefs
import cloud.trotter.log.gig.core.data.feed.FuelFeedSwitch
import cloud.trotter.log.gig.core.data.vehicle.GarageRepository
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindowSelection
import cloud.trotter.log.gig.domain.analytics.WindowGranularity
import cloud.trotter.log.gig.domain.evaluation.EconomyFieldGroups
import cloud.trotter.log.gig.domain.evaluation.EconomyDraft
import cloud.trotter.log.gig.domain.evaluation.EconomyField
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.evaluation.SharedEconomy
import cloud.trotter.log.gig.domain.fuel.FuelArea
import cloud.trotter.log.gig.domain.fuel.FuelAreaChoice
import cloud.trotter.log.gig.domain.fuel.FuelPriceStamp
import cloud.trotter.log.gig.domain.model.vehicle.FuelType
import cloud.trotter.log.gig.domain.model.vehicle.VehicleClass
import cloud.trotter.log.gig.domain.model.vehicle.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AppPreferencesRepository @Inject constructor(
    private val dataSource: AppPreferencesDataSource,
    /**
     * S2f removed an unused garage write dependency. The economy now consumes the active vehicle
     * on every read, and vehicle edits use the same source; the garage never reads settings.
     */
    private val garageRepository: GarageRepository,
    /**
     * Every write of the auto gas price flag goes through it, so the fuel feed closes the instant a write may turn auto
     * off, before the store write lands. A write of `is_gas_price_auto` that bypassed this class would skip it.
     */
    private val fuelSwitch: FuelFeedSwitch,
) {
    // ============================================================================================
    // STREAMS
    // ============================================================================================
    val vehicleYear = dataSource.vehicleYear.combine(garageRepository.garage) { old, garage -> garage.active?.profile?.year ?: if (garage.active == null) old else null }
    val vehicleMake = dataSource.vehicleMake.combine(garageRepository.garage) { old, garage -> garage.active?.profile?.make ?: if (garage.active == null) old else null }
    val vehicleModel = dataSource.vehicleModel.combine(garageRepository.garage) { old, garage -> garage.active?.profile?.model ?: if (garage.active == null) old else null }
    val vehicleTrim = dataSource.vehicleTrim
    val estimatedMpg = dataSource.estimatedMpg.combine(garageRepository.garage) { old, garage -> garage.active?.profile?.gasMpg?.toFloat() ?: if (garage.active == null) old else null }
    val isGasPriceAuto = dataSource.isGasPriceAuto
    val gasPrice = dataSource.gasPrice
    /** The fuel feed stamp of the stored [gasPrice]; null when the price did not come from the feed. */
    val gasPriceStamp: Flow<FuelPriceStamp?> = dataSource.gasPriceStamp
    /** The area whose fuel feed price the app uses: the one detected on Automatic (the U.S. until then), or the picked one. */
    val fuelPriceArea: Flow<FuelArea> = dataSource.fuelPriceArea
    /** The fuel price area setting: Automatic with what the phone detected, or an area picked by hand. */
    val fuelPriceAreaChoice: Flow<FuelAreaChoice> = dataSource.fuelPriceAreaChoice
    val odometerPrompts = dataSource.read(SimplePrefs.odometerPrompts)
    val dailyGoalDollars = dataSource.read(SimplePrefs.dailyGoalDollars)
    val analyticsShowMore = dataSource.read(SimplePrefs.analyticsShowMore)
    val vehicleLookupAllowed = dataSource.vehicleLookupAllowed
    val appTheme = dataSource.read(SimplePrefs.appTheme)
    /** Driving / glance mode (#318) — the HUD honors this, the main app window never does. */
    val glanceMode = dataSource.read(SimplePrefs.glanceMode)
    /** Spoken-offer language override (#428 Half B); null ⇒ follow the system locale. */
    val ttsLanguageTag = dataSource.read(SimplePrefs.ttsLanguageTag)

    private val legacyFuelType: Flow<FuelType> = dataSource.fuelType.map { savedType ->
        try {
            FuelType.valueOf(savedType ?: FuelType.REGULAR.name)
        } catch (_: Exception) {
            FuelType.REGULAR
        }
    }
    val fuelType: Flow<FuelType> = legacyFuelType.combine(garageRepository.garage) { old, garage ->
        garage.active?.profile?.gasFuel ?: old
    }

    /**
     * Recap's persisted week (#970, week-only since #1515), restored across tab switches AND app restarts.
     *
     * **Fail-closed decode:** anything that is not a week selection (a stored Day, Month, Lifetime or custom span
     * from before #1515, an unknown name, no granularity) is [AnalyticsWindowSelection.DEFAULT] (the current pay
     * week), never a crash. A **positive** stored offset is clamped to `0`: Recap can never select a future week.
     */
    val analyticsWindow: Flow<AnalyticsWindowSelection> =
        dataSource.analyticsWindow.map { prefs -> decodeAnalyticsWindow(prefs) }

    private fun decodeAnalyticsWindow(prefs: AppPreferencesDataSource.AnalyticsWindowPrefs): AnalyticsWindowSelection =
        if (prefs.granularity == WindowGranularity.WEEK.name) {
            AnalyticsWindowSelection((prefs.offset ?: 0).coerceAtMost(0))
        } else {
            AnalyticsWindowSelection.DEFAULT
        }

    private val legacyVehicleClass: Flow<VehicleClass> = dataSource.vehicleClass.map { saved ->
        try {
            VehicleClass.valueOf(saved ?: VehicleClass.SEDAN.name)
        } catch (_: Exception) {
            VehicleClass.SEDAN
        }
    }
    val vehicleClass: Flow<VehicleClass> = legacyVehicleClass.combine(garageRepository.garage) { old, garage ->
        garage.active?.profile?.legacyClass ?: old
    }

    /**
     * The settings every vehicle shares (gas price, electricity tariff, time model, phone plan, the
     * user-set marks), BEFORE any vehicle is laid on top. One owner: [userEconomy] (the offer
     * evaluator's economy) and the Garage details page both build a vehicle's figures from it, so one
     * car's overrides never leak into another's (#1383 review). Vehicle costs are not read here: the
     * garage profile owns them (#1364).
     */
    val sharedEconomy: Flow<SharedEconomy> = combine(
        dataSource.gasPrice,
        dataSource.electricityPricePerKwh,
        dataSource.avgMinPerMile,
        dataSource.basePickupMin,
        dataSource.expectedAnnualMi,
    ) { price, tariff, minPerMi, basePickup, annualMi ->
        SharedEconomy(
            gasPricePerGallon = price?.toDouble() ?: UserEconomy.DEFAULT_GAS_PRICE_PER_GALLON,
            electricityPricePerKwh = tariff ?: SharedEconomy.DEFAULT_ELECTRICITY_PRICE_PER_KWH,
            avgMinutesPerMile = minPerMi ?: UserEconomy.DEFAULT_MINUTES_PER_MILE,
            basePickupMinutes = basePickup ?: UserEconomy.DEFAULT_BASE_PICKUP_MINUTES,
            expectedAnnualMiles = annualMi ?: UserEconomy.DEFAULT_ANNUAL_MI,
        )
    }
    .combine(
        combine(dataSource.phonePlanTotal, dataSource.phonePlanLines, dataSource.phoneBusinessPercent) { total, lines, percent ->
            Triple(total, lines, percent)
        },
    ) { shared, (total, lines, percent) ->
        shared.copy(
            phonePlanTotal = total ?: UserEconomy.DEFAULT_PHONE_PLAN_TOTAL,
            phonePlanLines = lines ?: UserEconomy.DEFAULT_PHONE_PLAN_LINES,
            phoneBusinessPercent = percent ?: UserEconomy.DEFAULT_PHONE_BUSINESS_PERCENT,
        )
    }
    .combine(dataSource.userSetEconomyFields) { shared, savedNames ->
        shared.copy(userSetFields = parseUserSetFields(savedNames))
    }

    val userEconomy: Flow<UserEconomy> = sharedEconomy
    .combine(dataSource.legacyVehicleProfile) { shared, legacy -> shared to legacy }
    .combine(garageRepository.garage) { (shared, legacy), garage ->
        val profile = garage.active?.profile ?: legacy ?: GasCar()
        UserEconomy.from(profile, shared).copy(activeVehicleId = garage.active?.id)
    }

    val activeVehicleId: Flow<String?> = garageRepository.garage.map { it.active?.id }

    // EconomyField owns its own legacy-name aliasing (#469) — see
    // EconomyField.fromPersistedName.
    private fun parseUserSetFields(names: Set<String>): Set<EconomyField> =
        names.mapNotNull(EconomyField::fromPersistedName).toSet()

    // ============================================================================================
    // WRITE ACTIONS
    // ============================================================================================
    /** A feed price with its stamp; written only while auto is still on (false when skipped). */
    suspend fun updateGasPrice(price: Float, stamp: FuelPriceStamp): Boolean = dataSource.updateGasPrice(price, stamp)

    suspend fun setFuelPriceArea(area: FuelArea) = dataSource.setFuelPriceArea(area)

    suspend fun setFuelPriceAreaAutomatic() = dataSource.setFuelPriceAreaAutomatic()

    /** The area the phone worked out from a GPS fix; only the code is stored. */
    suspend fun setDetectedFuelArea(area: FuelArea) = dataSource.setDetectedFuelArea(area)

    /**
     * Manual pump-price override that also turns auto off (#693) — the bubble's
     * between-dash quick edit routes here so no feed price replaces it. Frozen-economics
     * invariant (#314): this only affects FUTURE evaluations; already-recorded deliveries keep their
     * frozen cost basis.
     */
    suspend fun updateGasPriceManual(price: Float) = updateGasPriceManual(price, null)
    suspend fun updateGasPriceManual(price: Float, capture: SaveCapture<StoredGasPrice>?) =
        fuelSwitch.write(mayClose = true) { dataSource.updateGasPriceManual(price, capture) }

    /**
     * "Use auto price" (#722): turns auto on AND applies a feed price with its stamp in one write; the bubble's
     * MANUAL-mode chip routes here. The inverse of [updateGasPriceManual]. Frozen-economics invariant (#314): affects
     * only FUTURE evaluations.
     */
    suspend fun updateGasPriceAuto(price: Float, stamp: FuelPriceStamp) =
        fuelSwitch.write(mayClose = false) { dataSource.updateGasPriceAuto(price, stamp) }

    /** How many writes of the auto gas price flag have started; [updateGasPriceAutoIfUnchanged] compares against it. */
    fun gasAutoRevision(): Long = fuelSwitch.revision()

    /**
     * [updateGasPriceAuto] only when no write of the auto gas price flag started after [since] (a typed price, auto
     * turned off, an undo): false, writing nothing, when one did. "Use auto price" reads [since] before its download.
     */
    suspend fun updateGasPriceAutoIfUnchanged(price: Float, stamp: FuelPriceStamp, since: Long): Boolean =
        fuelSwitch.writeIfUnchanged(since) { dataSource.updateGasPriceAuto(price, stamp) } != null
    // Deferred saves commit their captured garage profile once, then mirror legacy preferences.
    suspend fun mirrorFuelType(type: FuelType) = dataSource.updateFuelType(type.name)
    suspend fun mirrorVehicleClass(type: VehicleClass) = dataSource.updateVehicleClass(type.name)

    suspend fun setDailyGoalDollars(value: Double?) = dataSource.write(SimplePrefs.dailyGoalDollars, value)

    suspend fun setOdometerPrompts(enabled: Boolean) = dataSource.write(SimplePrefs.odometerPrompts, enabled)

    suspend fun setAnalyticsShowMore(enabled: Boolean) = dataSource.write(SimplePrefs.analyticsShowMore, enabled)
    suspend fun setVehicleLookupAllowed(allowed: Boolean) = dataSource.setVehicleLookupAllowed(allowed)
    suspend fun setTheme(theme: String) = dataSource.write(SimplePrefs.appTheme, theme)
    suspend fun setGlanceMode(enabled: Boolean) = dataSource.write(SimplePrefs.glanceMode, enabled)

    /**
     * #970 — persist Recap's week. The DataStore is the single source of truth for the selection: Recap and
     * Home write here and Recap reads [analyticsWindow] back reactively (no optimistic local copy, Principle 5).
     */
    suspend fun setAnalyticsWindow(selection: AnalyticsWindowSelection) =
        dataSource.setAnalyticsWindow(granularity = WindowGranularity.WEEK.name, offset = selection.weekOffset)

    /**
     * #428 Half B — set (or clear, null) the spoken-offer language override (BCP-47 tag). Null
     * follows the system locale. The [TtsEffectHandler] observes [ttsLanguageTag] reactively, so
     * the change re-languages the live engine + spoken copy without a restart.
     */
    suspend fun setTtsLanguageTag(tag: String?) = dataSource.write(SimplePrefs.ttsLanguageTag, tag)

    suspend fun mirrorEconomySettings(
        year: String, make: String, model: String, trim: String,
        mpg: Float, isGasAuto: Boolean, price: Float, stamp: FuelPriceStamp?,
    ) = fuelSwitch.write(mayClose = !isGasAuto) {
        dataSource.updateEconomySettings(year, make, model, trim, mpg, isGasAuto, price, stamp)
    }

    suspend fun updatePhoneTotal(value: Double) = updatePhoneTotal(value, null)
    suspend fun updatePhoneTotal(value: Double, capture: SaveCapture<StoredPreference<Double>>?) = dataSource.updatePhoneTotal(value, capture)
    suspend fun updatePhoneLines(value: Int) = updatePhoneLines(value, null)
    suspend fun updatePhoneLines(value: Int, capture: SaveCapture<StoredPreference<Int>>?) = dataSource.updatePhoneLines(value, capture)
    suspend fun updatePhoneShare(value: Double) = updatePhoneShare(value, null)
    suspend fun updatePhoneShare(value: Double, capture: SaveCapture<StoredPreference<Double>>?) = dataSource.updatePhoneShare(value, capture)
    suspend fun updateElectricityPrice(value: Double) = updateElectricityPrice(value, null)
    suspend fun updateElectricityPrice(value: Double, capture: SaveCapture<StoredPreference<Double>>?) = dataSource.updateElectricityPrice(value, capture)
    suspend fun setGasPriceAuto(value: Boolean) = setGasPriceAuto(value, null)
    suspend fun setGasPriceAuto(value: Boolean, capture: SaveCapture<StoredPreference<Boolean>>?) =
        fuelSwitch.write(mayClose = !value) { dataSource.setGasPriceAuto(value, capture) }
    suspend fun setTimeConstantOverride(field: EconomyField, value: Double?) = setTimeConstantOverride(field, value, null)
    suspend fun setTimeConstantOverride(field: EconomyField, value: Double?, capture: SaveCapture<StoredPreference<Double>>?) = dataSource.setTimeConstantOverride(field, value, capture)

    suspend fun restoreElectricityPrice(previous: StoredPreference<Double>, expected: StoredPreference<Double>, current: () -> Boolean = { true }) = dataSource.restoreElectricityPrice(previous, expected, current)
    suspend fun restorePhoneTotal(previous: StoredPreference<Double>, expected: StoredPreference<Double>, current: () -> Boolean = { true }) = dataSource.restorePhoneTotal(previous, expected, current)
    suspend fun restorePhoneLines(previous: StoredPreference<Int>, expected: StoredPreference<Int>, current: () -> Boolean = { true }) = dataSource.restorePhoneLines(previous, expected, current)
    suspend fun restorePhoneShare(previous: StoredPreference<Double>, expected: StoredPreference<Double>, current: () -> Boolean = { true }) = dataSource.restorePhoneShare(previous, expected, current)
    suspend fun restoreGasPriceAuto(previous: StoredPreference<Boolean>, expected: StoredPreference<Boolean>, current: () -> Boolean = { true }) =
        fuelSwitch.write(mayClose = previous.value != true) { dataSource.restoreGasPriceAuto(previous, expected, current) }
    suspend fun restoreGasPriceManual(previous: StoredGasPrice, expected: StoredGasPrice, current: () -> Boolean = { true }) =
        fuelSwitch.write(mayClose = previous.auto.value != true) { dataSource.restoreGasPriceManual(previous, expected, current) }
    suspend fun restoreTimeConstantOverride(field: EconomyField, previous: StoredPreference<Double>, expected: StoredPreference<Double>, current: () -> Boolean = { true }) = dataSource.restoreTimeConstantOverride(field, previous, expected, current)

    /** Legacy app_prefs writes only; deferred editors own their targeted garage write. */
    suspend fun mirrorUserSetEconomy(draft: EconomyDraft) {
        fun edited(field: EconomyField, value: Double): Double? = value.takeIf { field in draft.userSetFields }
        for (group in EconomyFieldGroups.entries) {
            if (group.fields.none { it in draft.userSetFields }) continue
            when (val value = group.read(draft)) {
                // These have dedicated mirror methods used by deferred editors.
                is EconomyFieldGroups.VehicleClassValue,
                is EconomyFieldGroups.Mpg,
                is EconomyFieldGroups.GasPrice -> Unit
                is EconomyFieldGroups.Tires -> dataSource.updateTireCost(
                    edited(EconomyField.TIRE_COST, value.cost),
                    edited(EconomyField.TIRE_LIFETIME, value.lifetime),
                )
                is EconomyFieldGroups.Oil -> dataSource.updateOilCost(
                    edited(EconomyField.OIL_COST, value.cost),
                    edited(EconomyField.OIL_INTERVAL, value.interval),
                )
                is EconomyFieldGroups.Brakes -> dataSource.updateBrakesCost(
                    edited(EconomyField.BRAKES_COST, value.cost),
                    edited(EconomyField.BRAKES_INTERVAL, value.interval),
                )
                is EconomyFieldGroups.Fluids -> dataSource.updateFluidsCost(
                    edited(EconomyField.FLUIDS_COST, value.cost),
                    edited(EconomyField.FLUIDS_INTERVAL, value.interval),
                )
                is EconomyFieldGroups.Misc -> dataSource.updateMiscMaintenance(
                    edited(EconomyField.MISC_YEARLY, value.yearly),
                    edited(EconomyField.MISC_YEARLY_MI, value.miles),
                )
                is EconomyFieldGroups.Depreciation -> dataSource.updateDepreciation(
                    value.include.takeIf { EconomyField.INCLUDE_DEPRECIATION in draft.userSetFields },
                    edited(EconomyField.PURCHASE_PRICE, value.price),
                    edited(EconomyField.TOTAL_LIFETIME_MI, value.lifetime),
                )
                is EconomyFieldGroups.Insurance -> dataSource.updateInsuranceDelta(value.value)
                is EconomyFieldGroups.Registration -> dataSource.updateRegistrationDelta(value.value)
                is EconomyFieldGroups.AnnualMiles -> dataSource.updateExpectedAnnualMi(value.value)
                is EconomyFieldGroups.Phone -> {
                    if (EconomyField.PHONE_PLAN_TOTAL in draft.userSetFields) dataSource.updatePhoneTotal(value.total)
                    if (EconomyField.PHONE_PLAN_LINES in draft.userSetFields) dataSource.updatePhoneLines(value.lines)
                    if (EconomyField.PHONE_BUSINESS_PERCENT in draft.userSetFields) dataSource.updatePhoneShare(value.percent)
                }
                is EconomyFieldGroups.Pace -> dataSource.setTimeConstantOverride(EconomyField.AVG_MIN_PER_MILE, value.value)
                is EconomyFieldGroups.Chain, is EconomyFieldGroups.Battery,
                is EconomyFieldGroups.Belt, is EconomyFieldGroups.Consumption -> Unit
                is EconomyFieldGroups.Tariff -> dataSource.updateElectricityPrice(value.value)
                is EconomyFieldGroups.Pickup -> dataSource.setTimeConstantOverride(EconomyField.BASE_PICKUP_MIN, value.value)
            }
        }
    }

    /** Removes the auto gas price flag among the rest, so auto is off afterwards. */
    suspend fun resetSharedEconomyDefaults() = fuelSwitch.write(mayClose = true) { dataSource.resetSharedEconomyDefaults() }

    suspend fun clearPreferences() {
        Timber.tag(TAG).w("Clearing App Preferences")
        fuelSwitch.write(mayClose = true) { dataSource.clear() }
    }

    private companion object {
        private const val TAG = "AppPrefs"
    }
}
