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
    implementation(project(":feature:knowledge"))
    implementation(project(":feature:image"))
    implementation(project(":engine:speech"))
    implementation(project(":core:resources"))
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
