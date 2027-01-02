plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.saltioid"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.saltioid"
        minSdk = 31
        targetSdk = 36
        versionCode = 37
        versionName = "2.0.15"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildTypes {
        // Signed with the debug key: a proof of concept to install by hand
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
        // Beside the real one, with systems of its own: to try things on a phone that is in use
        debug { applicationIdSuffix = ".test" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    packaging.jniLibs {
        useLegacyPackaging = true // the kernel is run from the library folder
        keepDebugSymbols += "**/*.so" // and must not be touched by strip
    }
    testOptions.unitTests.isIncludeAndroidResources = true
    // The devices for EngineTest, where there is a C compiler
    testOptions.unitTests.all { t ->
        val out = layout.buildDirectory.dir("devices").get().asFile
        val src = rootDir.resolve("test/devices.c")
        t.systemProperty("java.library.path", out.path)
        t.doFirst {
            out.mkdirs()
            val jdk = System.getProperty("java.home")
            runCatching { ProcessBuilder("cc", "-shared", "-fPIC", "-w", "-I$jdk/include", "-I$jdk/include/linux", "-o", "$out/libsaltioid.so", src.path).inheritIO().start().waitFor() }
        }
    }
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.window:window:1.4.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
