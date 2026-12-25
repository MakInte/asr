import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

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
        // The review map's MapLibre style (T4.6, 07: self-hosted tiles). Empty: no basemap, the
        // geometry on a plain background. Set with -Pfieldvoice.mapStyleUrl=https://…/style.json.
        buildConfigField("String", "MAP_STYLE_URL", "\"${providers.gradleProperty("fieldvoice.mapStyleUrl").getOrElse("")}\"")
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        // Battery bench build (T1.10, 08 §9.4): release code and R8 (extra logging off), plus the
        // 5-min sampler and the dev tools (Sessions/logs export, shell-only shift start). Signed with the
        // debug key so it installs next to the debug build (own application id); never shipped.
        create("bench") {
            initWith(getByName("release"))
            applicationIdSuffix = ".bench"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }
    // Dev tools (T1.10): debug and bench builds only. Release compiles src/release's no-op DevTools and
    // gets no FileProvider; checkReleaseMergedManifest fails if one appears.
    sourceSets {
        listOf("debug", "bench").forEach { type ->
            getByName(type) {
                kotlin.directories.add("src/devtools/kotlin")
                res.directories.add("src/devtools/res")
                manifest.srcFile("src/devtools/AndroidManifest.xml")
            }
        }
    }
}

dependencies {
    implementation(project(":capture-sdk"))
    implementation(project(":ui-components"))
    // Sign-in, device registration and the API clients (T2.5); the secret store comes from security-impl.
    implementation(project(":sync"))
    implementation(project(":security-impl"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // Fault photos (T6.10).
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)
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

    /** The variant's network_security_config.xml (debug has its own, src/debug/res/xml). */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val networkSecurityConfig: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val dataExtractionRules: RegularFileProperty

    /** Hosts the debug build may reach over cleartext (loopback and the emulator's host alias). */
    @get:Input
    abstract val cleartextHosts: SetProperty<String>

    /** The debug build type: AGP marks its merged manifest debuggable. */
    @get:Input
    abstract val debugBuild: Property<Boolean>

    /** Debug and bench builds carry the dev tools' export FileProvider (T1.10); release must not. */
    @get:Input
    abstract val devTools: Property<Boolean>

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
        listOf(
            "android.permission.FOREGROUND_SERVICE_DATA_SYNC", "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.READ_PHONE_STATE", "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
        ).filter { it in perms }.forEach { errors += "forbidden permission $it is in the merged manifest" }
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
        // AppAuth's redirect catcher (T2.5) is BROWSABLE by design; it must catch only the realm's redirect URI.
        elements("activity").firstOrNull { attr(it, "name") == "net.openid.appauth.RedirectUriReceiverActivity" }?.let { r ->
            val data = r.getElementsByTagName("data").let { l -> (0 until l.length).map { l.item(it) as org.w3c.dom.Element } }
                .map { attr(it, "scheme") to attr(it, "host") }.toSet()
            if (data != setOf("fieldvoice" to "oauth2redirect")) errors += "RedirectUriReceiverActivity must handle only fieldvoice://oauth2redirect, has $data"
            // It extends AppCompatActivity: without an AppCompat theme it crashes on every sign-in redirect.
            if (attr(r, "theme").orEmpty().isEmpty()) errors += "RedirectUriReceiverActivity needs an AppCompat theme (it inherits the app's platform theme)"
        }
        elements("activity").firstOrNull { attr(it, "name") == "fieldvoice.app.fieldcrew.auth.SignInActivity" }?.let { a ->
            if (attr(a, "exported") != "false" || hasIntentFilter(a)) errors += "SignInActivity must be exported=false with no intent-filter"
        }
        // On-prem (plan 0.4): no Firebase component, so nothing outside the appliance wakes the app. (Play services
        // location still declares GoogleApiActivity; tools/egress-baseline.txt tracks it until LocationManager replaces it.)
        listOf("activity", "service", "receiver", "provider").flatMap { elements(it) }
            .map { attr(it, "name").orEmpty() }
            .filter { it.startsWith("com.google.firebase.") }
            .forEach { errors += "merged manifest declares $it (no Firebase: plan 0.4)" }
        elements("service").filter { "dataSync" in attr(it, "foregroundServiceType").orEmpty() }
            .forEach { errors += "service ${attr(it, "name")} declares a dataSync FGS type" }

        // Hardening (T2.8, 08 §10, 10 §4.6, §7.2): no backup or transfer, cleartext off, strict intent matching.
        val application = elements("application").single()
        mapOf("allowBackup" to "false", "fullBackupContent" to "false", "usesCleartextTraffic" to "false")
            .filter { (k, v) -> attr(application, k) != v }
            .forEach { (k, v) -> errors += "application android:$k must be \"$v\", is ${attr(application, k)}" }
        if (attr(application, "dataExtractionRules") != "@xml/data_extraction_rules") errors += "application must set android:dataExtractionRules=\"@xml/data_extraction_rules\""
        if (attr(application, "networkSecurityConfig") != "@xml/network_security_config") errors += "application must set android:networkSecurityConfig=\"@xml/network_security_config\""
        if (!debugBuild.get() && attr(application, "debuggable") == "true") errors += "application must not be android:debuggable in the manifest"
        if ("enforceIntentFilter" !in attr(application, "intentMatchingFlags").orEmpty()) errors += "application must set android:intentMatchingFlags=\"enforceIntentFilter\""
        elements("activity").firstOrNull { attr(it, "name") == "fieldvoice.app.fieldcrew.MainActivity" }?.let { main ->
            val actions = main.getElementsByTagName("action").let { l -> (0 until l.length).map { attr(l.item(it) as org.w3c.dom.Element, "name") } }.toSet()
            if (actions != setOf("android.intent.action.MAIN")) errors += "MainActivity must handle only MAIN/LAUNCHER, has $actions"
        }
        // T1.10: the Sessions/logs export (a decrypting zip on the share sheet) exists only in debug and
        // bench builds. Without a FileProvider the release app has no way to hand a file to another app.
        val fileProviders = elements("provider").filter { attr(it, "name") == "androidx.core.content.FileProvider" }
        if (devTools.get()) {
            val export = fileProviders.filter { attr(it, "authorities").orEmpty().endsWith(".export") }
            if (export.size != 1) errors += "the dev tools' export FileProvider (authority *.export) is missing"
            export.forEach { if (attr(it, "grantUriPermissions") != "true") errors += "export FileProvider must grant URI permissions (it is not exported)" }
        } else {
            fileProviders.forEach { errors += "release must not declare a FileProvider (dev tools export), found ${attr(it, "authorities")}" }
        }
        // The shell-only shift start (T1.10): an alias that requires DUMP, never in release.
        val shellAlias = elements("activity-alias").filter { attr(it, "name") == "fieldvoice.app.fieldcrew.devtools.ShellCommands" }
        if (!devTools.get()) {
            if (shellAlias.isNotEmpty()) errors += "release must not declare the dev tools' ShellCommands alias"
        } else if (shellAlias.size != 1 || attr(shellAlias.single(), "permission") != "android.permission.DUMP") {
            errors += "the dev tools' ShellCommands alias must exist and require android.permission.DUMP"
        }
        // 10 §8.1: no content provider is exported, permission or not.
        elements("provider").filter { attr(it, "exported") == "true" }.forEach { errors += "provider ${attr(it, "name")} is exported" }

        errors += checkNetworkSecurityConfig(f.newDocumentBuilder().parse(networkSecurityConfig.get().asFile), cleartextHosts.get())
        errors += checkDataExtractionRules(f.newDocumentBuilder().parse(dataExtractionRules.get().asFile))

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

    private fun children(e: org.w3c.dom.Element, tag: String) =
        e.getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as org.w3c.dom.Element } }

    /** Cleartext off at the base, system CAs only, and cleartext domains limited to [hosts] (empty in release). */
    private fun checkNetworkSecurityConfig(doc: org.w3c.dom.Document, hosts: Set<String>): List<String> {
        val errors = mutableListOf<String>()
        val root = doc.documentElement
        val base = children(root, "base-config").singleOrNull()
        if (base == null || base.getAttribute("cleartextTrafficPermitted") != "false") errors += "network config: base-config must set cleartextTrafficPermitted=\"false\""
        children(root, "certificates").filter { it.getAttribute("src") == "user" }.forEach { _ -> errors += "network config: user certificates are trusted" }
        for (dc in children(root, "domain-config")) {
            if (dc.getAttribute("cleartextTrafficPermitted") != "true") continue
            for (d in children(dc, "domain")) {
                val host = d.textContent.trim()
                if (host !in hosts) errors += "network config: cleartext allowed for $host"
                if (d.getAttribute("includeSubdomains") == "true") errors += "network config: cleartext domain $host includes subdomains"
            }
            if (children(dc, "domain-config").isNotEmpty()) errors += "network config: nested domain-config under a cleartext one"
        }
        return errors
    }

    /** Every domain excluded from both cloud backup and device transfer. */
    private fun checkDataExtractionRules(doc: org.w3c.dom.Document): List<String> {
        val domains = setOf("root", "file", "database", "sharedpref", "external", "device_root", "device_file", "device_database", "device_sharedpref")
        val errors = mutableListOf<String>()
        for (section in listOf("cloud-backup", "device-transfer")) {
            val s = children(doc.documentElement, section).singleOrNull()
            if (s == null) {
                errors += "data extraction rules: no <$section>"
                continue
            }
            if (children(s, "include").isNotEmpty()) errors += "data extraction rules: <$section> includes something"
            val excluded = children(s, "exclude").filter { it.getAttribute("path") == "." }.map { it.getAttribute("domain") }.toSet()
            (domains - excluded).forEach { errors += "data extraction rules: <$section> doesn't exclude domain $it" }
        }
        return errors
    }
}

// ---- APK SBOM (T8.19, 10 §8.4) ------------------------------------------------------------------
// CycloneDX 1.6 of what the variant's runtime classpath puts in the APK: each Maven component with its
// purl and the sha256 the dependency-verification file pinned for its jar/aar, the dependency edges, and the
// first-party modules. Offline: resolution only, no plugin, no network. Byte-identical for the same inputs
// (sorted, no timestamp unless SOURCE_DATE_EPOCH, serial number derived from the content), so it can be
// compared across two builds like the APK. tools/sbom-gate.py checks it against known-exploited CVEs.
abstract class ApkSbom : DefaultTask() {
    /** `group:name:version` of every external component the runtime classpath resolved. */
    @get:Input
    abstract val components: ListProperty<String>

    /** `from>to` edges, both as `group:name:version` or `project:<path>`. */
    @get:Input
    abstract val edges: ListProperty<String>

    @get:Input
    abstract val modules: ListProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val verificationMetadata: RegularFileProperty

    @get:Input
    abstract val appId: Property<String>

    @get:Input
    abstract val appVersion: Property<String>

    @get:Input
    @get:Optional
    abstract val sourceDateEpoch: Property<String>

    @get:OutputFile
    abstract val sbom: RegularFileProperty

    @TaskAction
    fun write() {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(verificationMetadata.get().asFile)
        val hashes = mutableMapOf<String, String>()
        val cs = doc.getElementsByTagNameNS("*", "component")
        for (i in 0 until cs.length) {
            val c = cs.item(i) as org.w3c.dom.Element
            val gav = "${c.getAttribute("group")}:${c.getAttribute("name")}:${c.getAttribute("version")}"
            val arts = c.getElementsByTagNameNS("*", "artifact")
            for (j in 0 until arts.length) {
                val a = arts.item(j) as org.w3c.dom.Element
                val n = a.getAttribute("name")
                // The code artifact: `name-version.aar|jar`, or a Kotlin Multiplatform variant's bare `name.aar`.
                // A component with only a .module (a KMP umbrella) ships no code of its own and has no hash.
                val exact = n == "${c.getAttribute("name")}-${c.getAttribute("version")}.aar" || n == "${c.getAttribute("name")}-${c.getAttribute("version")}.jar"
                val code = (n.endsWith(".aar") || n.endsWith(".jar")) && !n.endsWith("-sources.jar") && !n.endsWith("-javadoc.jar")
                val sha = (a.getElementsByTagNameNS("*", "sha256").item(0) as? org.w3c.dom.Element)?.getAttribute("value")
                if (sha != null && (exact || (code && gav !in hashes))) hashes[gav] = sha
            }
        }
        fun ref(gav: String) = if (gav.startsWith("project:")) gav else "pkg:maven/${gav.substringBefore(':')}/${gav.substringAfter(':').substringBefore(':')}@${gav.substringAfterLast(':')}"
        val appRef = "pkg:android/${appId.get()}@${appVersion.get()}"
        val comps = components.get().distinct().sorted().map { gav ->
            val (g, n, v) = gav.split(':')
            buildMap<String, Any> {
                put("type", "library")
                put("bom-ref", ref(gav))
                put("group", g)
                put("name", n)
                put("version", v)
                put("purl", ref(gav))
                hashes[gav]?.let { put("hashes", listOf(mapOf("alg" to "SHA-256", "content" to it))) }
            }
        } + modules.get().distinct().sorted().map { path ->
            mapOf("type" to "library", "bom-ref" to "project:$path", "name" to path.removePrefix(":"), "version" to appVersion.get(),
                "properties" to listOf(mapOf("name" to "rscribe:first-party", "value" to "true")))
        }
        val deps = edges.get().distinct().groupBy({ it.substringBefore('>') }, { ref(it.substringAfter('>')) })
            .map { (from, to) -> mapOf("ref" to (if (from == "root") appRef else ref(from)), "dependsOn" to to.distinct().sorted()) }
            .sortedBy { it["ref"] as String }
        val metadata = buildMap<String, Any> {
            sourceDateEpoch.orNull?.toLongOrNull()?.let { put("timestamp", Instant.ofEpochSecond(it).toString()) }
            put("component", mapOf("type" to "application", "bom-ref" to appRef, "name" to appId.get(), "version" to appVersion.get(), "purl" to appRef))
            put("tools", mapOf("components" to listOf(mapOf("type" to "application", "name" to "rscribe-apk-sbom", "version" to "1"))))
        }
        val body = mapOf("components" to comps, "dependencies" to deps, "metadata" to metadata)
        val digest = MessageDigest.getInstance("SHA-256").digest(groovy.json.JsonOutput.toJson(body).encodeToByteArray())
        val serial = UUID.nameUUIDFromBytes(digest).toString()
        val bom = linkedMapOf<String, Any>(
            "bomFormat" to "CycloneDX", "specVersion" to "1.6", "serialNumber" to "urn:uuid:$serial", "version" to 1,
            "metadata" to metadata, "components" to comps, "dependencies" to deps,
        )
        sbom.get().asFile.apply { parentFile.mkdirs() }.writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(bom)) + "\n")
        logger.lifecycle("SBOM: ${comps.size} components -> ${sbom.get().asFile}")
    }
}

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val task = tasks.register<CheckMergedManifest>("check${name}MergedManifest") {
            group = "verification"
            description = "Checks the ${variant.name} merged manifest: no remote start, no dataSync (T1.7); backup, cleartext and export hardening (T2.8)."
            manifest.set(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.MERGED_MANIFEST))
            // ui-tooling (debugImplementation) brings an exported PreviewActivity; tolerated in debug only.
            val debugOnly = if (variant.buildType == "debug") setOf("androidx.compose.ui.tooling.PreviewActivity") else emptySet()
            // SystemEventsReceiver: exported for the protected BOOT_COMPLETED / MY_PACKAGE_REPLACED broadcasts;
            // it only posts "Start shift" (F12). The QS tile is protected by BIND_QUICK_SETTINGS_TILE.
            // AppAuth's redirect activity (T2.5) is BROWSABLE by design (10 §8.1).
            exportedAllowlist.set(
                setOf("fieldvoice.app.fieldcrew.MainActivity", "fieldvoice.capture.sdk.SystemEventsReceiver", "net.openid.appauth.RedirectUriReceiverActivity") + debugOnly,
            )
            val debug = variant.buildType == "debug"
            networkSecurityConfig.set(layout.projectDirectory.file(if (debug) "src/debug/res/xml/network_security_config.xml" else "src/main/res/xml/network_security_config.xml"))
            dataExtractionRules.set(layout.projectDirectory.file("src/main/res/xml/data_extraction_rules.xml"))
            debugBuild.set(debug)
            devTools.set(variant.buildType == "debug" || variant.buildType == "bench")
            cleartextHosts.set(if (debug) setOf("localhost", "127.0.0.1", "10.0.2.2") else emptySet())
            report.set(layout.buildDirectory.file("reports/manifest-policy/${variant.name}.txt"))
        }
        tasks.named("check") { dependsOn(task) }
        val graph = variant.runtimeConfiguration.incoming.resolutionResult.rootComponent
        fun id(c: org.gradle.api.artifacts.result.ResolvedComponentResult): String? = when (val i = c.id) {
            is org.gradle.api.artifacts.component.ModuleComponentIdentifier -> "${i.group}:${i.module}:${i.version}"
            is org.gradle.api.artifacts.component.ProjectComponentIdentifier -> "project:${i.projectPath}"
            else -> null
        }
        fun walk(root: org.gradle.api.artifacts.result.ResolvedComponentResult): List<Pair<String, String>> {
            val seen = mutableSetOf<String>()
            val out = mutableListOf<Pair<String, String>>()
            val todo = ArrayDeque(listOf(root))
            while (todo.isNotEmpty()) {
                val c = todo.removeFirst()
                val from = if (c === root) "root" else id(c) ?: continue
                if (!seen.add(from)) continue
                c.dependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>().forEach { d ->
                    id(d.selected)?.let { out += from to it }
                    todo += d.selected
                }
            }
            return out
        }
        tasks.register<ApkSbom>("${variant.name}Sbom") {
            group = "verification"
            description = "Writes the ${variant.name} APK's CycloneDX SBOM (T8.19)."
            val edgeList = graph.map { walk(it) }
            components.set(edgeList.map { e -> e.map { it.second }.filterNot { it.startsWith("project:") }.distinct() })
            modules.set(edgeList.map { e -> e.map { it.second }.filter { it.startsWith("project:") }.map { it.removePrefix("project:") }.distinct() })
            edges.set(edgeList.map { e -> e.map { "${it.first}>${it.second}" } })
            verificationMetadata.set(rootProject.layout.projectDirectory.file("gradle/verification-metadata.xml"))
            appId.set(variant.applicationId)
            appVersion.set(variant.outputs.single().versionName.orElse("0"))
            sourceDateEpoch.set(providers.environmentVariable("SOURCE_DATE_EPOCH"))
            sbom.set(layout.buildDirectory.file("reports/sbom/${variant.name}.cdx.json"))
        }
        // Red team: an APK or bundle is never built past a failing policy check, not only under `check`.
        // AGP registers these after onVariants, hence matching by name.
        tasks.matching { it.name == "assemble$name" || it.name == "bundle$name" }.configureEach { dependsOn(task) }
    }
}
