package cloud.trotter.log.gig.domain.evaluation

import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.model.order.ParsedOrder
import cloud.trotter.log.gig.domain.model.vehicle.*
import cloud.trotter.log.gig.domain.state.Platform
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1364: every cost figure has one owner, the vehicle profile. The editor's per-part rows add up to the
 * evaluator's cost per mile, and deriving them from the profile changed no evaluation.
 */
class EconomyCostPartsTest {
    private val everyPart = WearProfile(
        tireSetCost = 900.0, tireLifetimeMi = 45_000.0, oilCost = 70.0, oilIntervalMi = 6_000.0,
        brakesCost = 450.0, brakesIntervalMi = 50_000.0, fluidsCost = 160.0, fluidsIntervalMi = 25_000.0,
        chainCost = 60.0, chainLifeMi = 3_000.0, batteryCost = 550.0, batteryLifeMi = 12_000.0,
        beltCost = 90.0, beltLifeMi = 9_000.0, miscYearly = 650.0, miscYearlyMi = 11_000.0,
    )
    private val everyFixed = FixedCosts(includeDepreciation = true, purchasePrice = 21_000.0, totalLifetimeMi = 150_000.0,
        insuranceDeltaPerMonth = 35.0, registrationDeltaPerYear = 120.0, expectedAnnualMiles = 14_000.0)

    /** Every vehicle type and car class at its estimates, then holding a value for every cost field. */
    private val profiles: List<VehicleProfile> = run {
        val defaults = VehicleType.entries.map { it.defaultProfile() } +
            GasCarClass.entries.flatMap { listOf(GasCar(it), HybridCar(it)) } + ScooterMoped(Powertrain.ELECTRIC)
        defaults + defaults.map { it.withCosts(everyPart, everyFixed) } + listOf(
            GasCar(mpg = 27.0, wear = WearProfile(tireSetCost = 0.0, oilCost = 70.0),
                fixed = FixedCosts(false, insuranceDeltaPerMonth = 25.0, registrationDeltaPerYear = 100.0, expectedAnnualMiles = 12_000.0)),
            GasCar(mpg = 0.0, fixed = FixedCosts(expectedAnnualMiles = 0.0, insuranceDeltaPerMonth = 10.0)),
            ElectricCar(kwhPer100Mi = 27.0), EBike(whPerMile = 15.0), ScooterMoped(mpg = 110.0, kwhPer100Mi = 8.0),
        )
    }
    private val shareds = listOf(
        SharedEconomy(),
        SharedEconomy(gasPricePerGallon = 4.89, electricityPricePerKwh = .31, phonePlanTotal = 120.0, phonePlanLines = 3,
            phoneBusinessPercent = 55.0, expectedAnnualMiles = 99_000.0),
        SharedEconomy(phonePlanTotal = 0.0),
    )

    /** The part's cost-entry field: when a vehicle has no such field, the editor shows no row for it. */
    private val rowField = mapOf(
        CostPart.TIRES to EconomyField.TIRE_COST, CostPart.OIL to EconomyField.OIL_COST,
        CostPart.BRAKES to EconomyField.BRAKES_COST, CostPart.FLUIDS to EconomyField.FLUIDS_COST,
        CostPart.CHAIN to EconomyField.CHAIN_COST, CostPart.BATTERY to EconomyField.BATTERY_COST,
        CostPart.BELT to EconomyField.BELT_COST, CostPart.MISC to EconomyField.MISC_YEARLY,
        CostPart.DEPRECIATION to EconomyField.INCLUDE_DEPRECIATION, CostPart.INSURANCE to EconomyField.INSURANCE_DELTA,
        CostPart.REGISTRATION to EconomyField.REGISTRATION_DELTA,
    )

    private fun offer(pay: Double, miles: Double) = ParsedOffer(
        offerHash = "parts", payAmount = pay, distanceMiles = miles, itemCount = 1,
        orders = listOf(ParsedOrder(0, OrderType.PICKUP, "Store", 1, false, emptySet())),
    )

    @Test fun `the editor rows add up to the evaluator's cost per mile for every vehicle type`() {
        assertEquals(CostPart.entries.toSet(), rowField.keys)
        for (profile in profiles) for (shared in shareds) {
            val economy = UserEconomy.from(profile, shared)
            val fields = EconomyFieldGroups.fieldsFor(profile)
            val shown = CostPart.entries.filter { rowField.getValue(it) in fields }
            CostPart.entries.filter { it !in shown }.forEach {
                assertEquals("$profile hides $it, so it costs nothing", 0.0, economy.costPerMile(it), 0.0)
            }
            val rows = economy.fuelCostPerMile + shown.sumOf { economy.costPerMile(it) } + economy.phoneCostPerMile
            assertEquals(profile.toString(), economy.operatingCostPerMile, rows, 1e-12 * maxOf(1.0, rows))
            val result = OfferEvaluator().evaluate(offer(pay = 12.0, miles = 6.5), EvaluationConfig(userEconomy = economy))
            assertEquals(profile.toString(), 6.5 * rows, result.totalOperatingCost, 1e-9)
        }
    }

    @Test fun `deriving the parts from the profile changes no evaluation`() {
        val evaluator = OfferEvaluator()
        for (profile in profiles) for (shared in shareds) {
            val economy = UserEconomy.from(profile, shared)
            val before = BeforeSplit.costs(profile, shared)
            assertEquals(profile.toString(), before.fuel, economy.fuelCostPerMile, 0.0)
            assertEquals(profile.toString(), before.nonFuel, economy.nonFuelCostPerMile, 0.0)
            assertEquals(profile.toString(), before.operating, economy.operatingCostPerMile, 0.0)
            for ((pay, miles) in listOf(7.0 to 3.0, 15.5 to 11.2, 4.25 to 0.4)) {
                val config = EvaluationConfig(userEconomy = economy).forPlatform(Platform.DoorDash)
                val result = evaluator.evaluate(offer(pay, miles), config)
                assertEquals(miles * before.fuel, result.fuelCostEstimate, 0.0)
                assertEquals(miles * before.nonFuel, result.nonFuelCostEstimate, 0.0)
                assertEquals(pay - miles * before.operating, result.netPayAmount, 0.0)
                assertEquals(before.operating, result.operatingCostPerMile, 0.0)
            }
        }
    }

    @Test fun `the default economy is the default sedan at default prices`() {
        // The repository's no-vehicle fallback and a bare UserEconomy() (phone plan unset) are the same sedan.
        val sedan = BeforeSplit.costs(GasCar(), SharedEconomy())
        assertEquals(sedan.operating, UserEconomy.from(GasCar(), SharedEconomy()).operatingCostPerMile, 0.0)
        val noPhone = BeforeSplit.costs(GasCar(), SharedEconomy(phonePlanTotal = 0.0, phoneBusinessPercent = 0.0))
        assertEquals(noPhone.operating, UserEconomy().operatingCostPerMile, 0.0)
        assertEquals(VehicleClass.SEDAN, UserEconomy().vehicleClass)
    }

    /**
     * The cost math as master computed it before #1364 PR 2 (VehicleEconomyInputs.from and the flat UserEconomy
     * fields it was copied into), kept verbatim as the oracle the derived parts must match bit for bit.
     */
    private object BeforeSplit {
        data class Costs(val fuel: Double, val nonFuel: Double, val operating: Double)

        fun costs(profile: VehicleProfile, shared: SharedEconomy): Costs {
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
            fun rate(cost: Double?, life: Double?) = (cost ?: 0.0) / (life ?: 1.0).coerceAtLeast(1.0)
            val energy = when (profile) {
                is GasCar, is HybridCar, is Motorcycle -> shared.gasPricePerGallon /
                    (profile.gasMpg?.takeIf { it > 0 } ?: preset.mpg).coerceAtLeast(1.0)
                is ElectricCar -> (profile.kwhPer100Mi ?: VehiclePresets.EV_KWH_PER_100_MI) / 100.0 * shared.electricityPricePerKwh
                is ScooterMoped -> if (profile.powertrain == Powertrain.GAS) shared.gasPricePerGallon /
                    (profile.mpg?.takeIf { it > 0 } ?: preset.mpg).coerceAtLeast(1.0)
                    else (profile.kwhPer100Mi ?: VehiclePresets.SCOOTER_KWH_PER_100_MI) / 100.0 * shared.electricityPricePerKwh
                is EBike -> (profile.whPerMile ?: VehiclePresets.EBIKE_WH_PER_MILE) / 1000.0 * shared.electricityPricePerKwh
                is Bicycle -> 0.0
            }
            val maintenance = rate(wear.tireSetCost, wear.tireLifetimeMi) + rate(wear.oilCost, wear.oilIntervalMi) +
                rate(wear.brakesCost, wear.brakesIntervalMi) + rate(wear.fluidsCost, wear.fluidsIntervalMi) +
                rate(wear.chainCost, wear.chainLifeMi) + rate(wear.batteryCost, wear.batteryLifeMi) +
                rate(wear.beltCost, wear.beltLifeMi) + rate(wear.miscYearly, wear.miscYearlyMi)
            val depreciation = if (fixed.includeDepreciation == true) rate(fixed.purchasePrice, fixed.totalLifetimeMi) else 0.0
            val allocated = ((fixed.insuranceDeltaPerMonth ?: 0.0) * 12.0 + (fixed.registrationDeltaPerYear ?: 0.0)) /
                fixed.expectedAnnualMiles!!.coerceAtLeast(1.0)
            // UserEconomy: expectedAnnualMiles = fixed.expectedAnnualMiles ?: shared.expectedAnnualMiles, then the phone;
            // the resolved fixed costs always hold the miles, so the shared value was never read.
            val annualMiles = fixed.expectedAnnualMiles
            val yourLineShare = shared.phonePlanTotal / shared.phonePlanLines.coerceAtLeast(1)
            val dashingMonthly = yourLineShare * (shared.phoneBusinessPercent / 100.0)
            val phone = (dashingMonthly * 12.0) / annualMiles.coerceAtLeast(1.0)
            val nonFuel = maintenance + depreciation + allocated + phone
            return Costs(energy, nonFuel, energy + nonFuel)
        }
    }
}
