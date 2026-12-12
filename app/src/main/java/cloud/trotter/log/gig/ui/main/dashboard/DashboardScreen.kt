package cloud.trotter.log.gig.ui.main.dashboard

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.component.CouldNotLoad
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.feature.dashboard.components.DashboardRow
import cloud.trotter.log.gig.feature.dashboard.components.DashboardRowTitle
import cloud.trotter.log.gig.feature.dashboard.components.DashingStatusRow
import cloud.trotter.log.gig.feature.dashboard.components.StatusCard
import cloud.trotter.log.gig.feature.dashboard.components.TodayCard
import cloud.trotter.log.gig.feature.dashboard.components.TodayHeader
import cloud.trotter.log.gig.ui.components.HowNumbersWorkFooter
import cloud.trotter.log.gig.ui.components.RebuildingRecords
import cloud.trotter.log.gig.ui.components.UpdatingRecordsLine
import cloud.trotter.log.gig.ui.main.setup.consent.FrontDoorHost
import cloud.trotter.log.gig.ui.main.setup.permissions.PermissionType
import cloud.trotter.log.gig.ui.main.setup.permissions.PermissionsBottomSheet
import cloud.trotter.log.gig.ui.main.setup.permissions.PermissionsViewModel
import kotlinx.coroutines.launch
import cloud.trotter.log.gig.feature.dashboard.R as DashboardR

/**
 * Home — **"Today"** since #977, decluttered to **four blocks** by #1024 section D.
 *
 * Top to bottom: the "Home" title bar with the Settings gear (#1447) · a recognition card per open
 * incident, at the top, in every state but loading (#1560) · header (date · live clock · status pill) ·
 * **Today** (kept, the four supporting figures, a hairline, then today's plan strip) ·
 * **This week** ([HomeWeekCard]: Earned and Recap's comparison, the weekly-plan pointer, a shift to
 * check — hairline rows of one card) · the Ratings row · the shared **"How these numbers work"**
 * footer, the screen's single disclosure affordance (#1024 rule 2). Analytics and Playbook are the
 * bottom bar's other two tabs (#1447), so Home no longer carries entry tiles for them.
 *
 * Read-side, except the #1533 end-shift sheet, which dispatches one journaled command through the
 * ViewModel. #1024 D added no read: the merge is subtraction and re-composition of surfaces that already shipped.
 *
 * The host stays in `:app` (nav start destination, the `Screen` route table, the `:app`-owned
 * permission/consent sheets); the presentational blocks live in `:feature:dashboard`. The week card's
 * figures and its shift to check are Recap's copy, owned in `:app`, so [HomeWeekCard] hands them to the
 * feature module's card as slots.
 */
@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel = hiltViewModel(),
    onOpenAnalytics: () -> Unit,
    onOpenShift: (sessionId: String, row: String?) -> Unit,
    onOpenPlan: () -> Unit,
    onOpenRatings: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenWizard: () -> Unit,
    onOpenPrivacy: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    // The week card opens Recap on this week, fresh (#1447); a shift to check opens its page on Recap's stack, over
    // the same week. The week is written BEFORE the navigation so Recap opens already on it rather than flickering
    // through its last one. Remembered so they are STABLE lambdas: the check row's slot keys on them.
    val openWeekRecap: () -> Unit = remember(scope, viewModel, onOpenAnalytics) {
        {
            scope.launch {
                viewModel.selectWeekRecapWindow()
                onOpenAnalytics()
            }
            Unit
        }
    }
    val openWeekShift: (String, String?) -> Unit = remember(scope, viewModel, onOpenShift) {
        { sessionId: String, row: String? ->
            scope.launch {
                viewModel.selectWeekRecapWindow()
                onOpenShift(sessionId, row)
            }
            Unit
        }
    }

    // The permission gate's ONE projection (#944, #1151 review TT4): the OS permissions AND the
    // event-receipt consent's Screen-events step, from PermissionsViewModel (the same nav-entry
    // instance the sheet uses). ON_RESUME re-polls the OS; the consent is reactive. Nothing is
    // decided until the consent is READ (`consentRead`) — then the gate opens whenever a step is
    // PENDING (outstanding and not put off, #1457), the Screen-events step always at its head.
    val permissionsViewModel: PermissionsViewModel = hiltViewModel()
    val permissions by permissionsViewModel.uiState.collectAsStateWithLifecycle()
    val hasPermissions: Boolean? = if (permissions.consentRead) permissions.allGranted else null
    val stepsPending = permissions.consentRead && permissions.pendingSteps.isNotEmpty()
    var showPermissionSheet by remember { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { permissionsViewModel.refresh() }
    LaunchedEffect(stepsPending) {
        if (stepsPending) showPermissionSheet = true
    }

    // ========================================================================
    // THE GATE: If a step is pending, force the Bottom Sheet to appear
    // ========================================================================
    if (showPermissionSheet) {
        PermissionsBottomSheet(
            onClosed = { showPermissionSheet = false },
            onOpenPrivacy = onOpenPrivacy,
            viewModel = permissionsViewModel,
        )
    }

    // The front door (#843 capability consent): once the permission chain — whose FIRST step is the
    // #1151 event-receipt consent (`ScreenEventsCard`) — is complete, the capability prompt may
    // show. Held back while the permission gate is up so no two sheets ever stack. #1457: a
    // deferred step keeps it held back too (it waits for every step to be granted) — intended.
    if (hasPermissions == true && !showPermissionSheet) {
        FrontDoorHost()
    }

    // #1533: the end-shift sheet's state; null = closed. It closes on its own when no live shift is left.
    var endShiftForm by remember { mutableStateOf<EndShiftForm?>(null) }
    val endShiftCandidates = uiState.endShiftCandidates
    LaunchedEffect(endShiftCandidates.isEmpty()) {
        if (endShiftCandidates.isEmpty()) endShiftForm = null
    }
    endShiftForm?.let { form ->
        EndShiftSheet(
            candidates = endShiftCandidates,
            form = form,
            onFormChange = { endShiftForm = it },
            onConfirm = { candidate, endAt ->
                viewModel.endShift(candidate, endAt)
                endShiftForm = null
            },
            onDismiss = { endShiftForm = null },
        )
    }

    DashboardBody(
        uiState = uiState,
        hasPermissions = hasPermissions,
        screenReadingOff = PermissionType.Accessibility in permissions.missing,
        onContinueGate = {
            permissionsViewModel.reopen()
            showPermissionSheet = true
        },
        onOpenWizard = onOpenWizard,
        onCompleteSetup = { viewModel.completeSetup() },
        onShowBubble = { viewModel.showWelcomeBubble() },
        onOpenRecap = openWeekRecap,
        onOpenPlan = onOpenPlan,
        onOpenRatings = onOpenRatings,
        onOpenSettings = onOpenSettings,
        onEndShift = { endShiftForm = EndShiftForm.opening(endShiftCandidates) },
        onOpenShift = openWeekShift,
        onRetryWeek = viewModel::retryWeek,
        onRetryToday = viewModel::retryToday,
    )
}

/**
 * Home's body: the gate, first-run and ready states (#1463 hoisted it out of [DashboardScreen] so a
 * screenshot test can render it without Hilt). Stateless: state down, intents up; the ViewModels,
 * the permission sheet and the front door stay in [DashboardScreen].
 *
 * The title bar (#1447) shows in every state, the loading one included, so Settings — and with it
 * Data & privacy's log export — is one tap away even while a permission step is open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DashboardBody(
    uiState: DashboardUiState,
    hasPermissions: Boolean?,
    screenReadingOff: Boolean,
    onContinueGate: () -> Unit,
    onOpenWizard: () -> Unit,
    onCompleteSetup: () -> Unit,
    onShowBubble: () -> Unit,
    onOpenRecap: () -> Unit,
    onOpenPlan: () -> Unit,
    onOpenRatings: () -> Unit,
    onOpenSettings: () -> Unit,
    onEndShift: () -> Unit = {},
    onOpenShift: (sessionId: String, row: String?) -> Unit = { _, _ -> },
    onRetryWeek: () -> Unit = {},
    onRetryToday: () -> Unit = {},
) {
    // #1533: offered whenever any shift is live, the permission gate included (design D5).
    val endShift = onEndShift.takeIf { uiState.endShiftCandidates.isNotEmpty() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.home_screen_title)) },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Filled.Settings,
                            contentDescription = stringResource(R.string.settings_home_title),
                        )
                    }
                },
            )
        },
    ) { padding ->
        // CASE 0: Loading, the permission check or the setup flag not read yet (#1524, #1448).
        if (hasPermissions == null || (hasPermissions && uiState.isFirstRun == null)) {
            HomePlaceholder(Modifier.padding(padding).padding(16.dp))
            return@Scaffold
        }
        val ready = hasPermissions == true && uiState.isFirstRun == false
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (ready) {
                UpdatingRecordsLine(
                    updating = uiState.todayRead == HomeRecordsRead.LOADED && uiState.todayRecords == RecordsStatus.UPDATING,
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp)
                    .fillMaxWidth()
            ) {
                // #1560: one card per open recognition incident, before the `when` so it shows in every
                // non-loading state — the permission gate included (a denied notification permission opens
                // the gate, and the card is then the only place the dasher hears about the incident).
                uiState.recognitionIncidents.forEach { incident ->
                    RecognitionIncidentCard(incident)
                    Spacer(modifier = Modifier.height(12.dp))
                }
                when {
                    // CASE 1: Permissions Missing (The Gate). #1457: the button forgets every
                    // deferral and reopens the sheet at its first pending step (the disclosure card,
                    // never Android settings directly).
                    hasPermissions == false -> {
                        PermissionGateCard(
                            screenReadingOff = screenReadingOff,
                            onContinue = onContinueGate,
                        )
                        if (endShift != null) {
                            TextButton(modifier = Modifier.fillMaxWidth(), onClick = endShift) {
                                Text(stringResource(DashboardR.string.dashboard_end_shift_action))
                            }
                        }
                    }

                    // CASE 2: Permissions Granted, first run (The Guide)
                    uiState.isFirstRun == true -> {
                        StatusCard(
                            title = stringResource(R.string.dashboard_screen_first_run_title),
                            subtitle = stringResource(R.string.dashboard_screen_first_run_subtitle),
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onOpenWizard
                        ) { Text(stringResource(R.string.dashboard_screen_personalize_strategy_button)) }
                        Spacer(modifier = Modifier.height(8.dp))
                        TextButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onCompleteSetup
                        ) { Text(stringResource(R.string.dashboard_screen_skip_for_now_button)) }
                    }

                    // CASE 3: Ready — the "Today" screen (brief §2, decluttered by #1024 D).
                    else -> {
                        TodayHeader(
                            today = uiState.today,
                            statusText = stringResource(uiState.statusText),
                            dashing = uiState.isDashing,
                            onEndShift = endShift,
                        )
                        Spacer(modifier = Modifier.height(16.dp))

                        if (uiState.isDashing) {
                            DashingStatusRow(onTap = onShowBubble)
                            Spacer(modifier = Modifier.height(12.dp))
                        }

                        // BLOCK 1 — today: what it kept, and what is still worth working (D1), or its loading,
                        // rebuilding or failed state (#1448).
                        TodayBlock(uiState, onRetryToday)
                        Spacer(modifier = Modifier.height(16.dp))

                        // BLOCK 2 — the week: Earned and its comparison, the plan pointer, a shift to check.
                        // The plan row renders only with a saved plan and the check row only when a shift
                        // needs one — both are decided by the data, not by a placeholder.
                        HomeWeekCard(
                            week = uiState.week,
                            plan = uiState.weeklyPlan,
                            onOpenRecap = onOpenRecap,
                            onOpenPlan = onOpenPlan,
                            onOpenShift = onOpenShift,
                            onRetry = onRetryWeek,
                        )
                        Spacer(modifier = Modifier.height(16.dp))

                        // BLOCK 3 — Ratings, the one destination below Home (#1447: Analytics and
                        // Playbook are tabs, Settings is the title bar's gear).
                        RatingsRow(onOpenRatings = onOpenRatings)
                        Spacer(modifier = Modifier.height(16.dp))

                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onShowBubble
                        ) { Text(stringResource(R.string.dashboard_screen_show_bubble_button)) }

                        // BLOCK 4 — the screen's one disclosure (#1024 rule 2).
                        Spacer(modifier = Modifier.height(20.dp))
                        // Home projects (the plan strip's best-stretch rate), so the footer carries the
                        // projection disclaimer #1024 D2 took off the card as a standalone line.
                        HowNumbersWorkFooter(includePlanProjection = true)
                        Spacer(modifier = Modifier.height(24.dp))
                    }
                }
            }
        }
    }
}

/**
 * The Today card or its state (#1448): placeholders before its reads answer, "Couldn't load" with Retry after a
 * failed read, the rebuilding note while the records rebuild. The week card below has its own states.
 */
@Composable
private fun TodayBlock(uiState: DashboardUiState, onRetry: () -> Unit) {
    when {
        uiState.todayRead == HomeRecordsRead.FAILED ->
            CouldNotLoad(what = stringResource(R.string.home_today_could_not_load_what), onRetry = onRetry)
        uiState.todayRead == HomeRecordsRead.LOADING -> TodayPlaceholder()
        uiState.todayRecords == RecordsStatus.REBUILDING -> RebuildingRecords()
        else -> TodayCard(
            economics = uiState.todayEconomics,
            today = uiState.today,
            heatmap = uiState.heatmap,
            sessionStartedAt = uiState.sessionStartedAt,
        )
    }
}

/** Ratings as one row of its own card (#1447): its title, then "Open". */
@Composable
private fun RatingsRow(onOpenRatings: () -> Unit) {
    AppCard(modifier = Modifier.fillMaxWidth()) {
        DashboardRow(
            actionLabel = stringResource(R.string.dashboard_ratings_action),
            onClick = onOpenRatings,
        ) {
            DashboardRowTitle(stringResource(R.string.ratings_screen_title))
        }
    }
}

/**
 * #1457 — Home while a permission step is open: screen reading off gets its own card and button;
 * anything else is "Setup isn't finished" with Continue setup.
 */
@Composable
private fun PermissionGateCard(screenReadingOff: Boolean, onContinue: () -> Unit) {
    StatusCard(
        title = stringResource(
            if (screenReadingOff) R.string.dashboard_screen_permissions_a11y_title
            else R.string.dashboard_screen_permissions_setup_title,
        ),
        subtitle = stringResource(
            if (screenReadingOff) R.string.dashboard_screen_permissions_a11y_subtitle
            else R.string.dashboard_screen_permissions_setup_subtitle,
        ),
        containerColor = MaterialTheme.colorScheme.errorContainer,
        textColor = MaterialTheme.colorScheme.onErrorContainer
    )
    Spacer(Modifier.height(16.dp))
    Button(
        modifier = Modifier.fillMaxWidth(),
        onClick = onContinue,
    ) {
        Text(
            stringResource(
                if (screenReadingOff) R.string.perm_action_accessibility
                else R.string.dashboard_screen_permissions_continue,
            ),
        )
    }
}
