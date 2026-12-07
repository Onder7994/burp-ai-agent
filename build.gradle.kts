import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("com.gradleup.shadow") version "9.6.1"
}

group = "com.ondersec"
// CI passes -PreleaseVersion=<tag without "v">.
version = findProperty("releaseVersion")?.toString() ?: "1.0.0"

repositories {
    mavenCentral()
}

dependencies {
    // Provided by Burp at runtime; never bundled.
    compileOnly("net.portswigger.burp.extensions:montoya-api:2026.7")
    testImplementation("net.portswigger.burp.extensions:montoya-api:2026.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.commonmark:commonmark:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.33.0")
    implementation("org.xerial:sqlite-jdbc:3.54.1.0")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    // Burp 2025+ runs on Java 21: compile against a real JDK 21 whatever JDK runs Gradle.
    // (-Xjdk-release breaks on some JDKs' ct.sym, e.g. Temurin 22.)
    jvmToolchain(21)
    compilerOptions { jvmTarget.set(JvmTarget.JVM_21) }
}

tasks.test {
    useJUnitPlatform()
    // Integration tests drive the real adapter script against a fake SDK; needs `node` on PATH.
    systemProperty("adapter.dir", layout.projectDirectory.dir("adapter").asFile.absolutePath)
    systemProperty("fixtures.dir", layout.projectDirectory.dir("fixtures").asFile.absolutePath)
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

tasks.processResources {
    // Ship the adapter source (not node_modules) so the extension can extract it for `npm ci`.
    from("adapter") {
        include("adapter.mjs", "codex-adapter.mjs", "package.json", "package-lock.json")
        into("adapter")
    }
}

tasks.shadowJar {
    archiveBaseName.set("burp-ai-agent")
    archiveClassifier.set("")
    archiveVersion.set(project.version.toString())
    // Let the transformers see every copy of service/module files so they are merged, not dropped.
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    dependencies {
        exclude(dependency("net.portswigger.burp.extensions:montoya-api"))
    }
}

tasks.jar { enabled = false }
tasks.build { dependsOn(tasks.shadowJar) }

// Developer entry points from the test source set (not part of `test`):
//   ./gradlew runDev -Pmain=com.ondersec.burpai.UiHarnessKt -Pargs=/tmp/ui.png   (UI screenshot, no model requests)
tasks.register<JavaExec>("runDev") {
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set(project.findProperty("main")?.toString() ?: "com.ondersec.burpai.UiHarnessKt")
    workingDir = projectDir
    args(listOfNotNull(project.findProperty("args")?.toString()))
}
