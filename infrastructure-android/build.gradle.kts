import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

// Verify the local commit, both banknote graphs, class order, fallbacks and native archives on every build.
val verifyRelease = tasks.register<Exec>("verifyRelease") {
    val script = rootProject.file("tools/verify_release.py")
    val python = providers.environmentVariable("VA_PYTHON").orElse(
        if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    )
    inputs.files(script, rootProject.file("gradle/release.json"), rootProject.file("gradle/engines.json"),
        file("src/main/assets/releases/catalog.json"), file("src/main/assets/releases/runtime-members.json"),
        file("src/main/assets/model_catalog.json"), file("src/main/kotlin/com/visionassistant/infrastructure/android/delivery/ota/ReleasePin.kt"))
    commandLine(python.get(), "-B", script.absolutePath)
}
tasks.named("preBuild").configure { dependsOn(verifyRelease) }

android {
    namespace = "com.visionassistant.infrastructure.android"
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileSdk {
        version = release(37) {
            minorApiLevel = 0
        }
    }
    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    implementation(project(":domain"))
    implementation(project(":application"))
    implementation(project(":infrastructure-native"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.datastore.preferences)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.commons.compress)

    testImplementation(libs.androidx.test.core)
    testImplementation(libs.robolectric)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// The independent packet archive is available only in a research checkout, never packaged in the APK.
val replayArchive = providers.environmentVariable("VA_REPLAY_DIR")
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    outputs.file(layout.buildDirectory.file("reports/replay/viewports.tsv"))
    if (replayArchive.isPresent) {
        val inputDir = file(replayArchive.get())
        inputs.files(inputDir.resolve("money-app-tensors.tsv"), inputDir.resolve("money-foreign-tensors.tsv"))
        environment("VA_REPLAY_DIR", inputDir.absolutePath)
        outputs.file(layout.buildDirectory.file("reports/replay/money.tsv"))
    }
}
