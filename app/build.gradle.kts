plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

android {
    namespace = "com.techbysh.phonebuddy"
    defaultConfig {
        applicationId = "com.techbysh.phonebuddy"
        versionCode = 1
        versionName = "0.1.0"
        // Native engines (llama.cpp, LiteRT-LM) ship arm64-v8a; x86_64 emulators are not a target.
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    buildFeatures { compose = true }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    packaging {
        // Model runtimes load from the APK; keep .so uncompressed and page-aligned.
        jniLibs { useLegacyPackaging = false }
    }
}

dependencies {
    implementation(project(":feature:ui"))
    implementation(project(":feature:chat"))
    implementation(project(":feature:image"))
    implementation(project(":feature:models"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:knowledge"))
    implementation(project(":core:gateway"))
    implementation(project(":core:storage"))
    implementation(project(":core:resources"))
    implementation(project(":core:modelmanager"))
    implementation(project(":engine:litertlm"))
    implementation(project(":engine:llamacpp"))
    implementation(project(":engine:embedding"))
    implementation(project(":engine:speech"))
    implementation(project(":engine:image-local"))
    implementation(project(":remote:openai"))
    implementation(project(":remote:comfyui"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.work.runtime)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(project(":core:model"))
    androidTestImplementation(project(":core:network"))
}
