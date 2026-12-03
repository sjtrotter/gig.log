package cloud.trotter.log.gig.feature.setup.wizard.cards

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.feature.setup.wizard.components.ChoiceRow
import cloud.trotter.log.gig.feature.setup.wizard.components.WizardCardHeader
import cloud.trotter.log.gig.feature.setup.wizard.model.WizardStep

/** A step that asks one question with two answers, shown as a radio group (#1479). */
@Composable
fun SelectionCard(
    step: WizardStep,

    option1Title: String,
    option1Desc: String,

    option2Title: String,
    option2Desc: String,

    selectedIndex: Int, // 0 = Opt1, 1 = Opt2
    onOptionSelected: (Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        WizardCardHeader(step)

        Spacer(modifier = Modifier.height(32.dp))

        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ChoiceRow(
                title = option1Title,
                description = option1Desc,
                isSelected = selectedIndex == 0,
                onClick = { onOptionSelected(0) }
            )
            ChoiceRow(
                title = option2Title,
                description = option2Desc,
                isSelected = selectedIndex == 1,
                onClick = { onOptionSelected(1) }
            )
        }
    }
}
