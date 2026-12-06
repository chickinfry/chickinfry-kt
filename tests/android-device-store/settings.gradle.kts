pluginManagement {
    repositories { gradlePluginPortal(); mavenCentral() }
}

dependencyResolutionManagement { repositories { mavenCentral() } }

rootProject.name = "android-device-store"
include(":sdk")
project(":sdk").projectDir = file("client/generated/kotlin")
includeBuild(providers.gradleProperty("runtimeRoot").get()) {
    dependencySubstitution { substitute(module("com.chickinfry:chickinfry")).using(project(":runtime")) }
}
