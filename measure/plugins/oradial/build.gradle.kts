plugins {
    id("java-library")
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

// CI builds carry the commit, e.g. 1.0.0-SNAPSHOT+b23e7e6, so /radial version shows which build runs.
providers.environmentVariable("GITHUB_SHA").orNull?.let { sha -> version = "$version+${sha.take(7)}" }

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.+")

    // Tests: JUnit 5 + MockBukkit (a simulated Paper 26.3 server).
    testImplementation("io.papermc.paper:paper-api:26.3.build.+")
    testImplementation("org.mockbukkit.mockbukkit:mockbukkit-v26.3:4.134.1")
    testImplementation(platform("org.junit:junit-bom:6.1.3")) // same JUnit as MockBukkit
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

// Run with: ./gradlew runFolia (a real Folia server, same Minecraft version as runServer; CI boots it in the
// folia-smoke job).
runPaper.folia.registerTask {
    jvmArgs("-Xms2G", "-Xmx2G")
    runDirectory.set(layout.projectDirectory.dir("run-folia"))
}

tasks {
    compileJava {
        options.encoding = "UTF-8"
        options.compilerArgs.add("-Xlint:deprecation") // name every deprecated API (guidelines: none allowed)
    }

    compileTestJava {
        options.encoding = "UTF-8"
    }

    runServer {
        // Starts a local Paper test server with the plugin: ./gradlew runServer
        minecraftVersion("26.3")
        jvmArgs("-Xms2G", "-Xmx2G")
    }

    test {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = false
        }
    }

    processResources {
        val props = mapOf("version" to version)
        inputs.properties(props)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
