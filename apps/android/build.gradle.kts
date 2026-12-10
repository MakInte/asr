plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}

// ---- Module dependency rules (08 §1.1) --------------------------------------------------------
// Collected at configuration time so the check is configuration-cache safe.
val pureJvmModules = setOf(":core-model", ":wakeword-api")
val forbiddenDirect = mapOf(
    ":ui-components" to setOf(":storage", ":sync"),
)
val allowedDeps = mapOf(
    ":core-model" to emptySet<String>(),
    ":wakeword-api" to setOf(":core-model"),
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
    doLast {
        val g = graph.get().mapValues { (_, v) -> v.split(',').filter(String::isNotEmpty).toSet() }
        val errors = buildList {
            pure.filter { it in android.get() }.forEach { add("$it must be pure JVM but applies an Android plugin") }
            forbidden.forEach { (m, bad) -> (g[m].orEmpty() intersect bad).forEach { add("$m must not depend on $it") } }
            allowed.forEach { (m, ok) -> (g[m].orEmpty() - ok).forEach { add("$m may not depend on $it") } }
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
    dependsOn(subprojects.map { "${it.path}:check" })
}
