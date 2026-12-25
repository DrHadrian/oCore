plugins {
    id("java-library")
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

// CI builds carry the commit, e.g. 2.1.0+b23e7e6, so /claims version shows which build runs.
providers.environmentVariable("GITHUB_SHA").orNull?.let { sha -> version = "$version+${sha.take(7)}" }

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.+")
    // MySQL/MariaDB connection pool. Not shaded: Paper downloads it from plugin.yml "libraries" (as in oStats).
    compileOnly("com.zaxxer:HikariCP:7.0.2")

    testImplementation("io.papermc.paper:paper-api:26.3.build.+")
    // MockBukkit (a simulated Paper 26.3 server): Threads and the "not on the owner thread" paths.
    testImplementation("org.mockbukkit.mockbukkit:mockbukkit-v26.3:4.134.1")
    testImplementation("org.xerial:sqlite-jdbc:3.47.1.0")
    testImplementation("org.mariadb.jdbc:mariadb-java-client:3.5.3")
    testImplementation("com.zaxxer:HikariCP:7.0.2")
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
    test {
        useJUnitPlatform()
        testLogging {
            events("passed", "failed", "skipped")
            showStandardStreams = true
        }
    }

    // Run with: ./gradlew selfTest
    register<JavaExec>("selfTest") {
        classpath = sourceSets["test"].runtimeClasspath
        mainClass = "de.drhadrian.oPACServerBridge.SelfTest"
    }

    runServer {
        // Configure the Minecraft version for our task.
        // This is the only required configuration besides applying the plugin.
        // Your plugin's jar (or shadowJar if present) will be used automatically.
        minecraftVersion("26.3")
        jvmArgs("-Xms2G", "-Xmx2G")
    }

    processResources {
        val props = mapOf("version" to version)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
