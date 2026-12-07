import java.io.ByteArrayOutputStream

plugins { kotlin("jvm") }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_22) } }
java { sourceCompatibility = JavaVersion.VERSION_22; targetCompatibility = JavaVersion.VERSION_22 }
val sdk = findProject(":conformance-driver:requiredAuthSdk")
dependencies {
    implementation(project(":conformance-driver"))
    if (sdk != null) implementation(sdk)
}
if (sdk != null) {
    val diagnostics = ByteArrayOutputStream()
    val rejectBothTargets = tasks.register<JavaExec>("rejectBothTargets") {
        dependsOn(tasks.named("classes"))
        mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
        setClasspath(configurations.named("kotlinCompilerClasspath").get())
        setIgnoreExitValue(true)
        setStandardOutput(diagnostics)
        setErrorOutput(diagnostics)
        doFirst {
            diagnostics.reset()
            args("-no-stdlib", "-no-reflect", "-classpath", sourceSets.main.get().compileClasspath.asPath,
                "-d", layout.buildDirectory.dir("negative-targets").get().asFile.absolutePath,
                file("src/negative/kotlin/VerifyBoth.kt").absolutePath, file("src/negative/kotlin/SendBoth.kt").absolutePath)
        }
        doLast {
            val lines = diagnostics.toString("UTF-8").lineSequence().toList()
            check(executionResult.get().exitValue == 1 && listOf("VerifyBoth.kt", "SendBoth.kt").all { name ->
                listOf("attempt", "email").all { field ->
                    lines.any { name in it && it.contains("error: no parameter with name '$field'", ignoreCase = true) }
                }
            }) { "The generated SDK must reject both verification targets at compile time.\n$diagnostics" }
            logger.lifecycle("Both verification operations reject simultaneous targets at compile time.")
        }
    }
    tasks.named("check") { dependsOn(rejectBothTargets) }
}
