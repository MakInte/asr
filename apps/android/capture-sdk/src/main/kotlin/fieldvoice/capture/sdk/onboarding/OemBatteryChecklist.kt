package fieldvoice.capture.sdk.onboarding

/** Phone makers the pilot supports with their own checklist (US pilot: Pixel and Samsung). */
enum class Oem {
    PIXEL,
    SAMSUNG,
    OTHER,
    ;

    companion object {
        /** From `Build.MANUFACTURER` / `Build.BRAND`. */
        fun of(manufacturer: String, brand: String = ""): Oem {
            val m = manufacturer.lowercase()
            val b = brand.lowercase()
            return when {
                m == "samsung" || b == "samsung" -> SAMSUNG
                m == "google" || b == "google" -> PIXEL
                else -> OTHER
            }
        }
    }
}

/** A settings screen to open, tried in order until one resolves on the phone. */
sealed interface SettingsTarget {
    /** A `Settings`/`Intent` action; [withPackage] adds `package:<our package>` as the data URI. */
    data class Action(val action: String, val withPackage: Boolean = false) : SettingsTarget

    /** An OEM activity with no public action. Names are not documented and change between OS versions. */
    data class Component(val packageName: String, val className: String) : SettingsTarget

    data class Web(val url: String) : SettingsTarget
}

/** How an item is known to be done. */
enum class BatteryCheck {
    /** `PowerManager.isIgnoringBatteryOptimizations` and not `ActivityManager.isBackgroundRestricted`. */
    UNRESTRICTED,

    /** `PackageManager.isAutoRevokeWhitelisted` (30+): permissions aren't removed when the app is unused. */
    PERMISSIONS_KEPT,

    /** Not readable by the app: the worker ticks it off. */
    MANUAL,
}

/** One checklist line. The UI maps [id] to its copy. */
data class BatteryItem(val id: String, val check: BatteryCheck, val targets: List<SettingsTarget>)

/** What the phone reports about the app's power state. */
data class BatteryFacts(
    val ignoringBatteryOptimizations: Boolean,
    val backgroundRestricted: Boolean,
    /** Null below 30, where unused apps don't lose permissions. */
    val permissionsKept: Boolean?,
)

/**
 * OEM battery-exemption checklist (08 §8.2 step 6, 03 §4.3). The common items go first: battery use
 * "Unrestricted" through `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` (never the restricted
 * `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, which only an `enterprise` flavor may declare after the Play
 * review), and keeping permissions when the app is unused. Samsung adds "Never sleeping apps", which
 * the app can't read, so the worker confirms it. Other makers get a link to their dontkillmyapp.com page.
 *
 * The kill-and-resume self-test of 08 §8.2 needs the "Tap to resume" alert (T2.9) and isn't here yet.
 */
object OemBatteryChecklist {
    const val ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS = "android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS"
    const val ACTION_APPLICATION_DETAILS_SETTINGS = "android.settings.APPLICATION_DETAILS_SETTINGS"
    const val ACTION_AUTO_REVOKE_PERMISSIONS = "android.intent.action.AUTO_REVOKE_PERMISSIONS"

    const val ITEM_UNRESTRICTED = "battery_unrestricted"
    const val ITEM_KEEP_PERMISSIONS = "keep_permissions"
    const val ITEM_SAMSUNG_NEVER_SLEEPING = "samsung_never_sleeping"
    const val ITEM_OEM_GUIDE = "oem_guide"

    /**
     * Samsung's battery screen (Settings › Battery › Background usage limits). Two class names seen on
     * One UI 3–6 [unverified on One UI 7+; the app falls back to App info if neither resolves].
     */
    val SAMSUNG_BATTERY_ACTIVITIES = listOf(
        SettingsTarget.Component("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
        SettingsTarget.Component("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
    )

    private val appDetails = SettingsTarget.Action(ACTION_APPLICATION_DETAILS_SETTINGS, withPackage = true)

    fun forDevice(oem: Oem, sdkInt: Int, manufacturer: String = ""): List<BatteryItem> = buildList {
        add(BatteryItem(ITEM_UNRESTRICTED, BatteryCheck.UNRESTRICTED, listOf(SettingsTarget.Action(ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetails)))
        if (sdkInt >= 30) {
            add(BatteryItem(ITEM_KEEP_PERMISSIONS, BatteryCheck.PERMISSIONS_KEPT, listOf(SettingsTarget.Action(ACTION_AUTO_REVOKE_PERMISSIONS, withPackage = true), appDetails)))
        }
        when (oem) {
            // Pixel (AOSP) doesn't kill foreground services beyond the platform rules (03 §4.3).
            Oem.PIXEL -> Unit
            Oem.SAMSUNG -> add(BatteryItem(ITEM_SAMSUNG_NEVER_SLEEPING, BatteryCheck.MANUAL, SAMSUNG_BATTERY_ACTIVITIES + appDetails))
            Oem.OTHER -> {
                val slug = manufacturer.lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '-' }
                val url = if (slug.isEmpty()) "https://dontkillmyapp.com/" else "https://dontkillmyapp.com/$slug"
                add(BatteryItem(ITEM_OEM_GUIDE, BatteryCheck.MANUAL, listOf(SettingsTarget.Web(url))))
            }
        }
    }

    fun isItemDone(item: BatteryItem, facts: BatteryFacts): Boolean? = when (item.check) {
        BatteryCheck.UNRESTRICTED -> facts.ignoringBatteryOptimizations && !facts.backgroundRestricted
        BatteryCheck.PERMISSIONS_KEPT -> facts.permissionsKept ?: true
        BatteryCheck.MANUAL -> null
    }

    /**
     * The battery step is done when every readable item is done and, if there are items the app can't
     * read, the worker confirmed them. A background restriction always reopens it.
     */
    fun isDone(items: List<BatteryItem>, facts: BatteryFacts, confirmed: Boolean): Boolean {
        if (facts.backgroundRestricted) return false
        val readable = items.mapNotNull { isItemDone(it, facts) }
        val hasManual = items.any { it.check == BatteryCheck.MANUAL }
        return readable.all { it } && (!hasManual || confirmed)
    }
}
