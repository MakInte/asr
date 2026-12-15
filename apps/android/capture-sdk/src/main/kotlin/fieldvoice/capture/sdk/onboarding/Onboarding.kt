package fieldvoice.capture.sdk.onboarding

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationManager
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import fieldvoice.capture.sdk.R
import fieldvoice.capture.sdk.ShiftTileService

/** A checklist line with what the phone says about it (null: the worker has to check it). */
data class BatteryItemState(val item: BatteryItem, val done: Boolean?)

/**
 * Reads the platform state for [OnboardingPlan] and builds the intents onboarding opens (T2.8). Nothing
 * here starts capture: the app's Start shift still goes through `CaptureSdk.startShift` and its preflight.
 */
object Onboarding {
    /** Runtime permissions each step asks for, in 08 §8.2 order. Empty: the step opens settings instead. */
    fun permissions(step: OnboardingStep, sdkInt: Int = Build.VERSION.SDK_INT): List<String> = when (step) {
        OnboardingStep.NOTIFICATIONS -> if (sdkInt >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        OnboardingStep.MICROPHONE -> listOf(Manifest.permission.RECORD_AUDIO)
        // Both, so the system dialog offers "Precise" and "Approximate" (12+).
        OnboardingStep.LOCATION -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        OnboardingStep.ACTIVITY_RECOGNITION -> listOf(Manifest.permission.ACTIVITY_RECOGNITION)
        OnboardingStep.BLUETOOTH -> if (sdkInt >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
        OnboardingStep.CONSENT, OnboardingStep.BATTERY, OnboardingStep.LIVE_UPDATES, OnboardingStep.QS_TILE -> emptyList()
    }

    fun plan(
        ctx: Context,
        store: OnboardingStore,
        noticeVersion: String,
        notificationsRequired: Boolean = true,
        earbudMode: Boolean = false,
    ): OnboardingPlan {
        fun granted(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val sdk = Build.VERSION.SDK_INT
        val nm = ctx.getSystemService(NotificationManager::class.java)
        return OnboardingPlan(
            OnboardingInputs(
                sdkInt = sdk,
                noticeVersion = noticeVersion,
                acceptedNoticeVersion = store.current()?.version,
                notificationsGranted = sdk < 33 || granted(Manifest.permission.POST_NOTIFICATIONS),
                notificationsEnabled = NotificationManagerCompat.from(ctx).areNotificationsEnabled(),
                notificationsRequired = notificationsRequired,
                microphoneGranted = granted(Manifest.permission.RECORD_AUDIO),
                fineLocationGranted = granted(Manifest.permission.ACCESS_FINE_LOCATION),
                coarseLocationGranted = granted(Manifest.permission.ACCESS_COARSE_LOCATION),
                earbudMode = earbudMode,
                bluetoothGranted = sdk >= 31 && granted(Manifest.permission.BLUETOOTH_CONNECT),
                batteryDone = OemBatteryChecklist.isDone(checklist(), batteryFacts(ctx), store.batteryConfirmed),
                // The recording notification asks for promotion (T3.4); the step offers the setting.
                liveUpdatesWanted = true,
                canPostPromotedNotifications = Build.VERSION.SDK_INT >= 36 && nm != null && nm.canPostPromotedNotifications(),
                tileOffered = store.tileOffered,
                skipped = store.skipped,
                finished = store.finished,
            ),
        )
    }

    fun checklist(): List<BatteryItem> =
        OemBatteryChecklist.forDevice(Oem.of(Build.MANUFACTURER, Build.BRAND), Build.VERSION.SDK_INT, Build.MANUFACTURER)

    fun batteryFacts(ctx: Context): BatteryFacts {
        val pm = ctx.getSystemService(PowerManager::class.java)
        val am = ctx.getSystemService(ActivityManager::class.java)
        return BatteryFacts(
            ignoringBatteryOptimizations = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true,
            backgroundRestricted = am?.isBackgroundRestricted == true,
            permissionsKept = if (Build.VERSION.SDK_INT >= 30) ctx.packageManager.isAutoRevokeWhitelisted else null,
        )
    }

    fun batteryItems(ctx: Context): List<BatteryItemState> {
        val facts = batteryFacts(ctx)
        return checklist().map { BatteryItemState(it, OemBatteryChecklist.isItemDone(it, facts)) }
    }

    /** The first of [item]'s targets that resolves on this phone, or null. */
    fun intentFor(ctx: Context, item: BatteryItem): Intent? =
        item.targets.asSequence().map { intentFor(ctx, it) }.firstOrNull { it.resolveActivity(ctx.packageManager) != null }

    fun intentFor(ctx: Context, target: SettingsTarget): Intent = when (target) {
        is SettingsTarget.Action -> Intent(target.action).apply {
            if (target.withPackage) data = Uri.fromParts("package", ctx.packageName, null)
        }
        is SettingsTarget.Component -> Intent().setComponent(ComponentName(target.packageName, target.className))
        is SettingsTarget.Web -> Intent(Intent.ACTION_VIEW, Uri.parse(target.url)).addCategory(Intent.CATEGORY_BROWSABLE)
    }

    /** Notifications are granted but switched off (or below 33): the app's notification settings. */
    fun notificationSettings(ctx: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)

    /** A permission was denied for good: App info, where the worker can allow it. */
    fun appDetails(ctx: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))

    /** 08 §8.2 step 7 (36+). */
    fun liveUpdateSettings(ctx: Context): Intent? =
        if (Build.VERSION.SDK_INT >= 36) {
            Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
        } else {
            null
        }

    /**
     * 08 §8.2 step 8: asks the system to add the Shift tile (33+). [onResult] gets true if the tile was
     * added or is already there. Below 33 it answers false at once.
     */
    fun requestAddTile(activity: Activity, onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < 33) return onResult(false)
        val sbm = activity.getSystemService(StatusBarManager::class.java) ?: return onResult(false)
        sbm.requestAddTileService(
            ComponentName(activity, ShiftTileService::class.java),
            activity.getString(R.string.fv_tile_label),
            Icon.createWithResource(activity, R.drawable.fv_ic_capture),
            activity.mainExecutor,
        ) { r ->
            onResult(r == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED || r == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED)
        }
    }
}
