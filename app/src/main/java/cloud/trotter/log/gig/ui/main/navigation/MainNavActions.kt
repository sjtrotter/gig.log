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
 * A screen's exit ([back], [backToRecap]) names the back-stack entry it came from (#1494). A save can finish
 * after a deep link pushed over its screen, or during a predictive-back gesture; the exit then runs only while
 * that entry is the current one and RESUMED, and is otherwise dropped. The write it followed stays written.
 */
class MainNavActions(private val nav: NavController) {
    /** The bottom bar. */
    fun selectTab(tab: TopLevel) = nav.selectTab(tab)

    /** Home's `Recap →` and review row: Analytics, fresh. */
    fun openRecap() = nav.openTabFresh(TopLevel.ANALYTICS)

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
        if (isSettledOn(origin)) nav.popBackStack(Screen.Analytics.route, inclusive = false)
    }

    /** A static route pushed over the current screen (the Settings menu, Garage, Costs). */
    fun open(route: String) = nav.push(route)

    fun openVehicle(vehicleId: String) = nav.navigate(Screen.VehicleEdit.route(vehicleId))

    /** Back from the screen whose entry id is [origin]. */
    fun back(origin: String) {
        if (isSettledOn(origin)) nav.popBackStack()
    }

    private fun isSettledOn(origin: String): Boolean {
        val current = nav.currentBackStackEntry
        if (current?.id == origin && current.lifecycle.currentState == Lifecycle.State.RESUMED) return true
        Timber.tag("Navigation").w("Dropped an exit from a screen that is not the settled top (#1494)")
        return false
    }
}
