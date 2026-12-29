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
// The TV package has its own upgrade sequence. local-ci.sh reads the same defaults.
val tvVersionCode = 151
val tvVersionName = "1.5.0-tv.1"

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
        versionCode = requestedVersionCode ?: 150
        versionName = (project.findProperty("appVersionName") as? String) ?: "1.4.10"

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
            buildConfigField("boolean", "IS_TV", "false")
        }
        create("tv") {
            dimension = "device"
            applicationIdSuffix = ".tv"
            versionCode = requestedVersionCode ?: tvVersionCode
            versionName = (project.findProperty("appVersionName") as? String) ?: tvVersionName
            // Lowest API supported by the shared Compose and image loading dependencies.
            minSdk = 24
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
                // Both variants support v2. Android 9+ also verifies v3.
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
                "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
                "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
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
            // Android 17 16 KB page size compliance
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

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)

    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.common)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    implementation(libs.brotli.dec)
    implementation(libs.zxing.core)

    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
