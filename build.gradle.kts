plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// Use the declared project dependencies of the configured variants. No classpath is resolved here.
val verifyArchitecture = tasks.register<Exec>("verifyArchitecture") {
    group = "verification"
    description = "Checks project dependencies and production package cycles."
    val python = providers.environmentVariable("VA_PYTHON").orElse(
        if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3",
    )
    commandLine(python.get(), "-B", "tools/verify_architecture.py")
}

gradle.projectsEvaluated {
    val edges = subprojects.sortedBy { it.name }.map { module ->
        val direct = module.configurations
            .filter { it.isCanBeDeclared }
            .flatMap { config ->
                // Generated links between a component and its own tests or fixtures are not project edges.
                val ownTests = config.name.endsWith("TestCompileClasspath") ||
                    config.name.endsWith("TestRuntimeClasspath") ||
                    (module.plugins.hasPlugin("java-test-fixtures") &&
                        config.name in setOf("testFixturesApi", "testImplementation"))
                config.dependencies.withType<ProjectDependency>().filterNot { dependency ->
                    ownTests && dependency.path == module.path
                }
            }
            .map { it.path.removePrefix(":") }
            .toSortedSet()
        module.name + "=" + direct.joinToString(",")
    }
    verifyArchitecture.configure { args(edges) }
}

subprojects {
    tasks.matching { it.name in setOf("check", "test", "testDebugUnitTest") }.configureEach {
        dependsOn(verifyArchitecture)
    }
}
