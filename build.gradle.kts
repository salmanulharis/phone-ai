import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.LibraryExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

// AGP 9 bundles an older KGP; per the AGP 9 release notes, newer KGP/KSP go on the root buildscript
// classpath. Modules then apply plugins by id without versions.
buildscript {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        classpath(libs.gradle.agp)
        classpath(libs.gradle.kotlin)
        classpath(libs.gradle.kotlin.compose)
        classpath(libs.gradle.kotlin.serialization)
        classpath(libs.gradle.ksp)
        classpath(libs.gradle.hilt)
        classpath(libs.gradle.room)
    }
}

object Sdk {
    const val COMPILE = 37
    const val MIN = 26
    const val TARGET = 36
}

subprojects {
    val ns = "com.techbysh.phonebuddy." + path.removePrefix(":").replace(':', '.').replace("-", "")

    pluginManager.withPlugin("com.android.library") {
        extensions.configure<LibraryExtension> {
            namespace = ns
            compileSdk { version = release(Sdk.COMPILE) }
            defaultConfig {
                minSdk = Sdk.MIN
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }
            testOptions { unitTests.isReturnDefaultValues = true }
        }
    }
    pluginManager.withPlugin("com.android.application") {
        extensions.configure<ApplicationExtension> {
            compileSdk { version = release(Sdk.COMPILE) }
            defaultConfig {
                minSdk = Sdk.MIN
                targetSdk = Sdk.TARGET
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }
        }
    }
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
        extensions.configure<KotlinJvmProjectExtension> {
            compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
        }
    }
}
