pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "PhoneBuddy"

include(":app")
include(":core:model", ":core:gateway", ":core:network", ":core:resources", ":core:modelmanager", ":core:storage")
include(":engine:litertlm", ":engine:llamacpp", ":engine:speech", ":engine:embedding", ":engine:image-local")
include(":remote:openai", ":remote:comfyui")
include(":feature:ui", ":feature:chat", ":feature:image", ":feature:models", ":feature:settings", ":feature:knowledge")
