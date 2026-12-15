plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.roborazzi) apply false
    // checkNoAndroidLog (T2.10, 08 §10): no android.util.Log outside the Telemetry implementation.
    alias(libs.plugins.fieldvoice.log.policy)
}

// ---- Module dependency rules (08 §1.1) --------------------------------------------------------
// Collected at configuration time so the check is configuration-cache safe.
val pureJvmModules = setOf(":core-model", ":wakeword-api", ":wakeword-sherpa")
val forbiddenDirect = mapOf(
    ":ui-components" to setOf(":storage", ":sync"),
)
// Idle audio must never reach disk or network (10 §0.1, ADR-0002): no path, direct or transitive.
val forbiddenTransitive = mapOf(
    ":storage" to setOf(":core-audio"),
    ":sync" to setOf(":core-audio"),
)
// Modules whose main sources may opt in to minting a RecordingSession (keep-audio capability).
val recordingAuthorityModules = setOf("core-audio", "capture-sdk")
val allowedDeps = mapOf(
    ":core-model" to emptySet<String>(),
    ":wakeword-api" to setOf(":core-model"),
    ":wakeword-sherpa" to setOf(":wakeword-api", ":core-model"),
    // Keys and ciphers see only the hook interfaces; wiring happens in capture-sdk (08 §10).
    ":security-impl" to setOf(":core-model"),
)

val moduleGraph = objects.mapProperty(String::class.java, String::class.java)
val androidModules = objects.setProperty(String::class.java)

gradle.projectsEvaluated {
    subprojects.forEach { p ->
        val deps = p.configurations
            .filter { it.name in setOf("api", "implementation", "compileOnly", "runtimeOnly") }
            .flatMap { c -> c.dependencies.withType(ProjectDependency::class.java).map { it.path } }
            .toSortedSet()
        moduleGraph.put(p.path, deps.joinToString(","))
        if (p.pluginManager.hasPlugin("com.android.base")) androidModules.add(p.path)
    }
}

val checkModuleGraph by tasks.registering {
    group = "verification"
    description = "Fails if the module graph breaks the rules in 08 §1.1."
    val graph = moduleGraph
    val android = androidModules
    val pure = pureJvmModules
    val forbidden = forbiddenDirect
    val allowed = allowedDeps
    val forbiddenDeep = forbiddenTransitive
    val authorityOk = recordingAuthorityModules
    val mainSources = fileTree(layout.projectDirectory) {
        include("*/src/main/**/*.kt")
        exclude("build-logic/**")
    }
    inputs.files(mainSources).withPropertyName("mainSources")
    val rootDir = layout.projectDirectory.asFile
    doLast {
        val g = graph.get().mapValues { (_, v) -> v.split(',').filter(String::isNotEmpty).toSet() }
        val errors = buildList {
            pure.filter { it in android.get() }.forEach { add("$it must be pure JVM but applies an Android plugin") }
            forbidden.forEach { (m, bad) -> (g[m].orEmpty() intersect bad).forEach { add("$m must not depend on $it") } }
            allowed.forEach { (m, ok) -> (g[m].orEmpty() - ok).forEach { add("$m may not depend on $it") } }
            fun closure(m: String): Set<String> {
                val seen = mutableSetOf<String>()
                val todo = ArrayDeque(g[m].orEmpty())
                while (todo.isNotEmpty()) { val d = todo.removeFirst(); if (seen.add(d)) todo += g[d].orEmpty() }
                return seen
            }
            forbiddenDeep.forEach { (m, bad) -> (closure(m) intersect bad).forEach { add("$m must not depend on $it, even transitively") } }
            mainSources.files.filter { "RecordingAuthority" in it.readText() }
                .map { it.relativeTo(rootDir).path }
                .filter { it.substringBefore('/') !in authorityOk }
                .forEach { add("$it uses RecordingAuthority; only ${authorityOk.joinToString()} may mint a RecordingSession") }
            g.filterKeys { it.startsWith(":wakeword-") && it != ":wakeword-api" }
                .forEach { (m, d) -> (d - setOf(":wakeword-api", ":core-model")).forEach { add("$m (engine) may not depend on $it") } }
        }
        if (errors.isNotEmpty()) throw GradleException("Module graph violations:\n  " + errors.joinToString("\n  "))
        logger.lifecycle("Module graph OK (${g.size} modules)")
    }
}

tasks.register("check") {
    group = "verification"
    dependsOn(checkModuleGraph)
    dependsOn("checkNoAndroidLog")
    // The log policy's own tests, including the planted violation (build-logic).
    dependsOn(gradle.includedBuild("build-logic").task(":convention:test"))
    dependsOn(subprojects.map { "${it.path}:check" })
}

// ---- Device tests one module at a time --------------------------------------------------------
// With org.gradle.parallel, every module's connectedDebugAndroidTest would install and run on the
// same device at once: APKs compete for /data and two modules' capture tests share one microphone.
val deviceTestOrder = listOf(
    ":core-audio", ":context-sensors", ":security-impl", ":storage", ":sync",
    ":capture-sdk", ":ui-components", ":app-fieldcrew",
)
deviceTestOrder.forEachIndexed { i, path ->
    project(path).tasks.matching { it.name == "connectedDebugAndroidTest" }.configureEach {
        mustRunAfter(deviceTestOrder.take(i).map { "$it:connectedDebugAndroidTest" })
    }
}
