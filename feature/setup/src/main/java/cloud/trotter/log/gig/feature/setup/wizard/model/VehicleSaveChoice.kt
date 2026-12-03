package cloud.trotter.log.gig.feature.setup.wizard.model

/**
 * Which vehicle setup's save writes (#1474). With a vehicle already active, the dasher picks one before the save;
 * a first run with no active vehicle adds one without asking.
 */
sealed interface VehicleSaveChoice {
    /** Writes setup's vehicle profile onto [vehicleId], which stays the active vehicle. */
    data class Update(val vehicleId: String) : VehicleSaveChoice

    /** Adds a vehicle to the Garage with setup's profile and makes it the active vehicle. */
    data object AddNew : VehicleSaveChoice
}
