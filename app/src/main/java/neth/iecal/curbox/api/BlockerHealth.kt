package neth.iecal.curbox.api

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import neth.iecal.curbox.services.AppBlockerService

/**
 * Whether the blocking accessibility service can actually do its work.
 *
 * API clients can hand Curbox a policy at any time, but nothing is blocked while the
 * accessibility service is switched off in the system settings or is not bound. Clients
 * read these two values from `STATUS` instead of assuming that an accepted policy is enforced.
 */
object BlockerHealth {

    /**
     * True when the system's colon separated list of enabled accessibility services names
     * [className] of [packageName]. Entries are `package/class`; the class may be written
     * relative to the package (`package/.services.Name`).
     */
    fun listNamesService(enabledServices: String?, packageName: String, className: String): Boolean {
        if (enabledServices.isNullOrBlank()) return false
        return enabledServices.split(':').any { entry ->
            val separator = entry.indexOf('/')
            if (separator <= 0) return@any false
            val entryPackage = entry.substring(0, separator).trim()
            val rawClass = entry.substring(separator + 1).trim()
            val entryClass = if (rawClass.startsWith(".")) entryPackage + rawClass else rawClass
            entryPackage == packageName && entryClass == className
        }
    }

    /** The user (or the system) has the service switched on in the accessibility settings. */
    fun isEnabledInSettings(context: Context): Boolean {
        val enabled = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        } catch (_: Exception) {
            null
        }
        return listNamesService(enabled, context.packageName, AppBlockerService::class.java.name)
    }

    /** The system currently has the service bound, so it receives window events. */
    fun isRunning(context: Context): Boolean {
        return try {
            val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return false
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any { info ->
                val service = info.resolveInfo?.serviceInfo ?: return@any false
                service.packageName == context.packageName && service.name == AppBlockerService::class.java.name
            }
        } catch (_: Exception) {
            false
        }
    }
}
