package cloud.trotter.log.gig.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cloud.trotter.log.gig.core.designsystem.R as DesignR
import cloud.trotter.log.gig.feature.settings.R

/**
 * Free-tier CSV data export (#319). One folder pick → five CSVs (deliveries, sessions, summary, expenses, fuel)
 * written into it. All-time export (v1); a date-range picker is a follow-up. Driver-owned data out,
 * no network, no storage permission (Storage Access Framework grants the chosen folder only).
 */
@Composable
fun DataExportScreen(
    onBack: () -> Unit,
    viewModel: DataExportViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val logState by viewModel.logState.collectAsStateWithLifecycle()

    val pickFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) viewModel.export(uri)
    }

    val pickLogFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) viewModel.exportLog(uri)
    }

    DataExportContent(
        state = state,
        logState = logState,
        onExportCsv = { viewModel.reset(); pickFolder.launch(null) },
        onExportLog = { viewModel.resetLog(); pickLogFolder.launch(null) },
        onConfirmReplace = viewModel::confirmReplace,
        onCancelReplace = viewModel::cancelReplace,
        onConfirmLogReplace = viewModel::confirmLogReplace,
        onCancelLogReplace = viewModel::cancelLogReplace,
        onBack = onBack,
    )
}

/**
 * The export screen, stateless: each export's button, then its progress, result or failure (#1448). A failure names
 * the step in plain words and offers Retry, which opens the folder picker again; the exception stays in the log.
 * A folder that already holds an export's files asks once before they are replaced (#1449).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DataExportContent(
    state: DataExportViewModel.ExportState,
    logState: DataExportViewModel.LogExportState,
    onExportCsv: () -> Unit,
    onExportLog: () -> Unit,
    onConfirmReplace: () -> Unit,
    onCancelReplace: () -> Unit,
    onConfirmLogReplace: () -> Unit,
    onCancelLogReplace: () -> Unit,
    onBack: () -> Unit,
) {
    if (state is DataExportViewModel.ExportState.ConfirmReplace) {
        ReplaceFilesDialog(state.names, onConfirm = onConfirmReplace, onDismiss = onCancelReplace)
    } else if (logState is DataExportViewModel.LogExportState.ConfirmReplace) {
        ReplaceFilesDialog(logState.names, onConfirm = onConfirmLogReplace, onDismiss = onCancelLogReplace)
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.data_export_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_content_desc_back),
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.data_export_csv_heading),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.data_export_csv_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))

            Button(
                onClick = onExportCsv,
                enabled = state !is DataExportViewModel.ExportState.InProgress,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.FileDownload, contentDescription = null)
                Spacer(Modifier.height(0.dp))
                Text(stringResource(R.string.data_export_csv_button))
            }

            Spacer(Modifier.height(16.dp))

            when (state) {
                is DataExportViewModel.ExportState.InProgress -> {
                    CircularProgressIndicator()
                }
                is DataExportViewModel.ExportState.Success -> {
                    Text(
                        stringResource(R.string.data_export_csv_success_format, state.filesWritten),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is DataExportViewModel.ExportState.Error -> ExportFailed(
                    message = when (state.failure) {
                        ExportFailure.READ -> R.string.data_export_csv_failed_read
                        ExportFailure.WRITE -> R.string.data_export_csv_failed_write
                    },
                    onRetry = onExportCsv,
                )
                is DataExportViewModel.ExportState.ConfirmReplace, DataExportViewModel.ExportState.Idle -> Unit
            }

            Spacer(Modifier.height(32.dp))

            // --- Bug-report (shareable log) export (#551) ---
            Text(
                stringResource(R.string.data_export_log_heading),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.data_export_log_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))

            Button(
                onClick = onExportLog,
                enabled = logState !is DataExportViewModel.LogExportState.InProgress,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.FileDownload, contentDescription = null)
                Text(stringResource(R.string.data_export_log_button))
            }

            Spacer(Modifier.height(16.dp))

            when (logState) {
                is DataExportViewModel.LogExportState.InProgress -> {
                    CircularProgressIndicator()
                }
                is DataExportViewModel.LogExportState.Success -> {
                    Text(
                        stringResource(R.string.data_export_log_success_format, logState.scrubbedLines),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is DataExportViewModel.LogExportState.Error -> ExportFailed(
                    message = when (logState.failure) {
                        ExportFailure.READ -> R.string.data_export_log_failed_read
                        ExportFailure.WRITE -> R.string.data_export_log_failed_write
                    },
                    onRetry = onExportLog,
                )
                is DataExportViewModel.LogExportState.ConfirmReplace, DataExportViewModel.LogExportState.Idle -> Unit
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

/** The export's own file names already in the chosen folder; Replace writes over them, Cancel leaves them. */
@Composable
private fun ReplaceFilesDialog(names: List<String>, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.data_export_replace_title)) },
        text = { Text(stringResource(R.string.data_export_replace_names, names.joinToString(", "))) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.data_export_replace_cancel)) } },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.data_export_replace)) } },
    )
}

/** One failure line in the error colour, then Retry. */
@Composable
private fun ExportFailed(@StringRes message: Int, onRetry: () -> Unit) {
    Text(
        stringResource(message),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
    TextButton(onClick = onRetry) { Text(stringResource(DesignR.string.app_retry)) }
}
