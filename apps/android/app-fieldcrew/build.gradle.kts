plugins {
    alias(libs.plugins.fieldvoice.android.application)
    alias(libs.plugins.fieldvoice.android.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "fieldvoice.app.fieldcrew"
    defaultConfig {
        applicationId = "fieldvoice.app.fieldcrew"
        versionCode = 1
        versionName = "0.1.0"
    }
}

dependencies {
    implementation(project(":capture-sdk"))
    implementation(project(":ui-components"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    // One UiAutomator test per trigger entry point (T2.7). Compile-checked; needs a device to run.
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.junit)
}

// ---- Merged-manifest policy (T1.7; 08 §8.1, F11–F13, 10 §0 item 2) ------------------------------
// No remote start: the capture service is not exported and has no intent filter; every exported
// component is on the allowlist or protected by a permission; dataSync / background location are absent.
abstract class CheckMergedManifest : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifest: RegularFileProperty

    @get:Input
    abstract val exportedAllowlist: SetProperty<String>

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val android = "http://schemas.android.com/apk/res/android"
        val f = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = f.newDocumentBuilder().parse(manifest.get().asFile)
        fun attr(e: org.w3c.dom.Element, n: String): String? = e.getAttributeNS(android, n).takeIf { it.isNotEmpty() }
        fun elements(tag: String) = doc.getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as org.w3c.dom.Element } }
        fun hasIntentFilter(e: org.w3c.dom.Element) = e.getElementsByTagName("intent-filter").length > 0
        val errors = mutableListOf<String>()

        val perms = elements("uses-permission").mapNotNull { attr(it, "name") }.toSet()
        listOf("android.permission.FOREGROUND_SERVICE_DATA_SYNC", "android.permission.ACCESS_BACKGROUND_LOCATION")
            .filter { it in perms }.forEach { errors += "forbidden permission $it is in the merged manifest" }
        listOf(
            "android.permission.RECORD_AUDIO", "android.permission.POST_NOTIFICATIONS", "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE", "android.permission.FOREGROUND_SERVICE_LOCATION",
        ).filterNot { it in perms }.forEach { errors += "missing permission $it" }

        val service = elements("service").firstOrNull { attr(it, "name") == "fieldvoice.capture.sdk.CaptureService" }
        if (service == null) {
            errors += "CaptureService is not declared"
        } else {
            if (attr(service, "exported") != "false") errors += "CaptureService must be android:exported=\"false\""
            if (hasIntentFilter(service)) errors += "CaptureService must have no intent-filter"
            val types = attr(service, "foregroundServiceType").orEmpty().split('|').toSet()
            if (types != setOf("microphone", "location")) errors += "CaptureService foregroundServiceType must be microphone|location, is $types"
        }
        // Trigger entry points (T2.7, 08 §8.3): the trampoline is reachable only through this app's own
        // PendingIntents; the boot receiver listens only to the protected restart broadcasts (F12).
        val trampoline = elements("activity").firstOrNull { attr(it, "name") == "fieldvoice.capture.sdk.StartShiftTrampolineActivity" }
        if (trampoline == null) errors += "StartShiftTrampolineActivity is not declared"
        else if (attr(trampoline, "exported") != "false" || hasIntentFilter(trampoline)) errors += "StartShiftTrampolineActivity must be exported=false with no intent-filter"
        elements("receiver").firstOrNull { attr(it, "name") == "fieldvoice.capture.sdk.SystemEventsReceiver" }?.let { r ->
            val actions = r.getElementsByTagName("action").let { l -> (0 until l.length).map { attr(l.item(it) as org.w3c.dom.Element, "name") } }.toSet()
            val ok = setOf("android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED")
            if (actions != ok) errors += "SystemEventsReceiver must listen only to $ok, has $actions"
        } ?: run { errors += "SystemEventsReceiver is not declared" }
        elements("service").firstOrNull { attr(it, "name") == "fieldvoice.capture.sdk.ShiftTileService" }?.let { t ->
            if (attr(t, "permission") != "android.permission.BIND_QUICK_SETTINGS_TILE") errors += "ShiftTileService must require BIND_QUICK_SETTINGS_TILE"
        } ?: run { errors += "ShiftTileService is not declared" }
        elements("service").filter { "dataSync" in attr(it, "foregroundServiceType").orEmpty() }
            .forEach { errors += "service ${attr(it, "name")} declares a dataSync FGS type" }

        val allow = exportedAllowlist.get()
        for (tag in listOf("activity", "activity-alias", "service", "receiver", "provider")) {
            for (e in elements(tag)) {
                val name = attr(e, "name") ?: continue
                val exported = attr(e, "exported") == "true" || (attr(e, "exported") == null && hasIntentFilter(e))
                if (exported && name !in allow && attr(e, "permission") == null) {
                    errors += "$tag $name is exported without a permission and is not on the allowlist"
                }
            }
        }
        val out = report.get().asFile
        out.parentFile.mkdirs()
        out.writeText(if (errors.isEmpty()) "OK\n" else errors.joinToString("\n", postfix = "\n"))
        if (errors.isNotEmpty()) throw GradleException("Merged manifest policy violations:\n  " + errors.joinToString("\n  "))
    }
}

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val task = tasks.register<CheckMergedManifest>("check${name}MergedManifest") {
            group = "verification"
            description = "Checks the ${variant.name} merged manifest: no remote start, no dataSync (T1.7)."
            manifest.set(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.MERGED_MANIFEST))
            // ui-tooling (debugImplementation) brings an exported PreviewActivity; tolerated in debug only.
            val debugOnly = if (variant.buildType == "debug") setOf("androidx.compose.ui.tooling.PreviewActivity") else emptySet()
            // SystemEventsReceiver: exported for the protected BOOT_COMPLETED / MY_PACKAGE_REPLACED broadcasts;
            // it only posts "Start shift" (F12). The QS tile is protected by BIND_QUICK_SETTINGS_TILE.
            exportedAllowlist.set(setOf("fieldvoice.app.fieldcrew.MainActivity", "fieldvoice.capture.sdk.SystemEventsReceiver") + debugOnly)
            report.set(layout.buildDirectory.file("reports/manifest-policy/${variant.name}.txt"))
        }
        tasks.named("check") { dependsOn(task) }
    }
}
