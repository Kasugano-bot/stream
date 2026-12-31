import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val customBuildDir = providers.gradleProperty("pureStreamBuildDir").orNull?.trim()
if (!customBuildDir.isNullOrEmpty()) {
    layout.buildDirectory.set(file(customBuildDir))
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

val formalSigningRequired = providers.gradleProperty("pureStreamRequireReleaseSigning").orNull == "true"
val releaseStorePath = System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("storeFile")
val releaseStoreFile = releaseStorePath?.takeIf { it.isNotBlank() }?.let { path ->
    // Both local-ci and Gradle prefer the repository root and support the original app-relative form.
    val rootFile = rootProject.file(path)
    val appFile = file(path)
    check(!rootFile.isFile || !appFile.isFile || rootFile.canonicalFile == appFile.canonicalFile) {
        "签名文件路径同时指向两个不同文件，请使用绝对路径"
    }
    rootFile.takeIf { it.isFile } ?: appFile.takeIf { it.isFile }
}
check(!formalSigningRequired || releaseStoreFile != null) { "正式签名文件不可用，已停止构建" }
val requestedVersionCode = providers.gradleProperty("appVersionCode").orNull?.let {
    requireNotNull(it.toIntOrNull()?.takeIf { n -> n in 1..2_100_000_000 }) { "appVersionCode 无效" }
}
// All clients share a stable tag and build number. The suite checks both Android variants.
val tvVersionCode = 153
val tvVersionName = "1.5.0"

android {
    namespace = "io.github.kasuganobot.stream"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "37.0.0"
    // The region table already compresses each block separately for random access.
    androidResources.noCompress += "psip"

    defaultConfig {
        applicationId = "io.github.kasuganobot.stream"
        minSdk = 28
        targetSdk = 37
        versionCode = requestedVersionCode ?: 153
        versionName = (project.findProperty("appVersionName") as? String) ?: "1.5.0"

        buildConfigField("String", "GITHUB_OWNER", "\"Kasugano-bot\"")
        buildConfigField("String", "GITHUB_REPO", "\"stream\"")

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    flavorDimensions += "device"
    productFlavors {
        create("phone") {
            dimension = "device"
            isDefault = true
            proguardFile("proguard-phone.pro")
            buildConfigField("boolean", "IS_TV", "false")
        }
        create("tv") {
            dimension = "device"
            applicationIdSuffix = ".tv"
            versionCode = requestedVersionCode ?: tvVersionCode
            versionName = (project.findProperty("appVersionName") as? String) ?: tvVersionName
            minSdk = 23
            targetSdk = 33
            buildConfigField("boolean", "IS_TV", "true")
        }
    }

    signingConfigs {
        create("release") {
            if (releaseStoreFile != null) {
                storeFile = releaseStoreFile
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                    ?: keystoreProps.getProperty("storePassword")
                keyAlias = System.getenv("KEY_ALIAS")
                    ?: keystoreProps.getProperty("keyAlias")
                keyPassword = System.getenv("KEY_PASSWORD")
                    ?: keystoreProps.getProperty("keyPassword")
                // Only the TV variant needs a legacy JAR signature for Android 6.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val relSign = signingConfigs.getByName("release")
            signingConfig = if (relSign.storeFile != null) {
                relSign
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
            freeCompilerArgs.addAll(
                "-opt-in=androidx.compose.animation.ExperimentalSharedTransitionApi",
                "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi"
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    dependenciesInfo {
        // PureStream distributes open-source reproducible APKs via GitHub Releases; omit proprietary Play blob.
        includeInApk = false
        includeInBundle = false
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        disable += setOf("GradleDependency", "NewerVersionAvailable")
    }

    packaging {
        jniLibs {
            // The phone APK loads page-aligned libraries in place.
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "/META-INF/**/LICENSE*",
                "META-INF/**/LICENSE*",
                "/META-INF/**/NOTICE*",
                "META-INF/**/NOTICE*",
                "/META-INF/*.version",
                "META-INF/*.version",
                "/META-INF/version-control-info.textproto",
                "META-INF/version-control-info.textproto",
                "/DebugProbesKt.bin",
                "DebugProbesKt.bin",
                "/kotlin-tooling-metadata.json",
                "kotlin-tooling-metadata.json",
                "/kotlin/**",
                "kotlin/**",
                "META-INF/com.android.tools/**"
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Track the external shell tested by LocalCiScriptTest and keep the two
// Android backup exports independent, even with a custom build directory.
val requireFreshTests = providers.environmentVariable("PURESTREAM_SUITE_CI").orNull == "1"
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.file(rootProject.file("scripts/local-ci.sh"))
    val backup = layout.buildDirectory.file("interop/$name/Android.json")
    outputs.file(backup)
    systemProperty("purestream.interop.output", backup.get().asFile.absolutePath)
    if (requireFreshTests) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Includes live platform probes") { true }
    }
}

// Material 3 Expressive is used only by the phone UI.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if (name.startsWith("compilePhone")) {
        compilerOptions.optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3Api",
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi"
        )
    }
}

androidComponents {
    onVariants(selector().withFlavor("device" to "tv")) { variant ->
        variant.signingConfig?.enableV1Signing?.set(true)
        // Keep all ABIs in one small download. PackageManager extracts the device's two libraries.
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
        variant.packaging.jniLibs.useLegacyPackagingFromBundle.set(true)
        // Keep default strings and the Chinese/English library translations on all TV devices.
        variant.androidResources.localeFilters.addAll(listOf("zh", "en"))
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    add("phoneImplementation", platform(libs.androidx.compose.bom))
    add("tvImplementation", platform(libs.tv.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    add("phoneImplementation", libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material.icons.extended)
    add("phoneImplementation", libs.androidx.compose.material3)
    add("phoneImplementation", libs.androidx.compose.material3.adaptive.navigation.suite)

    add("phoneImplementation", libs.androidx.navigation.compose)
    add("phoneImplementation", libs.androidx.datastore.preferences)
    add("tvImplementation", libs.tv.datastore.preferences)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.common)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    add("phoneImplementation", libs.coil.compose)
    add("tvImplementation", libs.tv.coil.compose)
    add("phoneImplementation", libs.coil.network.okhttp)
    add("tvImplementation", libs.tv.coil.network.okhttp)

    implementation(libs.brotli.dec)
    implementation(libs.zxing.core)

    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
