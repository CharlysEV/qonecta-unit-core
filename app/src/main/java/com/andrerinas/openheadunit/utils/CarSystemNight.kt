package com.andrerinas.openheadunit.utils

import android.content.res.Configuration
import android.content.res.Resources

/**
 * The car's own day/night state, as its system UI shows it.
 *
 * On the Leapmotor head units the system UI switches to night by itself (headlights, garage,
 * tunnel), and that is the only signal the driver sees. It is read from the system resources
 * rather than an activity's, because AppCompatDelegate's app-theme override rewrites an
 * activity's uiMode and would hide the car's choice.
 */
object CarSystemNight {
    fun isNight(): Boolean = isNight(Resources.getSystem().configuration.uiMode)

    fun isNight(uiMode: Int): Boolean =
        (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
}
