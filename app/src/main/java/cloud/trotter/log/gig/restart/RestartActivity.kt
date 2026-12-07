package cloud.trotter.log.gig.restart

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.os.Bundle
import cloud.trotter.log.gig.ui.main.MainActivity

/**
 * #917: runs in its own private process (`:restart`, non-exported, no window of its own), where the application skips
 * its runtime start. It ends gig.log's main process, opens the app in a fresh task (a new main process, whose crash
 * recovery restores the shift), then ends its own process. App storage is untouched.
 */
class RestartActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val processes = getSystemService(ActivityManager::class.java)?.runningAppProcesses.orEmpty()
        RestartSequence.run(
            mainPids = processes.filter { it.processName == packageName }.map { it.pid },
            kill = { android.os.Process.killProcess(it) },
            launchMain = {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                )
            },
            exit = {
                finish()
                Runtime.getRuntime().exit(0)
            },
        )
    }

    companion object {
        /** The manifest's `android:process` for this activity. */
        private const val PROCESS_SUFFIX = ":restart"

        /** True in the restart process, where the application must not start its runtime. */
        fun isRestartProcess(processName: String?): Boolean = processName?.endsWith(PROCESS_SUFFIX) == true
    }
}

/**
 * The restart's order (#917): end the main process first, so the fresh one cannot start beside a live one sharing its
 * storage; then open the main task; then end this process. Nothing is deleted.
 */
internal object RestartSequence {
    fun run(mainPids: List<Int>, kill: (Int) -> Unit, launchMain: () -> Unit, exit: () -> Unit) {
        mainPids.forEach(kill)
        launchMain()
        exit()
    }
}
