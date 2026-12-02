package cloud.trotter.log.gig.domain.evaluation

import cloud.trotter.log.gig.domain.model.vehicle.*

data class TravelProfile(val minutesPerMile: Double, val basePickupMinutes: Double)

/**
 * One vehicle cost the economy editors show as its own row. [VehicleEconomyDisclosure.perMile] owns each part's
 * rate and [VehicleEconomyInputs] sums the same rates, so a row and the evaluator's cost per mile cannot disagree
 * (#1364). The phone is a shared cost, not a vehicle part: [UserEconomy.phoneCostPerMile] owns it.
 */
enum class CostPart {
    TIRES, OIL, BRAKES, FLUIDS, CHAIN, BATTERY, BELT, MISC, DEPRECIATION, INSURANCE, REGISTRATION;

    companion object {
        /** The wear parts, in the order [VehicleEconomyInputs.wearPerMile] adds them. */
        val wear: List<CostPart> = listOf(TIRES, OIL, BRAKES, FLUIDS, CHAIN, BATTERY, BELT, MISC)
    }
}

/** The evaluator's common denominator: energy plus the per-part rates of [disclosure], summed per kind. */
data class VehicleEconomyInputs(
    val energyPerMile: Double,
    val travel: TravelProfile,
    val disclosure: VehicleEconomyDisclosure,
) {
    val wearPerMile: Double = CostPart.wear.sumOf { disclosure.perMile(it) }
    val depreciationPerMile: Double = disclosure.perMile(CostPart.DEPRECIATION)
    /** Insurance and registration spread over the vehicle's annual miles, as one allocation. */
    val fixedPerMile: Double = disclosure.fixed.let {
        ((it.insuranceDeltaPerMonth ?: 0.0) * 12.0 + (it.registrationDeltaPerYear ?: 0.0)) / disclosure.annualMiles
    }

    companion object {
        fun from(profile: VehicleProfile, shared: SharedEconomy): VehicleEconomyInputs =
            from(profile, shared.gasPricePerGallon, shared.electricityPricePerKwh)

        fun from(profile: VehicleProfile, gasPricePerGallon: Double, electricityPricePerKwh: Double): VehicleEconomyInputs {
            val preset = VehiclePresets.forProfile(profile)
            val active = EconomyFieldGroups.fieldsFor(profile)
            val w = profile.wear
            val d = preset.wear
            val wear = WearProfile(
                tireSetCost = if (EconomyField.TIRE_COST in active) w.tireSetCost ?: d.tireSetCost ?: 0.0 else 0.0,
                tireLifetimeMi = if (EconomyField.TIRE_LIFETIME in active) w.tireLifetimeMi ?: d.tireLifetimeMi ?: 1.0 else 1.0,
                oilCost = if (EconomyField.OIL_COST in active) w.oilCost ?: d.oilCost ?: 0.0 else 0.0,
                oilIntervalMi = if (EconomyField.OIL_INTERVAL in active) w.oilIntervalMi ?: d.oilIntervalMi ?: 1.0 else 1.0,
                brakesCost = if (EconomyField.BRAKES_COST in active) w.brakesCost ?: d.brakesCost ?: 0.0 else 0.0,
                brakesIntervalMi = if (EconomyField.BRAKES_INTERVAL in active) w.brakesIntervalMi ?: d.brakesIntervalMi ?: 1.0 else 1.0,
                fluidsCost = if (EconomyField.FLUIDS_COST in active) w.fluidsCost ?: d.fluidsCost ?: 0.0 else 0.0,
                fluidsIntervalMi = if (EconomyField.FLUIDS_INTERVAL in active) w.fluidsIntervalMi ?: d.fluidsIntervalMi ?: 1.0 else 1.0,
                chainCost = if (EconomyField.CHAIN_COST in active) w.chainCost ?: d.chainCost ?: 0.0 else 0.0,
                chainLifeMi = if (EconomyField.CHAIN_LIFETIME in active) w.chainLifeMi ?: d.chainLifeMi ?: 1.0 else 1.0,
                batteryCost = if (EconomyField.BATTERY_COST in active) w.batteryCost ?: d.batteryCost ?: 0.0 else 0.0,
                batteryLifeMi = if (EconomyField.BATTERY_LIFETIME in active) w.batteryLifeMi ?: d.batteryLifeMi ?: 1.0 else 1.0,
                beltCost = if (EconomyField.BELT_COST in active) w.beltCost ?: d.beltCost ?: 0.0 else 0.0,
                beltLifeMi = if (EconomyField.BELT_LIFETIME in active) w.beltLifeMi ?: d.beltLifeMi ?: 1.0 else 1.0,
                miscYearly = if (EconomyField.MISC_YEARLY in active) w.miscYearly ?: d.miscYearly ?: 0.0 else 0.0,
                miscYearlyMi = if (EconomyField.MISC_YEARLY_MI in active) w.miscYearlyMi ?: d.miscYearlyMi ?: 1.0 else 1.0,
            )
            val f = profile.fixed
            val fixed = FixedCosts(
                f.includeDepreciation ?: preset.fixed.includeDepreciation ?: true,
                f.purchasePrice ?: preset.fixed.purchasePrice ?: 0.0,
                f.totalLifetimeMi ?: preset.fixed.totalLifetimeMi ?: 1.0,
                f.insuranceDeltaPerMonth ?: 0.0, f.registrationDeltaPerYear ?: 0.0,
                f.expectedAnnualMiles ?: preset.fixed.expectedAnnualMiles ?: UserEconomy.DEFAULT_ANNUAL_MI,
            )
            val energy = when (profile) {
                is GasCar, is HybridCar, is Motorcycle -> gasPricePerGallon /
                    (profile.gasMpg?.takeIf { it > 0 } ?: preset.mpg).coerceAtLeast(1.0)
                is ElectricCar -> (profile.kwhPer100Mi ?: VehiclePresets.EV_KWH_PER_100_MI) / 100.0 * electricityPricePerKwh
                is ScooterMoped -> if (profile.powertrain == Powertrain.GAS) gasPricePerGallon /
                    (profile.mpg?.takeIf { it > 0 } ?: preset.mpg).coerceAtLeast(1.0)
                    else (profile.kwhPer100Mi ?: VehiclePresets.SCOOTER_KWH_PER_100_MI) / 100.0 * electricityPricePerKwh
                is EBike -> (profile.whPerMile ?: VehiclePresets.EBIKE_WH_PER_MILE) / 1000.0 * electricityPricePerKwh
                is Bicycle -> 0.0
            }
            return VehicleEconomyInputs(energy, preset.travel, VehicleEconomyDisclosure(profile, wear, fixed))
        }
    }
}

/**
 * The resolved human units (a value for every field; a part the vehicle does not have costs 0) behind the
 * aggregate rates, so the editor rows show the same inputs the evaluator sums.
 */
data class VehicleEconomyDisclosure(val profile: VehicleProfile, val wear: WearProfile, val fixed: FixedCosts) {
    /** The miles a year's fixed costs spread over. */
    val annualMiles: Double get() = (fixed.expectedAnnualMiles ?: UserEconomy.DEFAULT_ANNUAL_MI).coerceAtLeast(1.0)

    /** One part's cost per mile. */
    fun perMile(part: CostPart): Double = when (part) {
        CostPart.TIRES -> rate(wear.tireSetCost, wear.tireLifetimeMi)
        CostPart.OIL -> rate(wear.oilCost, wear.oilIntervalMi)
        CostPart.BRAKES -> rate(wear.brakesCost, wear.brakesIntervalMi)
        CostPart.FLUIDS -> rate(wear.fluidsCost, wear.fluidsIntervalMi)
        CostPart.CHAIN -> rate(wear.chainCost, wear.chainLifeMi)
        CostPart.BATTERY -> rate(wear.batteryCost, wear.batteryLifeMi)
        CostPart.BELT -> rate(wear.beltCost, wear.beltLifeMi)
        CostPart.MISC -> rate(wear.miscYearly, wear.miscYearlyMi)
        CostPart.DEPRECIATION ->
            if (fixed.includeDepreciation == true) rate(fixed.purchasePrice, fixed.totalLifetimeMi) else 0.0
        CostPart.INSURANCE -> (fixed.insuranceDeltaPerMonth ?: 0.0) * 12.0 / annualMiles
        CostPart.REGISTRATION -> (fixed.registrationDeltaPerYear ?: 0.0) / annualMiles
    }

    private fun rate(cost: Double?, life: Double?) = (cost ?: 0.0) / (life ?: 1.0).coerceAtLeast(1.0)
}
