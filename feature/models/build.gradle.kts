plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

android { buildFeatures { compose = true } }

dependencies {
    implementation(project(":feature:ui"))
    implementation(project(":core:gateway"))
    implementation(project(":core:storage"))
    implementation(project(":core:modelmanager"))
    implementation(project(":core:resources"))
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
