plugins {
    id("java-library")
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

// CI builds carry the commit, e.g. 1.1.0-SNAPSHOT+b23e7e6, so /shop version shows which build runs.
providers.environmentVariable("GITHUB_SHA").orNull?.let { sha -> version = "$version+${sha.take(7)}" }

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    // CoreProtect (optional): only its API, for logging purchases and shop pickups.
    maven("https://maven.playpro.com") {
        content { includeGroup("net.coreprotect") }
    }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.+")
    // MySQL/MariaDB connection pool. Not shaded: Paper downloads it from plugin.yml "libraries".
    compileOnly("com.zaxxer:HikariCP:7.0.2")
    // Optional soft dependency, never shaded; oShops runs without it (see README "Logging").
    compileOnly("net.coreprotect:coreprotect:24.1") { isTransitive = false }

    // Tests: JUnit 5 + MockBukkit (a simulated Paper 26.3 server).
    testImplementation("io.papermc.paper:paper-api:26.3.build.+")
    testImplementation("org.mockbukkit.mockbukkit:mockbukkit-v26.3:4.134.1")
    testImplementation(platform("org.junit:junit-bom:6.1.3")) // same JUnit as MockBukkit
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Paper ships the SQLite driver at runtime; tests need it explicitly.
    testRuntimeOnly("org.xerial:sqlite-jdbc:3.49.1.0")
    // Same MySQL driver version Paper ships; used against MariaDB and MySQL in CI.
    testRuntimeOnly("com.mysql:mysql-connector-j:9.2.0")
    testImplementation("com.zaxxer:HikariCP:7.0.2")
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
    runServer {
        // Configure the Minecraft version for our task.
        // This is the only required configuration besides applying the plugin.
        // Your plugin's jar (or shadowJar if present) will be used automatically.
        minecraftVersion("26.3")
        jvmArgs("-Xms2G", "-Xmx2G")
    }

    test {
        useJUnitPlatform()
        jvmArgs("--enable-native-access=ALL-UNNAMED") // sqlite-jdbc loads a native library
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = false
        }
    }

    processResources {
        val props = mapOf("version" to version)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
