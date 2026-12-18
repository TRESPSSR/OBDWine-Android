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
        minSdk = 28
        // targetSdk 28 allows execve() from writable app data / nativeLibraryDir without W^X EACCES.
        @Suppress("ExpiredTargetSdkVersion")
        targetSdk = 28
        versionCode = 15
        versionName = "0.2.0-alpha.10"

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
            val envPath = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
                ?: System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
            val envStorePw = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
            val envAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() }
            val envKeyPw = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() }
            val anySet = listOf(envPath, envStorePw, envAlias, envKeyPw).any { it != null }
            val allSet = listOf(envPath, envStorePw, envAlias, envKeyPw).all { it != null }
            val requireReleaseKeystore =
                project.findProperty("requireReleaseKeystore")?.toString()?.toBoolean() == true

            if (anySet && !allSet) {
                throw GradleException(
                    "Partial KEYSTORE_* environment variables supplied; provide KEYSTORE_FILE/KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS, and KEY_PASSWORD together.",
                )
            }
            if (requireReleaseKeystore && !allSet) {
                throw GradleException(
                    "Release keystore required (-PrequireReleaseKeystore=true) but KEYSTORE_* environment variables are unset.",
                )
            }
            if (allSet) {
                val ksFile = file(envPath!!)
                if (!ksFile.isFile) {
                    throw GradleException("Keystore file not found at: ${ksFile.absolutePath}")
                }
                storeFile = ksFile
                storePassword = envStorePw
                keyAlias = envAlias
                keyPassword = envKeyPw
            } else {
                storeFile = file("../signing/vagwine-ci-debug.keystore")
                storePassword = "vagwine-ci-debug"
                keyAlias = "vagwine"
                keyPassword = "vagwine-ci-debug"
            }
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

    androidResources {
        noCompress += "xz"
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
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
        aidl = false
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
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.graphics.path)

    implementation(libs.usb.serial.android)
    implementation(libs.commons.compress)
    implementation(libs.tukaani.xz)
    implementation("com.github.luben:zstd-jni:${libs.versions.zstdJni.get()}@aar")

    testImplementation(libs.junit)
    testImplementation("com.github.luben:zstd-jni:${libs.versions.zstdJni.get()}")
}
