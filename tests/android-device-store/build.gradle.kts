plugins {
    kotlin("jvm") version "2.4.21"
}

dependencies {
    implementation(project(":sdk"))
    compileOnly(files(providers.gradleProperty("androidJar")))
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8) } }
java { targetCompatibility = JavaVersion.VERSION_1_8 }

tasks.register<Sync>("androidJars") {
    from(tasks.jar, configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("androidJars"))
}
