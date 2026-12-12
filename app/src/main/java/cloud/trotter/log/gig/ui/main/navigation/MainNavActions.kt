package cloud.trotter.log.gig.ui.main.navigation

import androidx.lifecycle.Lifecycle
import androidx.navigation.NavController
import cloud.trotter.log.gig.domain.analytics.recap.RecapMeasure
import timber.log.Timber
import java.time.LocalDate
import java.time.YearMonth

/**
 * One method per navigation intent (#1447). The NavHost's screens call only these, so how each intent
 * moves the stack has one owner.
 *
 * A screen's exit names the back-stack entry it came from (#1494). A tap's [back] pops only while that entry is
 * the current one, in any lifecycle state, so Back works during the enter animation. A move that follows an
 * awaited write ([afterWrite], [backToRecap]) can arrive after a deep link pushed over its screen, or during a
 * predictive-back gesture, so it runs only while the entry is the current one and RESUMED. A move that fails its
 * check is dropped; the write it followed stays written.
 */
class MainNavActions(private val nav: NavController) {
    /** The bottom bar. */
    fun selectTab(tab: TopLevel) = nav.selectTab(tab)

    /** Home's week card: Recap, fresh. */
    fun openRecap() = nav.openTabFresh(TopLevel.ANALYTICS)

    /** Home's shift to check: the shift's page on Recap's stack, Recap opened fresh under it. */
    fun openRecapShift(sessionId: String, row: String?) =
        nav.openTabFresh(TopLevel.ANALYTICS, Screen.SessionDetail.route(sessionId, row))

    /** Home's plan row: the plan in Playbook, fresh. */
    fun openPlan() = nav.deliver(RouteTargets.WeeklyPlan)

    /** Playbook's plan card: the plan over Playbook. */
    fun openPlaybookPlan() = nav.push(Screen.WeeklyPlan.route)

    /** Plan's By weekday row: each weekday's hours over Plan. */
    fun openBestHoursByWeekday() = nav.push(Screen.BestHoursByWeekday.route)

    /** Plan's See all stores: every store over Plan. */
    fun openStores() = nav.push(Screen.Stores.route)

    fun openRatings() = nav.push(Screen.Ratings.route)
    fun openSettings() = nav.push(Screen.SettingsHome.route)
    fun openWizard() = nav.push(Screen.Wizard.route)

    /** #170: the privacy links on the screen reading card and Automation & consent: gig.log's Privacy page. */
    fun openPrivacy() = nav.push(Screen.PrivacySettings.route)
    /** A shift's page; [row] lands it on a timeline item (Recap's Shifts to check). */
    fun openSession(sessionId: String, row: String? = null) = nav.navigate(Screen.SessionDetail.route(sessionId, row))

    /** Recap's day with two or more shifts. */
    fun openDay(date: LocalDate) = nav.navigate(Screen.Day.route(date))

    /** Recap's Shifts row: every shift, opened at the Monday [weekStart]. */
    fun openShifts(weekStart: LocalDate) = nav.navigate(Screen.Shifts.route(weekStart))

    /** Recap's Spending row: the week's logged spending, the Monday [weekStart]'s week. */
    fun openSpending(weekStart: LocalDate) = nav.navigate(Screen.Spending.route(weekStart))

    /** Recap's date picker, Month: [month] on Recap's stack, opening on Recap's switch value. */
    fun openMonth(month: YearMonth, measure: RecapMeasure) = nav.navigate(Screen.Month.route(month, measure))

    /** Search all shifts by store (Recap, the Shifts list, a shift page's "Search all shifts for …"), with [query]. */
    fun openSearch(query: String? = null) = nav.navigate(Screen.Search.route(query))

    /** A Month row ([origin], its entry id): back to Recap under it. Nothing moves when Recap is not on the stack. */
    fun backToRecap(origin: String) {
        afterWrite(origin) { nav.popBackStack(Screen.Analytics.route, inclusive = false) }
    }

    /** A static route pushed over the current screen (the Settings menu, Garage, Costs). */
    fun open(route: String) = nav.push(route)

    fun openVehicle(vehicleId: String) = nav.navigate(Screen.VehicleEdit.route(vehicleId))

    /** A Back tap on the screen whose entry id is [origin]. */
    fun back(origin: String) {
        if (isOn(origin, Lifecycle.State.INITIALIZED)) nav.popBackStack()
    }

    /** Runs [move] for the screen whose entry id is [origin] once its awaited write is done. */
    fun afterWrite(origin: String, move: () -> Unit) {
        if (isOn(origin, Lifecycle.State.RESUMED)) move()
    }

    private fun isOn(origin: String, atLeast: Lifecycle.State): Boolean {
        val current = nav.currentBackStackEntry
        if (current?.id == origin && current.lifecycle.currentState.isAtLeast(atLeast)) return true
        Timber.tag("Navigation").w("Dropped a move from a screen that is not the settled top (#1494)")
        return false
    }
}
