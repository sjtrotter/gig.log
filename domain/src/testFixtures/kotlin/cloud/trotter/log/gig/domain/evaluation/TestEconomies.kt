package cloud.trotter.log.gig.domain.evaluation

import cloud.trotter.log.gig.domain.model.vehicle.FixedCosts
import cloud.trotter.log.gig.domain.model.vehicle.GasCar
import cloud.trotter.log.gig.domain.model.vehicle.WearProfile

/**
 * Economies for tests, built from a vehicle profile the way production builds them (#1364): every cost comes from
 * the profile, so a test sets a part's human units on the vehicle rather than on the economy.
 */
object TestEconomies {
    /** A sedan whose parts cost nothing. It keeps the car's travel profile, so a platform's time model is the default. */
    val partFreeCar: GasCar = GasCar(
        wear = WearProfile(tireSetCost = 0.0, oilCost = 0.0, brakesCost = 0.0, fluidsCost = 0.0, miscYearly = 0.0),
        fixed = FixedCosts(includeDepreciation = false),
    )

    /** No cost per mile at all: scoring tests assert exact pay figures with it. */
    fun costFree(): UserEconomy = UserEconomy(vehicleProfile = partFreeCar, gasPricePerGallon = 0.0)

    /** Fuel is the only cost: [mpg] at [gasPricePerGallon]. */
    fun fuelOnly(mpg: Double, gasPricePerGallon: Double): UserEconomy =
        UserEconomy(vehicleProfile = partFreeCar.copy(mpg = mpg), gasPricePerGallon = gasPricePerGallon)
}
