plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.vmable.dev"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    ndkVersion = "29.0.14206865"
    defaultConfig {
        applicationId = "com.vmable.dev"
        minSdk = 33
        targetSdk = 37
        versionCode = 17
        versionName = "0.1.16"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake { arguments += listOf("-DANDROID_STL=c++_static") }
        }
    }
    buildTypes {
        debug { isDebuggable = true }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Personal-use build: sign with the debug key so it installs directly.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }
    // QEMU binaries ship as lib*.so so Android extracts them to nativeLibraryDir (exec allowed there).
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures { compose = true }
    androidResources { generateLocaleConfig = true }        // the app's language can be chosen in Android's settings
    testOptions.unitTests.all { test ->
        for (p in listOf("layer", "tree", "upper")) System.getProperty(p)?.let { test.systemProperty(p, it) }        // see SquashFsTest
        test.testLogging.showStandardStreams = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material3.adaptive)
    implementation(libs.compose.material3.adaptive.layout)
    implementation(libs.compose.material3.adaptive.navigation)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.xz)                 // unpacks Ubuntu's own image (linux/SquashFs.kt)
    testImplementation(libs.junit)
    debugImplementation(libs.compose.ui.tooling)
}
