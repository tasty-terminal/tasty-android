import dev.detekt.gradle.Detekt
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.detekt)
}

android {
    namespace = "io.github.tasty_terminal.tasty"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "io.github.tasty_terminal.tasty"
        minSdk = 29
        targetSdk = 37
        versionCode = 6
        versionName = "0.1.5-alpha.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // R8 removes the library code the app does not use (most of Compose) and the resources
            // left without a user; proguard-rules.pro keeps what JNA finds by reflection.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Phones only: arm64. The x86_64 library (emulators) stays in debug builds. With no
            // 32-bit library in the APK, a 32-bit-only device refuses to install it instead of
            // installing an app whose Rust core cannot load. x86 Chromebooks are not a target.
            //noinspection ChromeOsAbiSupport
            ndk { abiFilters += "arm64-v8a" }
        }
    }

    buildFeatures {
        compose = true
    }

    // Lists the language folders in a generated locale config, so Android 13 and later show the
    // app's languages in the system per-app language setting. The default folder is English
    // (app/src/main/res/resources.properties).
    androidResources {
        generateLocaleConfig = true
    }

    // The app language is chosen in the app, so every install holds all the language folders: an app
    // bundle split by language would give a device only the languages it is set to.
    bundle {
        language {
            enableSplit = false
        }
    }

    lint {
        warningsAsErrors = true
        abortOnError = true
        checkDependencies = true
        // Version freshness checks depend on what was released upstream, not on this code,
        // so they would turn CI red without any change here. Version bumps are done by hand.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable", "OldTargetApi")
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        allWarningsAsErrors = true
    }
}

// Finds likely bugs in the Kotlin code, with the types of the compiled classes: detektMain for the
// app and detektTest for both kinds of tests. The release build has no source that debug lacks.
detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.layout.projectDirectory.file("detekt.yml"))
    ignoredBuildTypes = listOf("release")
}

// The generated UniFFI bindings are not this repo's code, so they are not checked. Their types are
// read from the compiled classes, which the plugin leaves out of the class path here: without them
// detekt reports bugs that are not there and misses others.
tasks.withType<Detekt>().configureEach {
    val sources = name.removePrefix("detekt")
    if (sources.isNotEmpty()) {
        val kotlinCompile = tasks.named<KotlinJvmCompile>("compile${sources}Kotlin")
        val javaCompile = tasks.named<JavaCompile>("compile${sources}JavaWithJavac")
        libraries.setFrom(
            kotlinCompile.flatMap { it.destinationDirectory },
            javaCompile.flatMap { it.destinationDirectory },
            kotlinCompile.map { it.libraries },
        )
    }
    exclude { it.file.invariantSeparatorsPath.contains("/build/generated/") }
}

// Rust core (rust/tasty-mobile-core): cargo-ndk builds the shared library for each ABI and
// uniffi-bindgen generates the Kotlin bindings from it. The debug variant (also the unit and device
// tests) builds Rust in the debug profile and only the release variant builds it with --release. The
// terminal of the debug variant is slow; that is the accepted price of quick builds while
// developing. For a fast terminal, build the release variant: ./gradlew assembleRelease.

/** Builds the Rust core for Android with cargo-ndk. */
abstract class CargoNdkBuild : DefaultTask() {
    @get:Inject abstract val exec: ExecOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal abstract val rustDir: DirectoryProperty

    @get:Internal abstract val ndkDir: DirectoryProperty

    @get:Input abstract val abis: ListProperty<String>

    @get:Input abstract val minSdk: org.gradle.api.provider.Property<Int>

    /** Whether cargo builds in the release profile instead of the debug profile. */
    @get:Input abstract val release: org.gradle.api.provider.Property<Boolean>

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        // cargo-ndk copies every .so it built (also a dependency's cdylib); package the app's only.
        val staging = temporaryDir.resolve("jniLibs")
        staging.deleteRecursively()
        exec.exec {
            workingDir = rustDir.get().asFile
            environment("ANDROID_NDK_HOME", ndkDir.get().asFile.absolutePath)
            val targets = abis.get().flatMap { listOf("-t", it) }
            val profile = if (release.get()) listOf("--release") else emptyList()
            commandLine(
                listOf("cargo", "ndk") + targets +
                    listOf("-P", minSdk.get().toString(), "-o", staging.absolutePath) +
                    listOf("build") + profile + listOf("--locked", "-p", "tasty-mobile-core"),
            )
        }
        for (abi in abis.get()) {
            val library = staging.resolve("$abi/$LIBRARY")
            check(library.isFile) { "cargo-ndk did not write $library" }
            library.copyTo(out.resolve("$abi/$LIBRARY"))
        }
        staging.deleteRecursively()
    }

    companion object {
        const val LIBRARY = "libtasty_mobile_core.so"
    }
}

/** Generates the Kotlin bindings from a built library with the workspace's uniffi-bindgen. */
abstract class UniffiBindgen : DefaultTask() {
    @get:Inject abstract val exec: ExecOperations

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val library: RegularFileProperty

    @get:Internal abstract val rustDir: DirectoryProperty

    /** Whether cargo builds the generator in the release profile instead of the debug profile. */
    @get:Input abstract val release: org.gradle.api.provider.Property<Boolean>

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        exec.exec {
            workingDir = rustDir.get().asFile
            val profile = if (release.get()) listOf("--release") else emptyList()
            commandLine(
                listOf("cargo", "run") + profile +
                    listOf("--locked", "-q", "-p", "uniffi-bindgen", "--", "generate") +
                    listOf(library.get().asFile.absolutePath, "--language", "kotlin", "--no-format") +
                    listOf("--out-dir", out.absolutePath),
            )
        }
    }
}

/**
 * Copies the license notice (U10) from the repo root into a generated assets folder, byte for byte,
 * so the APK carries the committed file. scripts/notices.sh writes and checks that file.
 */
abstract class CopyNotice : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val notice: RegularFileProperty

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        notice.get().asFile.copyTo(out.resolve(NOTICE_ASSET))
    }

    companion object {
        const val NOTICE_ASSET = "THIRD_PARTY_NOTICES.txt"
    }
}

val rustWorkspace = rootProject.layout.projectDirectory.dir("rust")
// Pass -Ptasty.rustAbis=x86_64 to build a single ABI while iterating on an emulator.
val rustAbis =
    providers
        .gradleProperty("tasty.rustAbis")
        .map { it.split(',').map(String::trim).filter(String::isNotEmpty) }
        .orElse(listOf("arm64-v8a", "x86_64"))

/** The two tasks that build the Rust core of one build type. */
class RustCore(
    val cargoNdkBuild: TaskProvider<CargoNdkBuild>,
    val uniffiBindgen: TaskProvider<UniffiBindgen>,
)

/** Registers the Rust tasks of [buildType] ("debug" or "release"), with output folders of their own. */
fun registerRustCore(buildType: String): RustCore {
    val suffix = buildType.replaceFirstChar(Char::uppercase)
    val isRelease = buildType == "release"
    val cargoNdkBuild =
        tasks.register<CargoNdkBuild>("cargoNdkBuild$suffix") {
            sources.from(
                fileTree(rustWorkspace) {
                    include("Cargo.toml", "Cargo.lock", "*/Cargo.toml", "*/src/**", "*/uniffi.toml")
                },
            )
            rustDir.set(rustWorkspace)
            ndkDir.set(androidComponents.sdkComponents.ndkDirectory)
            abis.set(rustAbis)
            minSdk.set(29)
            release.set(isRelease)
            outputDir.set(layout.buildDirectory.dir("rust/$buildType/jniLibs"))
        }
    val uniffiBindgen =
        tasks.register<UniffiBindgen>("uniffiBindgen$suffix") {
            library.set(
                cargoNdkBuild.flatMap { build ->
                    build.outputDir.zip(build.abis) { dir, abis ->
                        dir.file("${abis.first()}/${CargoNdkBuild.LIBRARY}")
                    }
                },
            )
            rustDir.set(rustWorkspace)
            release.set(isRelease)
            outputDir.set(layout.buildDirectory.dir("generated/source/uniffi/$buildType"))
        }
    return RustCore(cargoNdkBuild, uniffiBindgen)
}

val debugRustCore = registerRustCore("debug")
val releaseRustCore = registerRustCore("release")

val copyNotice =
    tasks.register<CopyNotice>("copyNotice") {
        notice.set(rootProject.layout.projectDirectory.file(CopyNotice.NOTICE_ASSET))
        outputDir.set(layout.buildDirectory.dir("generated/assets/notice"))
    }

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyNotice, CopyNotice::outputDir)
        val rustCore = if (variant.buildType == "release") releaseRustCore else debugRustCore
        variant.sources.jniLibs?.addGeneratedSourceDirectory(rustCore.cargoNdkBuild, CargoNdkBuild::outputDir)
        variant.sources.kotlin?.addGeneratedSourceDirectory(rustCore.uniffiBindgen, UniffiBindgen::outputDir)
    }
}

// NoticeTest reads these repo root files, so a change to either reruns the unit tests instead of
// taking their result from the build cache.
tasks.withType<Test>().configureEach {
    inputs
        .file(rootProject.layout.projectDirectory.file("THIRD_PARTY_NOTICES.txt"))
        .withPropertyName("noticeFile")
        .withPathSensitivity(PathSensitivity.NONE)
    inputs
        .file(rootProject.layout.projectDirectory.file("LICENSE"))
        .withPropertyName("licenseFile")
        .withPathSensitivity(PathSensitivity.NONE)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    // UniFFI's Kotlin bindings load the Rust library through JNA.
    implementation(libs.jna) {
        artifact { type = "aar" }
    }
    debugImplementation(libs.androidx.compose.ui.tooling)
    // The empty activity that the Compose UI tests draw in.
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    // The scanner of the QR pairing lab, which is only in debug builds.
    debugImplementation(libs.zxing.embedded)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.lifecycle.runtime.testing)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    // The Compose UI tests wait through Espresso; the version they bring does not run on API 34 and up.
    androidTestImplementation(libs.androidx.test.espresso.core)
}
