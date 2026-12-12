package ua.pp.chds.acast

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Opened by the Cast media notification; brings the browser back as the user left it.
 *
 * The Cast SDK opens its target with TaskStackBuilder, which clears the target's task first. Pointed at
 * [MainActivity], that would destroy the open page. This activity lives in a task of its own (empty
 * taskAffinity), so only that one is cleared.
 */
class ReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_RETURN, true),
        )
        finish()
    }
}
