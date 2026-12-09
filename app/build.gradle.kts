/*
 * Copyright (C) 2022-2025 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import java.util.Properties
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.agp.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.plugin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.mikepenz.aboutlibraries)
    alias(libs.plugins.kotest)
}

val projectMinSdk: String by project
val projectTargetSdk: String by project
val projectCompileSdk: String by project
val projectVersionCode: String by project
val projectVersionName: String by project
// [swipe-neural] one APK per ABI (as F-Droid recommends): -PtargetAbi=<abi> builds and packages only that ABI and
// puts its digit at the end of the version code (10 * projectVersionCode + digit). Without it, a universal APK
// with digit 0 is built, which ships ONNX Runtime for arm64 only (see packaging below).
val targetAbi: String? = (findProperty("targetAbi") as String?)?.takeIf { it.isNotBlank() }
val abiVersionDigit = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2, "x86" to 3, "x86_64" to 4)
val versionCodeAbiDigit = targetAbi?.let { abiVersionDigit[it] ?: error("unknown targetAbi '$it', use one of ${abiVersionDigit.keys}") } ?: 0
val projectVersionNameSuffix = projectVersionName.substringAfter("-", "").let { suffix ->
    if (suffix.isNotEmpty()) {
        "-$suffix"
    } else {
        suffix
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        freeCompilerArgs.set(listOf(
            "-opt-in=kotlin.contracts.ExperimentalContracts",
            "-jvm-default=enable",
            "-Xwhen-guards",
            "-Xexplicit-backing-fields",
            "-Xcontext-parameters",
            "-XXLanguage:+LocalTypeAliases",
        ))
    }
}

android {
    namespace = "dev.patrickgold.florisboard"
    compileSdk = projectCompileSdk.toInt()
    buildToolsVersion = tools.versions.buildTools.get()
    ndkVersion = tools.versions.ndk.get()

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    ksp {
        arg("room.schemaLocation", "$projectDir/schemas")
        arg("room.incremental", "true")
        arg("room.expandProjection", "true")
    }

    defaultConfig {
        applicationId = "de.tomthe.wishboard" // [swipe-neural] WishBoard, a fork: its own app id; each edition below sets its own
        minSdk = projectMinSdk.toInt()
        targetSdk = projectTargetSdk.toInt()
        versionCode = projectVersionCode.toInt() * 10 + versionCodeAbiDigit // [swipe-neural]
        versionName = projectVersionName.substringBefore("-")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        if (targetAbi != null) {
            ndk { abiFilters += targetAbi } // [swipe-neural]
        }

        buildConfigField("String", "BUILD_COMMIT_HASH", "\"${getGitCommitHash().get()}\"")
        buildConfigField("String", "FLADDONS_API_VERSION", "\"v~draft2\"")
        buildConfigField("String", "FLADDONS_STORE_URL", "\"beta.addons.florisboard.org\"")
        // [swipe-neural] true in editions whose decoder only knows one language and layout (German QWERTZ)
        buildConfigField("boolean", "LANGUAGE_LOCKED", "false")

        sourceSets {
            maybeCreate("main").apply {
                assets {
                    srcDirs("src/main/assets")
                }
                java {
                    srcDirs("src/main/kotlin")
                }
            }
        }
    }

    // [swipe-neural] WishBoard editions. Each is its own app (app id, name), built from the same code:
    //   german: the German decoder model is inside the APK (src/german/assets), no internet permission.
    // Edition-specific code, resources, assets and manifest entries go into src/<edition>/.
    // The app name is set per edition and build type in androidComponents below.
    flavorDimensions += "edition"
    productFlavors {
        create("german") {
            dimension = "edition"
            applicationId = "de.tomthe.wishboard.german"
            buildConfigField("boolean", "LANGUAGE_LOCKED", "true")
        }
    }

    bundle {
        language {
            // We disable language split because FlorisBoard does not use
            // runtime Google Play Service APIs and thus cannot dynamically
            // request to download the language resources for a specific locale.
            enableSplit = false
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    // [swipe-neural] release signing, only when a signing file is configured: the Gradle property
    // wishboardSigningFile (e.g. in ~/.gradle/gradle.properties, outside the repo) or the environment variable
    // WISHBOARD_SIGNING_FILE names a properties file with storeFile, storePassword, keyAlias and keyPassword.
    // Without it release APKs stay unsigned (as F-Droid builds them).
    val signingFile = ((findProperty("wishboardSigningFile") as String?) ?: System.getenv("WISHBOARD_SIGNING_FILE"))
        ?.takeIf { it.isNotBlank() }?.let { file(it) }
    if (signingFile != null) {
        require(signingFile.isFile) { "signing file not found: $signingFile" }
        val sp = Properties().apply { signingFile.inputStream().use { load(it) } }
        signingConfigs {
            create("release") {
                storeFile = file(sp.getProperty("storeFile"))
                storePassword = sp.getProperty("storePassword")
                keyAlias = sp.getProperty("keyAlias")
                keyPassword = sp.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        named("debug") {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug+${getGitCommitHash(short = true).get()}"

            // [swipe-neural] not debuggable: ART runs debuggable apps much slower, and the swipe search is Kotlin
            // (on a phone ~250 ms per swipe debuggable). Nobody attaches a debugger here; set true when needed.
            isDebuggable = false
            isJniDebuggable = false

            resValue("mipmap", "floris_app_icon", "@mipmap/ic_app_icon_debug")
            resValue("mipmap", "floris_app_icon_round", "@mipmap/ic_app_icon_debug_round")
            resValue("drawable", "floris_app_icon_foreground", "@drawable/ic_app_icon_debug_foreground")
        }

        create("beta") {
            applicationIdSuffix = ".beta"
            versionNameSuffix = projectVersionNameSuffix

            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            isMinifyEnabled = true
            isShrinkResources = true

            resValue("mipmap", "floris_app_icon", "@mipmap/ic_app_icon_beta")
            resValue("mipmap", "floris_app_icon_round", "@mipmap/ic_app_icon_beta_round")
            resValue("drawable", "floris_app_icon_foreground", "@drawable/ic_app_icon_beta_foreground")
        }

        named("release") {
            versionNameSuffix = projectVersionNameSuffix
            signingConfigs.findByName("release")?.let { signingConfig = it } // [swipe-neural]

            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            isMinifyEnabled = true
            isShrinkResources = true

            resValue("mipmap", "floris_app_icon", "@mipmap/ic_app_icon_stable")
            resValue("mipmap", "floris_app_icon_round", "@mipmap/ic_app_icon_stable_round")
            resValue("drawable", "floris_app_icon_foreground", "@drawable/ic_app_icon_stable_foreground")
        }

        create("benchmark") {
            initWith(getByName("release"))

            applicationIdSuffix = ".bench"
            versionNameSuffix = "-bench+${getGitCommitHash(short = true).get()}"

            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")

        }
    }

    aboutLibraries {
        collect {
            configPath = file("src/main/config")
        }
    }

    packaging {
        jniLibs {
            // [swipe-neural] store native libraries compressed: ONNX Runtime shrinks from 33 MB to 12 MB in the APK
            // (Android unpacks it at install time)
            useLegacyPackaging = true
            // [swipe-neural] a universal APK (no targetAbi) ships ONNX Runtime for arm64 only, to stay small; on
            // other CPUs the swipe model then fails to load and FlorisBoard's own glide typing is used. The
            // per-ABI APKs (-PtargetAbi=...) contain ONNX Runtime for their own ABI.
            if (targetAbi == null) {
                excludes += listOf("lib/x86/libonnxruntime*.so", "lib/x86_64/libonnxruntime*.so", "lib/armeabi-v7a/libonnxruntime*.so")
            }
        }
    }

    lint {
        baseline = file("lint.xml")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
        unitTests.all {
            it.useJUnitPlatform()
        }
    }
}

// [swipe-neural] app name = edition name + build type ("WishBoard-German", "WishBoard-German Debug", ...)
androidComponents {
    onVariants { variant ->
        val edition = when (variant.flavorName) {
            "german" -> "WishBoard-German"
            else -> error("no app name for edition ${variant.flavorName}")
        }
        val suffix = when (variant.buildType) {
            "debug" -> " Debug"
            "beta" -> " Beta"
            "benchmark" -> " Bench"
            else -> ""
        }
        variant.resValues.put(
            variant.makeResValueKey("string", "floris_app_name"),
            com.android.build.api.variant.ResValue(edition + suffix, null),
        )
    }
}

tasks.withType<Test> {
    testLogging {
        events = setOf(TestLogEvent.FAILED, TestLogEvent.PASSED, TestLogEvent.SKIPPED)
    }
    useJUnitPlatform()
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    // testImplementation(composeBom)
    // androidTestImplementation(composeBom)

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.autofill)
    implementation(libs.androidx.collection.ktx)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime.livedata)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.emoji2)
    implementation(libs.androidx.emoji2.views)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.profileinstaller)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.window.core)
    implementation(libs.cache4k)
    implementation(libs.kotlin.reflect)
    implementation(libs.kotlinx.coroutines)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.mikepenz.aboutlibraries.core)
    implementation(libs.mikepenz.aboutlibraries.compose)
    implementation(libs.patrickgold.compose.tooltip)
    implementation(libs.patrickgold.jetpref.datastore.model)
    ksp(libs.patrickgold.jetpref.datastore.model.processor)
    implementation(libs.patrickgold.jetpref.datastore.ui)
    implementation(libs.patrickgold.jetpref.material.ui)

    implementation(projects.lib.android)
    implementation(projects.lib.color)
    implementation(projects.lib.compose)
    implementation(projects.lib.kotlin)
    implementation(projects.lib.native)
    implementation(projects.lib.snygg)

    // [swipe-neural] ONNX Runtime runs the swipe encoder and the language model; the desktop build is for unit tests
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.30.0")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.30.0")

    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotest.property)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    androidTestImplementation(libs.androidx.test.ext)
    androidTestImplementation(libs.androidx.test.espresso.core)
}

fun getGitCommitHash(short: Boolean = false): Provider<String> {
    if (!File(".git").exists()) {
        return providers.provider { "null" }
    }

    val execProvider = providers.exec {
        if (short) {
            commandLine("git", "rev-parse", "--short", "HEAD")
        } else {
            commandLine("git", "rev-parse", "HEAD")
        }
    }
    return execProvider.standardOutput.asText.map { it.trim() }
}
