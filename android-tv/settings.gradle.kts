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

rootProject.name = "SpinViz"
include(":app")
// Shared cross-client correctness modules (git submodule — Wave 4).
// build.sh runs `git submodule update --init` before the Docker build.
include(":sendspin-core-kotlin")
project(":sendspin-core-kotlin").projectDir = file("sendspin-core-kotlin")
include(":common-logging")
include(":sendspin-core")
include(":visualizer-core")
include(":projectm-renderer")
