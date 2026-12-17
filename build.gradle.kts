import net.ltgt.gradle.errorprone.errorprone

// alloy-test: the CLI and its engine (src/main), and the PoC experiments (experiments/).
//
// The Alloy 6.2.0 jar is not on Maven Central in the build this project needs, so it is
// read from .alloy/ (downloaded and SHA-256 checked by scripts/setup.sh) and is not
// bundled into the jar.
//
//   ./gradlew jar              dist/alloy-test-<VERSION>.jar
//   ./gradlew test             differential tests against standard Alloy, and CLI tests (JUnit)
//   ./gradlew -Plint lint      javac -Werror with Error Prone (JDK 21+), and PMD
plugins {
    java
    pmd
    id("net.ltgt.errorprone") version "5.2.0"
}

group = "io.github.jun06t"
version = file("VERSION").readText().trim()

val alloyVersion = "6.2.0"
val alloyJar = files(".alloy/org.alloytools.alloy.dist.jar")
val lint = providers.gradleProperty("lint").isPresent

repositories {
    mavenCentral()
}

dependencies {
    implementation(alloyJar)
    // Only with -Plint: Error Prone's classes need JDK 21+, and javac loads them from the
    // processor path even when the plugin is disabled.
    if (lint) errorprone("com.google.errorprone:error_prone_core:2.54.0")

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

sourceSets {
    // PoC steps 1, 2 and 5 (SatSmoke, KodkodSmoke, Bench); not part of the jar.
    create("experiments") {
        java.setSrcDirs(listOf("experiments/java"))
        compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
        runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 17
    options.encoding = "UTF-8"
    options.compilerArgs.add("-Xlint:all,-classfile")
    // Error Prone needs JDK 21 or later, so it runs only for -Plint (the lint CI job).
    options.errorprone.enabled = lint
    options.errorprone.disableWarningsInGeneratedCode = true
    if (lint) options.compilerArgs.addAll(listOf("-Werror", "-XDaddTypeAnnotationsToSymbol=true"))
}

// Differential tests against standard Alloy and CLI tests. They read fixtures/ and
// benchmarks/ relative to the project directory, which is the working directory.
tasks.test {
    useJUnitPlatform()
    maxHeapSize = "2g"
    systemProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn")
    inputs.dir("fixtures")
    inputs.dir("benchmarks/models")
    inputs.dir("benchmarks/sanity")
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    addTestListener(object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) {}
        override fun beforeTest(testDescriptor: TestDescriptor) {}
        override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.parent == null) {
                println("tests: ${result.testCount} run, ${result.successfulTestCount} passed, " +
                    "${result.failedTestCount} failed, ${result.skippedTestCount} skipped")
            }
        }
    })
}

pmd {
    toolVersion = "7.30.0"
    ruleSets = listOf()
    ruleSetFiles = files("config/pmd-ruleset.xml")
    isConsoleOutput = true
}

tasks.register("lint") {
    group = "verification"
    description = "Compiles with Error Prone and -Werror (run with -Plint) and runs PMD."
    dependsOn("compileJava", "compileExperimentsJava", "compileTestJava", "pmdMain", "pmdExperiments", "pmdTest")
}

// alloy-test.properties: read by `alloy-test --version`.
val commit = providers.exec {
    commandLine("git", "rev-parse", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }

val versionProperties = tasks.register<WriteProperties>("versionProperties") {
    destinationFile = layout.buildDirectory.file("generated/version/alloy-test.properties")
    property("version", project.version)
    property("commit", commit)
    property("alloy", alloyVersion)
}

tasks.processResources {
    from(versionProperties)
}

// The release jar: this project's classes only. Its Class-Path points to the Alloy jar
// in the same folder: java -jar alloy-test-<VERSION>.jar run PATH...
tasks.jar {
    archiveBaseName = "alloy-test"
    destinationDirectory = layout.projectDirectory.dir("dist")
    from("LICENSE") { into("META-INF") }
    manifest {
        attributes(
            "Main-Class" to "io.github.jun06t.alloytest.AlloyTest",
            "Class-Path" to "org.alloytools.alloy.dist.jar",
            "Implementation-Title" to "alloy-test",
            "Implementation-Version" to project.version,
            "Requires-Alloy-Version" to alloyVersion,
        )
    }
}
