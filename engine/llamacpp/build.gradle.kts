plugins {
    id("com.android.library")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

// -Ppb.llama.opencl=true builds ggml's OpenCL backend (Adreno); needs OpenCL headers/ICD in the NDK sysroot.
val openCl = providers.gradleProperty("pb.llama.opencl").orElse("false").get().toBoolean()

android {
    ndkVersion = "29.0.14206865"
    defaultConfig {
        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared", "-DCMAKE_BUILD_TYPE=Release", "-DPB_LLAMA_OPENCL=${if (openCl) "ON" else "OFF"}")
            }
        }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    buildTypes {
        // Native code is always optimised; debug llama.cpp is unusably slow.
        debug { externalNativeBuild { cmake { arguments += "-DCMAKE_BUILD_TYPE=Release" } } }
    }
}

dependencies {
    api(project(":core:gateway"))
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
