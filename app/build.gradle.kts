import com.android.build.api.artifact.SingleArtifact
import dev.detekt.gradle.Detekt
import org.gradle.api.DefaultTask
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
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
import java.security.MessageDigest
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
        versionCode = 5
        versionName = "0.1.4-alpha.1"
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
// app and detektTest for both kinds of tests. The release build has the same sources as debug.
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
// uniffi-bindgen generates the Kotlin bindings from it. Rust is always built in release mode
// because a debug build of the terminal is too slow to use.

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
            // aws-lc-sys builds the AWS-LC it carries, never one that is installed on this machine.
            environment("AWS_LC_SYS_USE_SYSTEM", "0")
            val targets = abis.get().flatMap { listOf("-t", it) }
            commandLine(
                listOf("cargo", "ndk") + targets +
                    listOf("-P", minSdk.get().toString(), "-o", staging.absolutePath) +
                    listOf("build", "--release", "--locked", "-p", "tasty-mobile-core"),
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

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        exec.exec {
            workingDir = rustDir.get().asFile
            commandLine(
                "cargo",
                "run",
                "--release",
                "--locked",
                "-q",
                "-p",
                "uniffi-bindgen",
                "--",
                "generate",
                library.get().asFile.absolutePath,
                "--language",
                "kotlin",
                "--no-format",
                "--out-dir",
                out.absolutePath,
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

/**
 * Checks the Android part of the rustls-platform-verifier crate on the class path of one variant: the
 * one file whose hash is written here, and the version of the crate in Cargo.lock. The library calls
 * its classes through JNI, so another version would fail only when a certificate is checked.
 */
abstract class CheckRustlsVerifier : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val library: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val cargoLock: RegularFileProperty

    @get:Input abstract val version: org.gradle.api.provider.Property<String>

    @TaskAction
    fun check() {
        val crate =
            Regex("name = \"rustls-platform-verifier-android\"\\r?\\nversion = \"([^\"]+)\"")
                .findAll(cargoLock.get().asFile.readText())
                .map { it.groupValues[1] }
                .toList()
        check(crate == listOf(version.get())) {
            "Cargo.lock has rustls-platform-verifier-android $crate, but the app takes the library ${version.get()}"
        }
        val found =
            library.files.map { file ->
                val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                file.name to hash.joinToString("") { "%02x".format(it) }
            }
        check(found.map { it.second } == listOf(SHA256)) {
            "expected one rustls-platform-verifier library with the SHA-256 $SHA256, found $found"
        }
    }

    companion object {
        const val SHA256 = "aa021794230fbc2f0be355999e2cf67398dd563de066a2e17001ffbd0b69101b"
    }
}

/**
 * Checks whether the merged manifest of one variant has the activity that takes the address of a
 * sign-in at the Hub. Any app can open it, so a release must not have it before a page offers the
 * sign-in.
 */
abstract class CheckHubReturn : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifest: RegularFileProperty

    @get:Input abstract val present: org.gradle.api.provider.Property<Boolean>

    @TaskAction
    fun check() {
        val found = ACTIVITY in manifest.get().asFile.readText()
        check(found == present.get()) {
            "the merged manifest ${if (found) "has" else "does not have"} $ACTIVITY"
        }
    }

    companion object {
        const val ACTIVITY = "dev.tasty.android.hub.HubReturnActivity"
    }
}

val rustWorkspace = rootProject.layout.projectDirectory.dir("rust")
// Pass -Ptasty.rustAbis=x86_64 to build a single ABI while iterating on an emulator.
val rustAbis =
    providers
        .gradleProperty("tasty.rustAbis")
        .map { it.split(',').map(String::trim).filter(String::isNotEmpty) }
        .orElse(listOf("arm64-v8a", "x86_64"))

val cargoNdkBuild =
    tasks.register<CargoNdkBuild>("cargoNdkBuild") {
        sources.from(
            fileTree(rustWorkspace) {
                include("Cargo.toml", "Cargo.lock", "*/Cargo.toml", "*/src/**", "*/uniffi.toml")
            },
        )
        rustDir.set(rustWorkspace)
        ndkDir.set(androidComponents.sdkComponents.ndkDirectory)
        abis.set(rustAbis)
        minSdk.set(29)
        outputDir.set(layout.buildDirectory.dir("rust/jniLibs"))
    }

val uniffiBindgen =
    tasks.register<UniffiBindgen>("uniffiBindgen") {
        library.set(
            cargoNdkBuild.flatMap { build ->
                build.outputDir.zip(build.abis) { dir, abis -> dir.file("${abis.first()}/${CargoNdkBuild.LIBRARY}") }
            },
        )
        rustDir.set(rustWorkspace)
        outputDir.set(layout.buildDirectory.dir("generated/source/uniffi"))
    }

val copyNotice =
    tasks.register<CopyNotice>("copyNotice") {
        notice.set(rootProject.layout.projectDirectory.file(CopyNotice.NOTICE_ASSET))
        outputDir.set(layout.buildDirectory.dir("generated/assets/notice"))
    }

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyNotice, CopyNotice::outputDir)
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoNdkBuild, CargoNdkBuild::outputDir)
        variant.sources.kotlin?.addGeneratedSourceDirectory(uniffiBindgen, UniffiBindgen::outputDir)

        val variantName = variant.name.replaceFirstChar(Char::uppercase)
        val checkRustlsVerifier =
            tasks.register<CheckRustlsVerifier>("check${variantName}RustlsVerifier") {
                // The files this variant packages, as they were downloaded.
                library.from(
                    variant.runtimeConfiguration.incoming
                        .artifactView {
                            attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "aar")
                            componentFilter { id ->
                                id is ModuleComponentIdentifier &&
                                    id.group == "org.rustls" &&
                                    id.module == "rustls-platform-verifier"
                            }
                        }.files,
                )
                cargoLock.set(rustWorkspace.file("Cargo.lock"))
                version.set(libs.versions.rustlsPlatformVerifier)
            }
        tasks.named { it == "pre${variantName}Build" }.configureEach { dependsOn(checkRustlsVerifier) }

        val checkHubReturn =
            tasks.register<CheckHubReturn>("check${variantName}HubReturn") {
                manifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
                present.set(variant.buildType == "debug")
            }
        tasks
            .named { it == "assemble$variantName" || it == "bundle$variantName" }
            .configureEach { dependsOn(checkHubReturn) }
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
    // What the Hub client's certificate check calls on Android.
    implementation(libs.rustls.platform.verifier)
    debugImplementation(libs.androidx.compose.ui.tooling)
    // The empty activity that the Compose UI tests draw in.
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.lifecycle.runtime.testing)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    // The Compose UI tests wait through Espresso; the version they bring does not run on API 34 and up.
    androidTestImplementation(libs.androidx.test.espresso.core)
}
