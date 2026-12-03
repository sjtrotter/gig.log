package cloud.trotter.log.gig.ui.main.setup.wizard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.domain.model.vehicle.Vehicle
import cloud.trotter.log.gig.feature.setup.R as SetupR
import cloud.trotter.log.gig.feature.setup.wizard.components.ChoiceRow
import cloud.trotter.log.gig.feature.setup.wizard.model.VehicleSaveChoice
import cloud.trotter.log.gig.ui.components.vehicle.displayName

/**
 * Asks, before a re-run of setup saves, which vehicle it writes (#1474): update [vehicle], which stays active, or add
 * a new vehicle, which becomes active. Nothing is picked at first, so Save waits for the dasher's choice.
 */
@Composable
internal fun VehicleSaveChoiceDialog(
    vehicle: Vehicle,
    onSave: (VehicleSaveChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    val name = vehicle.displayName()
    // 0 = update, 1 = add; -1 = nothing picked yet.
    var picked by rememberSaveable(vehicle.id) { mutableStateOf(-1) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wizard_vehicle_choice_title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ChoiceRow(
                    title = stringResource(R.string.wizard_vehicle_choice_update_title, name),
                    description = stringResource(R.string.wizard_vehicle_choice_update_desc, name),
                    isSelected = picked == 0,
                    onClick = { picked = 0 },
                )
                ChoiceRow(
                    title = stringResource(R.string.wizard_vehicle_choice_add_title),
                    description = stringResource(R.string.wizard_vehicle_choice_add_desc, name),
                    isSelected = picked == 1,
                    onClick = { picked = 1 },
                )
            }
        },
        confirmButton = {
            TextButton(enabled = picked >= 0, onClick = {
                onSave(if (picked == 0) VehicleSaveChoice.Update(vehicle.id) else VehicleSaveChoice.AddNew)
            }) { Text(stringResource(SetupR.string.wizard_bottom_bar_finish_and_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.garage_cancel)) }
        },
    )
}
