package cloud.trotter.log.gig.feature.settings.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.feature.settings.R
import cloud.trotter.log.gig.domain.evaluation.MetricType
import cloud.trotter.log.gig.domain.evaluation.ScoringRule
import java.util.Locale
import cloud.trotter.log.gig.domain.format.Formats

@Composable
fun DraggableRuleRow(
    rule: ScoringRule,
    // FIX 1: Rename this parameter to be clear it's for the handle
    modifier: Modifier = Modifier,
    onUpdate: (ScoringRule) -> Unit
) {
    Card(
        modifier = Modifier // This is the CARD modifier (for layout)
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (rule.isEnabled) MaterialTheme.colorScheme.surfaceContainer
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier.padding(top = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // The drag logic applies ONLY to the handle: a 48 dp grip around the 24 dp icon.
            val reorder = stringResource(R.string.reorderable_rule_content_desc_reorder)
            Box(
                modifier = modifier
                    .semantics { contentDescription = reorder }
                    .minimumInteractiveComponentSize(),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.DragHandle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(24.dp)
                )
            }

            // Content (Sliders & Text) - Safe to touch/scroll now!
            Column(modifier = Modifier.weight(1f)) {
                when (rule) {
                    is ScoringRule.MetricRule -> MetricContent(rule, onUpdate)
                    is ScoringRule.MerchantRule -> Text(stringResource(R.string.reorderable_rule_merchant_coming_soon))
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Checkbox(
                checked = rule.isEnabled,
                onCheckedChange = { isChecked ->
                    val newRule = when (rule) {
                        is ScoringRule.MetricRule -> rule.copy(isEnabled = isChecked)
                        is ScoringRule.MerchantRule -> rule.copy(isEnabled = isChecked)
                    }
                    onUpdate(newRule)
                }
            )
        }
    }
}

@Composable
fun MetricContent(
    rule: ScoringRule.MetricRule,
    onUpdate: (ScoringRule) -> Unit
) {
    val type = rule.metricType
    val value = rule.targetValue

    // Header Row
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = type.label,
            style = MaterialTheme.typography.titleMedium,
            color = if (rule.isEnabled) MaterialTheme.colorScheme.onSurface else AppTheme.colors.neutral
        )

        // Value Display (e.g., "$15.00" or "10 mi")
        if (rule.isEnabled) {
            val formatted = when (type) {
                MetricType.PAYOUT, MetricType.ACTIVE_HOURLY -> Formats.money(value.toDouble())
                MetricType.DOLLAR_PER_MILE -> stringResource(
                    R.string.reorderable_rule_dollar_per_mile_format,
                    Formats.money(value.toDouble()),
                )
                MetricType.MAX_DISTANCE -> stringResource(
                    R.string.reorderable_rule_distance_format,
                    Formats.decimal(value.toDouble()),
                )
                MetricType.ITEM_COUNT -> stringResource(
                    R.string.reorderable_rule_item_count_format,
                    value.toInt(),
                )
            }
            Text(
                formatted,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
        }
    }

    // Slider Row
    if (rule.isEnabled) {
        val range = when (type) {
            MetricType.PAYOUT -> 2f..30f
            MetricType.DOLLAR_PER_MILE -> 0.5f..5f
            MetricType.ACTIVE_HOURLY -> 10f..50f
            MetricType.MAX_DISTANCE -> 1f..30f
            MetricType.ITEM_COUNT -> 1f..100f
        }

        Slider(
            value = value,
            onValueChange = { newValue ->
                onUpdate(rule.copy(targetValue = newValue))
            },
            valueRange = range,
        )
    }
}