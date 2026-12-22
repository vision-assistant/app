import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
}

// The native payload is pinned independently from the on-device model bundles.
abstract class PrepareEngines : Exec() {
    @get:OutputDirectory abstract val engineRoot: DirectoryProperty
}
val prepareEngines = tasks.register<PrepareEngines>("prepareEngines") {
    engineRoot.set(layout.buildDirectory.dir("generated/engines"))
    val script = rootProject.file("tools/prepare_engines.py")
    val pinned = rootProject.file("gradle/engines.json")
    val offline = gradle.startParameter.isOffline
    val source = providers.environmentVariable("VA_ENGINE_CACHE")
    val python = providers.environmentVariable("VA_PYTHON").orElse(
        if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    )
    inputs.files(script, pinned)
    inputs.property("offline", offline)
    if (source.isPresent) inputs.dir(source)
    commandLine(python.get(), "-B", script.absolutePath, engineRoot.get().asFile.absolutePath)
    if (offline) args("--offline")
}

android {
    namespace = "com.visionassistant.infrastructure.nativeapi"
    compileSdk { version = release(37) { minorApiLevel = 0 } }
    ndkVersion = "30.0.16248370"

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-O3", "-Wall", "-Wextra", "-Werror", "-fvisibility=hidden")
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(prepareEngines, PrepareEngines::engineRoot)
    }
}
tasks.named("preBuild").configure { dependsOn(prepareEngines) }

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    testImplementation(libs.junit)
}
