plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.github.trespssr.vagwine"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.trespssr.vagwine"
        minSdk = 26
        // targetSdk 28 allows execve() from writable app data / nativeLibraryDir without W^X EACCES.
        @Suppress("ExpiredTargetSdkVersion")
        targetSdk = 28
        versionCode = 2
        versionName = "0.1.0-alpha.2"

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=none", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    signingConfigs {
        create("persistent") {
            val keystorePath = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
            storeFile = if (keystorePath != null) file(keystorePath) else file("../signing/vagwine-ci-debug.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() } ?: "vagwine-ci-debug"
            keyAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "vagwine"
            keyPassword = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: "vagwine-ci-debug"
        }
    }

    flavorDimensions += "packaging"
    productFlavors {
        create("lean") {
            dimension = "packaging"
            buildConfigField("Boolean", "BUNDLED_RUNTIME", "false")
        }
        create("full") {
            dimension = "packaging"
            buildConfigField("Boolean", "BUNDLED_RUNTIME", "true")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("persistent")
        }
        release {
            signingConfig = signingConfigs.getByName("persistent")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        disable += setOf(
            "ExpiredTargetSdkVersion",
            "OldTargetApi",
            "GradleDependency",
            "NewerVersionAvailable",
            "UnsafeDynamicallyLoadedCode",
        )
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.documentfile)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.graphics.path)

    implementation(libs.usb.serial.android)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.commons.compress)
    implementation(libs.tukaani.xz)
    implementation("com.github.luben:zstd-jni:${libs.versions.zstdJni.get()}@aar")

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("com.github.luben:zstd-jni:${libs.versions.zstdJni.get()}")
}

tasks.register("assembleDebug") {
    dependsOn("assembleLeanDebug")
}

tasks.register("testDebugUnitTest") {
    dependsOn("testLeanDebugUnitTest")
}

tasks.register("lintDebug") {
    dependsOn("lintLeanDebug")
}
