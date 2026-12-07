import java.net.HttpURLConnection
import java.net.URI
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import org.gradle.api.attributes.java.TargetJvmVersion

plugins {
    kotlin("multiplatform")
    `maven-publish`
    id("com.vanniktech.maven.publish") version "0.37.0"
}

kotlin {
    jvm {
        attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 8)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
        }
    }
    wasmJs {
        nodejs()
        compilerOptions {
            freeCompilerArgs.add("-Xwasm-use-new-exception-proposal")
            freeCompilerArgs.add("-Xklib-relative-path-base=${projectDir.absolutePath}")
        }
    }
    sourceSets {
        wasmJsMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:${rootProject.extra["coroutinesVersion"]}")
        }
        wasmJsTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmMain.dependencies {
            implementation("com.squareup.okhttp3:okhttp:${rootProject.extra["okhttpVersion"]}")
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:${rootProject.extra["coroutinesVersion"]}")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:${rootProject.extra["serializationVersion"]}")
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit5"))
            implementation(project.dependencies.platform("org.junit:junit-bom:${rootProject.extra["junitVersion"]}"))
        }
    }
}

rootProject.plugins.withType<org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsRootPlugin> {
    rootProject.extensions.configure<org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec> {
        download.set(false)
    }
    rootProject.extensions.configure<org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNpmTooling> {
        // Wasm Node tests run on KGP's built-in Node runner, which needs no npm packages.
        // An explicit directory skips the default install of the whole web tooling set
        // (Karma, webpack, Mocha), so nothing is fetched outside the committed npm lock.
        installationDir.set(rootProject.layout.buildDirectory.dir("wasm-tooling"))
    }
}

tasks.named<KotlinJvmCompile>("compileKotlinJvm") {
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=8")
}

tasks.named("check") {
    dependsOn(":server-test:checkRuntimeStringImports")
}

tasks.withType<JavaCompile>().configureEach {
    sourceCompatibility = "1.8"
    targetCompatibility = "1.8"
    options.release.set(8)
}

// CI-only override: Gradle stays on the mise JDK while tests run on the lower-bound JVM.
// Without the property the local default JVM runs the tests, as before.
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    providers.gradleProperty("testJvmHome").orNull?.let { home ->
        executable = file("$home/bin/java").absolutePath
    }
}

// Central publishes through the Sonatype portal and requires a signed POM and
// artifacts. The release workflow supplies the credentials and the signing key
// from a publishing-only environment; a local build without them is unaffected.
mavenPublishing {
    publishToMavenCentral()
    // Signing is opt-out so the release workflow can stage the exact bytes first,
    // inspect them, and add the signatures as the last step before uploading.
    // Signatures are detached .asc files, so signing never changes the staged
    // artifacts the boundary scan approved.
    if (providers.gradleProperty("signPublications").orNull != "false") signAllPublications()
    coordinates("com.chickinfry", "chickinfry", project.version.toString())
    pom {
        name.set("Chickinfry")
        description.set("Kotlin runtime for Chickinfry generated clients and servers.")
        url.set("https://chickinfry.com")
        licenses {
            license {
                name.set("Apache License 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0")
                distribution.set("repo")
            }
        }
        // Central requires developer information in the POM; without it the
        // portal rejects the first upload.
        developers {
            developer {
                id.set("chickinfry")
                name.set("Chickinfry")
                url.set("https://chickinfry.com")
            }
        }
        scm {
            connection.set("scm:git:https://github.com/chickinfry/chickinfry-kt.git")
            developerConnection.set("scm:git:ssh://git@github.com/chickinfry/chickinfry-kt.git")
            url.set("https://github.com/chickinfry/chickinfry-kt")
        }
    }
}

// The release workflow publishes the signed artifacts into a local directory
// first, scans those exact bytes, and only then uploads. Without this repository
// the boundary scan would have to run against a rebuild, not the shipped files.
publishing {
    repositories {
        maven {
            name = "staging"
            url = uri(layout.buildDirectory.dir("staging-deploy"))
        }
    }
}

// Publication to Maven Central stops until the deployed control plane is at least the version in
// required-control-plane.json. A missing or malformed value or a failed lookup also stops it.
val requireControlPlane = tasks.register("requireControlPlane") {
    val required = rootProject.layout.projectDirectory.file("required-control-plane.json").asFile
    doLast {
        val shape = Regex("""\s*\{\s*"version"\s*:\s*"(\d{1,9}(?:\.\d{1,9}){1,3})"\s*}\s*""")
        fun numbered(document: String): List<Int> {
            val match = shape.matchEntire(document) ?: throw GradleException("A control plane version must be numbers separated by dots.")
            val parts = match.groupValues[1].split(".").map(String::toInt)
            return parts + List(4 - parts.size) { 0 }
        }
        val minimum = numbered(required.readText())
        val connection = URI("https://api.chickinfry.com/control_plane.version").toURL().openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 30_000
        connection.readTimeout = 30_000
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        // Identify the caller: default library agents can be refused before the control plane.
        connection.setRequestProperty("User-Agent", "chickinfry-release-gate")
        connection.outputStream.use { it.write("{}".toByteArray()) }
        if (connection.responseCode != 200) throw GradleException("The control plane version could not be confirmed; nothing was published.")
        val deployed = numbered(connection.inputStream.use { it.readNBytes(4096).decodeToString() })
        val difference = deployed.zip(minimum).firstOrNull { (a, b) -> a != b }
        if (difference != null && difference.first < difference.second) {
            throw GradleException("The deployed control plane is older than this release requires; nothing was published.")
        }
    }
}

tasks.matching { it.name.startsWith("publish") && it.name.contains("MavenCentral") }.configureEach {
    dependsOn(requireControlPlane)
}
