plugins { kotlin("jvm") }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_22) } }
kotlin.sourceSets.main {
    val realtime = providers.gradleProperty("chickinfry.conformance.realtime").orNull == "true"
    kotlin.srcDir(if (realtime) "src/realtime/kotlin" else "src/baseline/kotlin")
}
java { sourceCompatibility = JavaVersion.VERSION_22; targetCompatibility = JavaVersion.VERSION_22 }
dependencies {
    implementation(project(":conformance-driver"))
    val sdk = findProject(":conformance-driver:plainSdk")
    if (sdk != null) implementation(sdk)
}
