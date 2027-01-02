plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21"
}

import java.io.File
import java.util.Properties
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.GradleException

abstract class GenerateReleaseSbom : DefaultTask() {
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty
}

abstract class MockitoInstrumentationArguments : CommandLineArgumentProvider {
    @get:Classpath
    abstract val agent: ConfigurableFileCollection

    override fun asArguments() = listOf("-javaagent:${agent.singleFile.absolutePath}")
}

abstract class RobolectricOfflineArguments : CommandLineArgumentProvider {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeDir: DirectoryProperty

    override fun asArguments() = listOf(
        "-Drobolectric.offline=true",
        "-Drobolectric.dependency.dir=${runtimeDir.get().asFile.absolutePath}"
    )
}

val mockitoVersion = "5.11.0"
val mockitoInstrumentation = configurations.create("mockitoInstrumentation") {
    isCanBeConsumed = false
}

// Each android-all-instrumented version shares group:module, so resolve each SDK separately to prevent
// Gradle conflict resolution from collapsing them to a single version.
val robolectricRuntimeConfigurations = listOf(29, 30, 31, 32, 33, 34).associateWith { sdk ->
    configurations.create("robolectricRuntimeSdk$sdk") {
        isCanBeConsumed = false
        isTransitive = false
    }
}

val robolectricRuntimeDir = layout.buildDirectory.dir("robolectric-runtime")
val prepareRobolectricRuntime = tasks.register<Sync>("prepareRobolectricRuntime") {
    robolectricRuntimeConfigurations.values.forEach { from(it) }
    into(robolectricRuntimeDir)
}

// Config di firma letta da release/keystore.properties (non tracciato) o da env vars
val keystorePropertiesFileCandidates = listOf(
    rootProject.file("release/keystore.properties"),
    rootProject.file("keystore.properties")
)
val keystorePropertiesFile = keystorePropertiesFileCandidates.firstOrNull { it.exists() }
    ?: keystorePropertiesFileCandidates.last()
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

fun signingProp(key: String, env: String): String? =
    keystoreProperties.getProperty(key)?.takeIf { it.isNotBlank() }
        ?: System.getenv(env)?.takeIf { it.isNotBlank() }

fun resolveSigningStoreFile(storePath: String): File =
    if (File(storePath).isAbsolute) {
        File(storePath)
    } else {
        keystorePropertiesFile.parentFile.resolve(storePath)
    }

fun hasSigningConfig(storePath: String?, storePass: String?, alias: String?, keyPass: String?): Boolean =
    storePath != null && storePass != null && alias != null && keyPass != null

fun gradleBooleanProperty(name: String): Boolean =
    providers.gradleProperty(name).orNull?.equals("true", ignoreCase = true) == true

/** Trimmed stdout of a git command, or null when git is missing or fails. */
fun gitOutput(vararg args: String): String? = runCatching {
    val result = providers.exec {
        commandLine("git", *args)
        workingDir = rootDir
        isIgnoreExitValue = true
    }
    result.standardOutput.asText.get().trim().takeIf { result.result.get().exitValue == 0 }
}.getOrNull()

fun shouldValidateNightlySigning(taskNames: List<String>): Boolean {
    if (taskNames.isEmpty()) {
        return true
    }
    val signingTaskHints = listOf(
        "assembleNightlyRelease",
        "bundleNightlyRelease",
        "packageNightlyRelease",
        "publishNightlyRelease",
        "installNightlyRelease",
        "assembleNightlyNoAccessibilityRelease",
        "bundleNightlyNoAccessibilityRelease",
        "packageNightlyNoAccessibilityRelease",
        "publishNightlyNoAccessibilityRelease",
        "installNightlyNoAccessibilityRelease"
    )
    return taskNames.any { task ->
        signingTaskHints.any { hint -> task.contains(hint, ignoreCase = true) }
    }
}

fun shouldValidateStableSigning(taskNames: List<String>): Boolean {
    if (taskNames.isEmpty()) {
        return true
    }
    val signingTaskHints = listOf(
        "assembleStableRelease",
        "bundleStableRelease",
        "packageStableRelease",
        "publishStableRelease",
        "installStableRelease",
        "assembleStableNoAccessibilityRelease",
        "bundleStableNoAccessibilityRelease",
        "packageStableNoAccessibilityRelease",
        "publishStableNoAccessibilityRelease",
        "installStableNoAccessibilityRelease"
    )
    return taskNames.any { task ->
        signingTaskHints.any { hint -> task.contains(hint, ignoreCase = true) }
    }
}

/**
 * Direct nightly release packages (GitHub pre-release, F-Droid nightly) must carry the typing-training
 * upload server, so that sharing is not silently missing from a public build. Debug, stable and Play
 * builds may omit it. Checked against the task graph, so `assemble` and `build` count too.
 */
val nightlyReleasePackagingTask = Regex("(assemble|bundle|package|install|publish)(Nightly|NightlyNoAccessibility)Release")

fun shouldValidatePlaySigning(taskNames: List<String>): Boolean =
    taskNames.any { task ->
        task.contains("PlayStableRelease", ignoreCase = true) ||
            task.contains("PlayNightlyRelease", ignoreCase = true)
    }

// Only opt-in test builds embed an LM. Local training folders must not change release artifacts.
val bundledLmDirProp = providers.gradleProperty("PLEKTRA_BUNDLED_LM_DIR").orNull
val bundledNightlyLmDir = if (!gradleBooleanProperty("PLEKTRA_FDROID_BUILD") && !bundledLmDirProp.isNullOrBlank()) {
    file(bundledLmDirProp)
} else {
    null
}
val hasBundledNightlyLm = bundledNightlyLmDir != null &&
    file("${bundledNightlyLmDir.path}/models/plektra_lm/tokenizer.json").isFile &&
    (file("${bundledNightlyLmDir.path}/models/plektra_lm")
        .listFiles { f -> f.isFile && f.name.endsWith(".onnx") }
        ?.isNotEmpty() == true)

// F-Droid's updater copies the build recipe unchanged between tags. The tagged
// source carries both versions, while explicit local/CI overrides take priority.
val isFdroidBuild = gradleBooleanProperty("PLEKTRA_FDROID_BUILD")
val releaseProperties = Properties().apply {
    if (isFdroidBuild) rootProject.file("gradle/release.properties").inputStream().use { load(it) }
}

fun releaseProperty(name: String): String? =
    providers.gradleProperty(name).orNull ?: releaseProperties.getProperty(name)

val nightlyVersionCode = releaseProperty("PLEKTRA_NIGHTLY_VERSION_CODE")?.toInt()
val nightlyVersionNameSuffix = releaseProperty("PLEKTRA_NIGHTLY_VERSION_SUFFIX") ?: "-nightly"

android {
    namespace = "rocks.pkb.plektra"
    compileSdk = 36

    val defaultVersionCode = 26090000
    val defaultVersionName = "26.09"
    val ciVersionCode = releaseProperty("PLEKTRA_VERSION_CODE")?.toInt()
    val ciVersionName = releaseProperty("PLEKTRA_VERSION_NAME")
    val isUnsignedReleaseBuild = gradleBooleanProperty("PLEKTRA_UNSIGNED_RELEASE_BUILD")
    val githubRepository = providers.gradleProperty("PLEKTRA_GITHUB_REPOSITORY")
        .orNull ?: "pkb-rocks/plektra"
    val typingTrainingUploadUrl = providers.gradleProperty("plektra.typingTrainingUploadUrl").orNull?.trim().orEmpty()
    if (typingTrainingUploadUrl.isNotEmpty() && !typingTrainingUploadUrl.matches(Regex("https://[^\\s\"\\\\]+"))) {
        throw GradleException("plektra.typingTrainingUploadUrl must be an https:// URL, got: $typingTrainingUploadUrl")
    }
    if (typingTrainingUploadUrl.isEmpty()) {
        gradle.taskGraph.whenReady {
            val packaging = allTasks.firstOrNull { it.project == project && nightlyReleasePackagingTask.matches(it.name) }
            if (packaging != null) {
                throw GradleException(
                    "${packaging.path} needs the typing-training upload server: pass " +
                        "-Pplektra.typingTrainingUploadUrl=https://plektra.pkb.rocks (see docs/typing-training.md)."
                )
            }
        }
    }
    if (!githubRepository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) {
        throw GradleException(
            "PLEKTRA_GITHUB_REPOSITORY must have the form owner/repository"
        )
    }

    defaultConfig {
        applicationId = "rocks.pkb.plektra"
        minSdk = 29
        targetSdk = 36
        versionCode = ciVersionCode ?: defaultVersionCode
        versionName = ciVersionName ?: defaultVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Default to arm64-v8a so direct APKs stay under 50 MB instead of shipping 4 ABIs of ONNX Runtime.
        // Override with -PPLEKTRA_ABI_FILTERS=x86_64 or arm64-v8a,armeabi-v7a,x86_64 when needed.
        val abiFiltersProp = providers.gradleProperty("PLEKTRA_ABI_FILTERS").orNull
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf("arm64-v8a")
        ndk {
            abiFilters += abiFiltersProp
        }
        buildConfigField("String", "GITHUB_REPOSITORY", "\"$githubRepository\"")
        buildConfigField("String", "APK_VARIANT", "\"full\"")
        buildConfigField("boolean", "ENABLE_ACCESSIBILITY_SERVICE", "true")
        // Build provenance for typing-training sessions. Overridable for builds outside a git checkout.
        val gitCommit = providers.gradleProperty("PLEKTRA_GIT_COMMIT").orNull
            ?: gitOutput("rev-parse", "HEAD").orEmpty()
        val gitDirty = providers.gradleProperty("PLEKTRA_GIT_DIRTY").orNull
            ?: gitOutput("status", "--porcelain")?.let { it.isNotEmpty().toString() }
            ?: "unknown"
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
        // "true", "false" or "unknown"; untracked files count as dirty.
        buildConfigField("String", "GIT_DIRTY", "\"$gitDirty\"")
        // Opt-in typing-training upload: sessions are end-to-end encrypted to this age recipient.
        buildConfigField("String", "TYPING_TRAINING_UPLOAD_URL", "\"$typingTrainingUploadUrl\"")
        buildConfigField(
            "String",
            "TYPING_TRAINING_AGE_RECIPIENT",
            "\"age12cagf6q6lgzaexquzkqmprtj8rkgsqkfp53jc5643tdy5q8aay4qj0w27s\""
        )
    }

    signingConfigs {
        create("release") {
            val storePath = signingProp("storeFile", "PLEKTRA_KEYSTORE_PATH")
            val storePass = signingProp("storePassword", "PLEKTRA_KEYSTORE_PASSWORD")
            val alias = signingProp("keyAlias", "PLEKTRA_KEY_ALIAS")
            val keyPass = signingProp("keyPassword", "PLEKTRA_KEY_PASSWORD")

            // Only configure signing if all credentials are provided
            if (hasSigningConfig(storePath, storePass, alias, keyPass)) {
                val resolvedStoreFile = resolveSigningStoreFile(storePath!!)
                storeFile = resolvedStoreFile
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
        create("nightly") {
            val storePath = signingProp("nightlyStoreFile", "PLEKTRA_NIGHTLY_KEYSTORE_PATH")
            val storePass = signingProp("nightlyStorePassword", "PLEKTRA_NIGHTLY_KEYSTORE_PASSWORD")
            val alias = signingProp("nightlyKeyAlias", "PLEKTRA_NIGHTLY_KEY_ALIAS")
            val keyPass = signingProp("nightlyKeyPassword", "PLEKTRA_NIGHTLY_KEY_PASSWORD")

            if (hasSigningConfig(storePath, storePass, alias, keyPass)) {
                val resolvedStoreFile = resolveSigningStoreFile(storePath!!)
                storeFile = resolvedStoreFile
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            }
        }

    }

    flavorDimensions += "channel"

    productFlavors {
        create("stable") {
            dimension = "channel"
            manifestPlaceholders["appLabel"] = "Plektra"
            manifestPlaceholders["imeLabel"] = "Plektra"
            manifestPlaceholders["accessibilityServiceLabel"] = "@string/hardware_filter_label"
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher"
            manifestPlaceholders["appRoundIcon"] = "@mipmap/ic_launcher_round"
            manifestPlaceholders["closedOrangeLauncherEnabled"] = "true"
            manifestPlaceholders["openOrangeLauncherEnabled"] = "false"
            manifestPlaceholders["closedBlueLauncherEnabled"] = "false"
            manifestPlaceholders["openBlueLauncherEnabled"] = "false"
            buildConfigField("String", "RELEASE_CHANNEL", "\"stable\"")
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"direct\"")
            buildConfigField("boolean", "IS_FDROID_BUILD", if (isFdroidBuild) "true" else "false")
            buildConfigField("boolean", "ENABLE_GITHUB_UPDATE_CHECKS", if (isFdroidBuild) "false" else "true")
            val storePath = signingProp("storeFile", "PLEKTRA_KEYSTORE_PATH")
            val storePass = signingProp("storePassword", "PLEKTRA_KEYSTORE_PASSWORD")
            val alias = signingProp("keyAlias", "PLEKTRA_KEY_ALIAS")
            val keyPass = signingProp("keyPassword", "PLEKTRA_KEY_PASSWORD")
            if (!isUnsignedReleaseBuild && hasSigningConfig(storePath, storePass, alias, keyPass)) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        create("stableNoAccessibility") {
            initWith(getByName("stable"))
            buildConfigField("String", "APK_VARIANT", "\"no-accessibility\"")
            buildConfigField("boolean", "ENABLE_ACCESSIBILITY_SERVICE", "false")
        }
        create("nightly") {
            dimension = "channel"
            applicationIdSuffix = ".nightly"
            if (nightlyVersionCode != null) {
                versionCode = nightlyVersionCode
            }
            versionNameSuffix = nightlyVersionNameSuffix
            manifestPlaceholders["appLabel"] = "Plektra Nightly"
            manifestPlaceholders["imeLabel"] = "Plektra Nightly"
            manifestPlaceholders["accessibilityServiceLabel"] = "@string/hardware_filter_label_nightly"
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher_nightly"
            manifestPlaceholders["appRoundIcon"] = "@mipmap/ic_launcher_nightly_round"
            manifestPlaceholders["closedOrangeLauncherEnabled"] = "false"
            manifestPlaceholders["openOrangeLauncherEnabled"] = "false"
            manifestPlaceholders["closedBlueLauncherEnabled"] = "true"
            manifestPlaceholders["openBlueLauncherEnabled"] = "false"
            buildConfigField("String", "RELEASE_CHANNEL", "\"nightly\"")
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"direct\"")
            buildConfigField("boolean", "IS_FDROID_BUILD", if (isFdroidBuild) "true" else "false")
            buildConfigField("boolean", "ENABLE_GITHUB_UPDATE_CHECKS", if (isFdroidBuild) "false" else "true")
            val storePath = signingProp("nightlyStoreFile", "PLEKTRA_NIGHTLY_KEYSTORE_PATH")
            val storePass = signingProp("nightlyStorePassword", "PLEKTRA_NIGHTLY_KEYSTORE_PASSWORD")
            val alias = signingProp("nightlyKeyAlias", "PLEKTRA_NIGHTLY_KEY_ALIAS")
            val keyPass = signingProp("nightlyKeyPassword", "PLEKTRA_NIGHTLY_KEY_PASSWORD")
            if (!isUnsignedReleaseBuild && hasSigningConfig(storePath, storePass, alias, keyPass)) {
                signingConfig = signingConfigs.getByName("nightly")
            }
        }
        create("nightlyNoAccessibility") {
            initWith(getByName("nightly"))
            buildConfigField("String", "APK_VARIANT", "\"no-accessibility\"")
            buildConfigField("boolean", "ENABLE_ACCESSIBILITY_SERVICE", "false")
        }
        create("playStable") {
            dimension = "channel"
            applicationIdSuffix = ".unsovereign"
            manifestPlaceholders["appLabel"] = "Plektra"
            manifestPlaceholders["imeLabel"] = "Plektra"
            manifestPlaceholders["accessibilityServiceLabel"] = "@string/hardware_filter_label"
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher"
            manifestPlaceholders["appRoundIcon"] = "@mipmap/ic_launcher_round"
            manifestPlaceholders["closedOrangeLauncherEnabled"] = "true"
            manifestPlaceholders["openOrangeLauncherEnabled"] = "false"
            manifestPlaceholders["closedBlueLauncherEnabled"] = "false"
            manifestPlaceholders["openBlueLauncherEnabled"] = "false"
            buildConfigField("String", "RELEASE_CHANNEL", "\"stable\"")
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"play\"")
            buildConfigField("String", "TYPING_TRAINING_UPLOAD_URL", "\"\"")
            buildConfigField("boolean", "IS_FDROID_BUILD", "false")
            buildConfigField("boolean", "ENABLE_GITHUB_UPDATE_CHECKS", "false")
        }
        create("playNightly") {
            dimension = "channel"
            applicationIdSuffix = ".unsovereign.nightly"
            if (nightlyVersionCode != null) {
                versionCode = nightlyVersionCode
            }
            versionNameSuffix = nightlyVersionNameSuffix
            manifestPlaceholders["appLabel"] = "Plektra Nightly"
            manifestPlaceholders["imeLabel"] = "Plektra Nightly"
            manifestPlaceholders["accessibilityServiceLabel"] = "@string/hardware_filter_label_nightly"
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher_nightly"
            manifestPlaceholders["appRoundIcon"] = "@mipmap/ic_launcher_nightly_round"
            manifestPlaceholders["closedOrangeLauncherEnabled"] = "false"
            manifestPlaceholders["openOrangeLauncherEnabled"] = "false"
            manifestPlaceholders["closedBlueLauncherEnabled"] = "true"
            manifestPlaceholders["openBlueLauncherEnabled"] = "false"
            buildConfigField("String", "RELEASE_CHANNEL", "\"nightly\"")
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"play\"")
            buildConfigField("String", "TYPING_TRAINING_UPLOAD_URL", "\"\"")
            buildConfigField("boolean", "IS_FDROID_BUILD", "false")
            buildConfigField("boolean", "ENABLE_GITHUB_UPDATE_CHECKS", "false")
        }
    }

    buildTypes {
        release {
            // BuildConfig already records the revision. AGP embeds a different VCS
            // report in a source archive than in F-Droid's Git checkout.
            vcsInfo.include = false
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Disable lint for release to avoid file lock issues
            isDebuggable = false
        }
    }
    
    // Validate signing config only when building release
    tasks.whenTaskAdded {
        if (!isFdroidBuild && (
                name.equals("preStableReleaseBuild", ignoreCase = true) ||
                name.equals("preStableNoAccessibilityReleaseBuild", ignoreCase = true)
            )) {
            doFirst {
                if (isUnsignedReleaseBuild) {
                    logger.lifecycle("Building an unsigned stable release for separate PIV signing.")
                    return@doFirst
                }
                if (!shouldValidateStableSigning(gradle.startParameter.taskNames)) {
                    logger.lifecycle("Skipping stable signing validation for non-packaging task(s): ${gradle.startParameter.taskNames}")
                    return@doFirst
                }
                val storePath = signingProp("storeFile", "PLEKTRA_KEYSTORE_PATH")
                val storePass = signingProp("storePassword", "PLEKTRA_KEYSTORE_PASSWORD")
                val alias = signingProp("keyAlias", "PLEKTRA_KEY_ALIAS")
                val keyPass = signingProp("keyPassword", "PLEKTRA_KEY_PASSWORD")

                if (!hasSigningConfig(storePath, storePass, alias, keyPass)) {
                    throw GradleException(
                        "Missing signing config for release build. Define storeFile, storePassword, keyAlias e keyPassword in " +
                            "keystore.properties (non tracciato) o nelle variabili d'ambiente PLEKTRA_KEYSTORE_PATH, " +
                            "PLEKTRA_KEYSTORE_PASSWORD, PLEKTRA_KEY_ALIAS, PLEKTRA_KEY_PASSWORD. " +
                            "Use -PPLEKTRA_FDROID_BUILD=true only for the unsigned stable F-Droid release path."
                    )
                }
            }
        }
        if (
            name.equals("preNightlyReleaseBuild", ignoreCase = true) ||
            name.equals("preNightlyNoAccessibilityReleaseBuild", ignoreCase = true)
        ) {
            doFirst {
                if (isUnsignedReleaseBuild) {
                    logger.lifecycle("Building an unsigned nightly release for separate PIV signing.")
                    return@doFirst
                }
                if (!shouldValidateNightlySigning(gradle.startParameter.taskNames)) {
                    logger.lifecycle("Skipping nightly signing validation for non-packaging task(s): ${gradle.startParameter.taskNames}")
                    return@doFirst
                }
                val storePath = signingProp("nightlyStoreFile", "PLEKTRA_NIGHTLY_KEYSTORE_PATH")
                val storePass = signingProp("nightlyStorePassword", "PLEKTRA_NIGHTLY_KEYSTORE_PASSWORD")
                val alias = signingProp("nightlyKeyAlias", "PLEKTRA_NIGHTLY_KEY_ALIAS")
                val keyPass = signingProp("nightlyKeyPassword", "PLEKTRA_NIGHTLY_KEY_PASSWORD")

                if (!hasSigningConfig(storePath, storePass, alias, keyPass)) {
                    throw GradleException(
                        "Missing signing config for nightly build. Define nightlyStoreFile, nightlyStorePassword, nightlyKeyAlias e nightlyKeyPassword in " +
                            "keystore.properties (non tracciato) o nelle variabili d'ambiente PLEKTRA_NIGHTLY_KEYSTORE_PATH, " +
                            "PLEKTRA_NIGHTLY_KEYSTORE_PASSWORD, PLEKTRA_NIGHTLY_KEY_ALIAS, PLEKTRA_NIGHTLY_KEY_PASSWORD."
                    )
                }
            }
        }
        if (
            name.equals("prePlayStableReleaseBuild", ignoreCase = true) ||
            name.equals("prePlayNightlyReleaseBuild", ignoreCase = true)
        ) {
            doFirst {
                if (isUnsignedReleaseBuild) {
                    logger.lifecycle("Building an unsigned Play bundle for separate PIV signing.")
                    return@doFirst
                }
                if (!shouldValidatePlaySigning(gradle.startParameter.taskNames)) return@doFirst
                throw GradleException(
                    "Play bundles use separate hardware-backed upload keys. " +
                        "Build with scripts/build-play-bundle-unsigned.sh, then sign with scripts/sign-play-bundle-piv.py."
                )
            }
        }
    }
    
    androidResources {
        // The emoji font stays uncompressed so Android can map it instead of copying 11 MB.
        noCompress += "ttf"
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
        buildConfig = true
        // the Shizuku UserService interface (src/main/aidl).
        aidl = true
    }

    if (hasBundledNightlyLm && bundledNightlyLmDir != null) {
        logger.lifecycle("Bundling Nightly ONNX base LM assets from: ${bundledNightlyLmDir.path}")
        sourceSets {
            getByName("nightly").assets.srcDir(bundledNightlyLmDir)
            getByName("nightlyNoAccessibility").assets.srcDir(bundledNightlyLmDir)
            getByName("playNightly").assets.srcDir(bundledNightlyLmDir)
        }
    }

    packaging {
        resources {
            // BouncyCastle (bcpkix/bcutil/bcprov) and jspecify ship duplicate OSGI metadata.
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            excludes += "META-INF/versions/**/OSGI-INF/**"
        }
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Gradle's 512 MB default runs out on the full Robolectric suite (OutOfMemoryError mid-run).
            it.maxHeapSize = "2g"
            // In the full suite, shared Robolectric state can prevent later Compose tests from reaching idle.
            it.forkEvery = 24
            it.inputs.property("requireAgeCli", providers.environmentVariable("PLEKTRA_REQUIRE_AGE_CLI").orElse("false"))
            // A new or changed acceptance bundle must invalidate cached JVM results.
            providers.environmentVariable("PLEKTRA_LM_BUNDLES_DIR").orNull?.let { dir ->
                it.inputs.files(fileTree(dir) { include("plektra_lm_*.zip", "*.sha256") })
                it.inputs.files(rootProject.fileTree("build/qa/lm/models/plektra_lm"))
                it.environment("PLEKTRA_LM_BUNDLES_DIR", file(dir).absolutePath)
            }
            // Load instrumentation at startup instead of relying on OS/JDK self-attach support.
            it.jvmArgumentProviders.add(objects.newInstance<MockitoInstrumentationArguments>().apply {
                agent.from(mockitoInstrumentation.filter { file -> file.name.startsWith("byte-buddy-agent-") })
            })
            // Serve Robolectric's preinstrumented android-all jars from Gradle's dependency cache so test JVMs stay offline.
            it.jvmArgumentProviders.add(objects.newInstance<RobolectricOfflineArguments>().apply {
                runtimeDir.fileProvider(prepareRobolectricRuntime.map { task -> task.destinationDir })
            })
        }
    }
}

// JDK distributions can use different DEFLATE implementations for identical assets.
// Never reuse compressed release bytes produced by another toolchain.
tasks.configureEach {
    if (name.startsWith("compress") && name.endsWith("ReleaseAssets")) {
        inputs.property("zipRuntime", System.getProperty("java.runtime.version"))
        inputs.property("zipVendor", System.getProperty("java.vendor"))
    }
    if (name == "minifyPlayStableReleaseWithR8" || name == "minifyPlayNightlyReleaseWithR8") {
        // AGP copies this report into the AAB as BUNDLE-METADATA/com.android.tools/r8.json.
        // Keep the tool version, options, statistics and DEX checksums, but omit host metrics.
        doLast {
            val report = outputs.files.single { it.name == "r8-metadata.dat" }
            val metadata = JsonSlurper().parse(report) as MutableMap<*, *>
            val metrics = metadata["compilation"] as? MutableMap<*, *> ?: return@doLast
            metrics.remove("buildTimeNs")
            metrics.remove("numberOfThreads")
            if (metrics.isEmpty()) metadata.remove("compilation")
            report.writeText(JsonOutput.toJson(metadata))
        }
    }
}

// Release packages carry their runtime dependencies and bundled third-party assets.
listOf("stable", "stableNoAccessibility", "nightly", "nightlyNoAccessibility", "playStable", "playNightly").forEach { flavor ->
    val nightlyFlavor = flavor.startsWith("nightly", ignoreCase = true) || flavor == "playNightly"
    val flavorTitle = flavor.replaceFirstChar { it.uppercase() }
    val sbomAssets = layout.buildDirectory.dir("generated/sbom/${flavor}Release/assets")
    val runtimeClasspath = provider { configurations.getByName("${flavor}ReleaseRuntimeClasspath") }
    tasks.register<GenerateReleaseSbom>("generate${flavorTitle}ReleaseSbom") {
        outputDirectory.set(sbomAssets)
        inputs.files(runtimeClasspath)
        val releaseVersionName = (android.defaultConfig.versionName ?: "unknown") +
            if (nightlyFlavor) nightlyVersionNameSuffix else ""
        val releaseVersionCode = if (nightlyFlavor) {
            nightlyVersionCode ?: android.defaultConfig.versionCode ?: 0
        } else android.defaultConfig.versionCode ?: 0
        inputs.property("versionName", releaseVersionName)
        inputs.property("versionCode", releaseVersionCode)
        inputs.property("bundledLanguageModel", nightlyFlavor && hasBundledNightlyLm)
        doLast {
            val versionName = releaseVersionName
            val appRef = "pkg:generic/plektra${if (nightlyFlavor) "-nightly" else ""}@$versionName"
            val libraries = runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts
                .map { artifact ->
                    val id = artifact.moduleVersion.id
                    linkedMapOf<String, Any>(
                        "type" to "library",
                        "group" to id.group,
                        "name" to id.name,
                        "version" to id.version,
                        "bom-ref" to "pkg:maven/${id.group}/${id.name}@${id.version}",
                        "purl" to "pkg:maven/${id.group}/${id.name}@${id.version}"
                    )
                }
                .distinctBy { it["bom-ref"] }
                .sortedBy { it["bom-ref"].toString() }
            fun bundled(name: String, ref: String, source: String, license: String) =
                linkedMapOf<String, Any>(
                    "type" to "data",
                    "name" to name,
                    "bom-ref" to ref,
                    "externalReferences" to listOf(mapOf("type" to "website", "url" to source)),
                    "licenses" to listOf(mapOf("license" to mapOf("id" to license)))
                )
            val bundledAssets = listOf(
                bundled("AOSP LatinIME-derived visuals", "vendored:aosp-latinime:127336e9f29d69607eab55982324b210279ae8c5", "https://android.googlesource.com/platform/packages/inputmethods/LatinIME", "Apache-2.0"),
                bundled("Google Material Symbols / Material Icons artwork", "vendored:material-icons", "https://github.com/google/material-design-icons", "Apache-2.0"),
                bundled("OpenGameArt keyboard soundpack", "vendored:opengameart-keyboard-soundpack", "https://opengameart.org/content/keyboard-soundpack-1-typing-and-single-keystrokes", "CC0-1.0"),
                bundled("OpenGameArt typewriter sounds", "vendored:opengameart-typewriter-sounds", "https://opengameart.org/content/typewriter-sounds", "CC0-1.0"),
                bundled("OpenGameArt mechanical sounds", "vendored:opengameart-mechanical-sounds", "https://opengameart.org/content/mechanical-sounds", "CC0-1.0"),
                bundled("Unicode CLDR emoji annotations", "vendored:unicode-cldr-annotations:49.0.0", "https://github.com/unicode-org/cldr-json", "Unicode-3.0"),
                bundled("Unicode Emoji and Character Database data", "vendored:unicode-ucd-emoji:18.0", "https://www.unicode.org/Public/18.0.0/", "Unicode-3.0"),
                bundled("Noto Color Emoji font", "vendored:noto-emoji:v2026-09-24-unicode18_0", "https://github.com/googlefonts/noto-emoji", "OFL-1.1"),
                bundled("Flux Keyboard kaomoji collection", "vendored:flux-keyboard-kaomoji:2.0.0", "https://github.com/Flux-Sniffer-Mods/Flux-Keyboard", "GPL-3.0-or-later"),
                bundled("LatinIME word lists (DE, EN, IT)", "vendored:aosp-latinime-wordlists:127336e9f29d69607eab55982324b210279ae8c5", "https://android.googlesource.com/platform/packages/inputmethods/LatinIME", "Apache-2.0"),
                bundled("FrequencyWords German rank data", "vendored:frequencywords:de-2018", "https://github.com/hermitdave/FrequencyWords", "CC-BY-SA-4.0"),
                bundled("Shizuku wireless-ADB sources and libadb.so", "vendored:shizuku-wireless-adb", "https://github.com/RikkaApps/Shizuku", "Apache-2.0")
            ) + if (nightlyFlavor && hasBundledNightlyLm) {
                listOf(
                    bundled("Plektra Base Neural Language Model (R05a DE+EN 27M INT8)", "plektra:lm:r05a-de-en-27m-int8", "https://github.com/pkb-rocks/plektra", "GPL-3.0-only"),
                    bundled("Tatoeba Corpus (DE+EN training data for R05a)", "upstream:tatoeba-corpus", "https://tatoeba.org/", "CC-BY-2.0")
                )
            } else {
                emptyList()
            }
            val components = libraries + bundledAssets
            val bom = linkedMapOf<String, Any>(
                "bomFormat" to "CycloneDX",
                "specVersion" to "1.6",
                "version" to 1,
                "metadata" to mapOf("component" to mapOf(
                    "type" to "application",
                    "name" to if (nightlyFlavor) "Plektra Nightly" else "Plektra",
                    "version" to versionName,
                    "bom-ref" to appRef,
                    "purl" to appRef,
                    "properties" to listOf(mapOf(
                        "name" to "android:versionCode",
                        "value" to releaseVersionCode.toString()
                    ))
                )),
                "components" to components,
                "dependencies" to listOf(mapOf(
                    "ref" to appRef,
                    "dependsOn" to components.map { it["bom-ref"] }
                ))
            )
            outputDirectory.get().file("plektra-sbom.cdx.json").asFile.apply {
                parentFile.mkdirs()
                writeText(JsonOutput.prettyPrint(JsonOutput.toJson(bom)) + "\n")
            }
        }
    }
}

// Debug builds without explicit version properties take their version from the UTC build time, as
// scripts/nightly-version.sh does: CalVer YY.MM and, for Nightly packages, the epoch seconds as version code
// with a -nightly.DD.HHmmssZ suffix. They therefore install over older Nightlies and name the current month.
val debugBuildTime: ZonedDateTime = ZonedDateTime.now(ZoneOffset.UTC).withNano(0)
val explicitDebugVersion = providers.gradleProperty("PLEKTRA_VERSION_NAME").isPresent ||
    providers.gradleProperty("PLEKTRA_NIGHTLY_VERSION_CODE").isPresent
androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    if (explicitDebugVersion) return@onVariants
    val flavor = variant.flavorName.orEmpty()
    val nightly = flavor.startsWith("nightly") || flavor == "playNightly"
    val baseVersion = debugBuildTime.format(DateTimeFormatter.ofPattern("yy.MM"))
    val nightlySuffix = providers.gradleProperty("PLEKTRA_NIGHTLY_VERSION_SUFFIX").orNull
        ?: ("-nightly." + debugBuildTime.format(DateTimeFormatter.ofPattern("dd.HHmmss")) + "Z")
    variant.outputs.forEach { output ->
        output.versionName.set(if (nightly) baseVersion + nightlySuffix else baseVersion)
        if (nightly) output.versionCode.set(debugBuildTime.toEpochSecond().toInt())
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    val title = variant.name.replaceFirstChar { it.uppercase() }
    variant.sources.assets?.addGeneratedSourceDirectory(
        tasks.named<GenerateReleaseSbom>("generate${title}Sbom"),
        GenerateReleaseSbom::outputDirectory
    )
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation("androidx.window:window:1.5.1")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-tasklist:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.squareup.okhttp3:okhttp:4.11.0")
    // X25519 for age-format encryption of shared typing-training sessions (minSdk < 33 lacks XDH)
    implementation("com.google.crypto.tink:tink-android:1.13.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // RecyclerView per performance ottimali nella griglia emoji
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // Emoji2 per supporto emoji future-proof
    implementation("androidx.emoji2:emoji2:1.4.0")
    implementation("androidx.emoji2:emoji2-views:1.4.0")
    implementation("androidx.emoji2:emoji2-views-helper:1.4.0")
    // Kotlinx Serialization for dictionary optimization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-cbor:1.6.3")
    // On-device inference uses optional language packs.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.0")
    // Shizuku for ADB shell access
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Embedded wireless-ADB broker (vendored moe.shizuku.manager.adb). BouncyCastle only builds test
    // certificates now: the ADB key and its certificate come from AndroidKeyStore.
    testImplementation("org.bouncycastle:bcpkix-jdk18on:1.80")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.9.2")
    testImplementation(libs.junit)
    // Desktop JVM ONNX Runtime for host unit tests & real Kotlin ONNX benchmarks
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.23.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.11.0")
    testImplementation(libs.robolectric)
    testImplementation("org.mockito:mockito-core:$mockitoVersion")
    // Debug unit tests drive real Compose settings screens under Robolectric (ComponentActivity comes from ui-test-manifest).
    testDebugImplementation(platform(libs.androidx.compose.bom))
    testDebugImplementation(libs.androidx.ui.test.junit4)
    // Resolve the agent from Mockito's own dependency graph to keep both versions aligned.
    add(mockitoInstrumentation.name, "org.mockito:mockito-core:$mockitoVersion")
    // Pre-resolve the exact Robolectric preinstrumented android-all jars used by @Config(sdk = [29..34]).
    add(robolectricRuntimeConfigurations.getValue(29).name, libs.robolectric.android.all.sdk29)
    add(robolectricRuntimeConfigurations.getValue(30).name, libs.robolectric.android.all.sdk30)
    add(robolectricRuntimeConfigurations.getValue(31).name, libs.robolectric.android.all.sdk31)
    add(robolectricRuntimeConfigurations.getValue(32).name, libs.robolectric.android.all.sdk32)
    add(robolectricRuntimeConfigurations.getValue(33).name, libs.robolectric.android.all.sdk33)
    add(robolectricRuntimeConfigurations.getValue(34).name, libs.robolectric.android.all.sdk34)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
