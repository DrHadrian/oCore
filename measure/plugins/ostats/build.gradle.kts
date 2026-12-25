plugins {
    id("java-library")
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

// CI builds carry the commit, e.g. 1.1.0-SNAPSHOT+b23e7e6, so /profile version shows which build runs.
providers.environmentVariable("GITHUB_SHA").orNull?.let { sha -> version = "$version+${sha.take(7)}" }

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    // PlaceholderAPI (optional integration, compile only)
    maven("https://repo.helpch.at/releases/")
}

// A copy of oShops' API package (src/oshops-api), only to compile against: at runtime the classes come
// from oShops itself, so they must never be in the oStats jar.
sourceSets {
    create("oshopsApi") {
        java.srcDir("src/oshops-api/java")
    }
}

dependencies {
    "oshopsApiCompileOnly"("io.papermc.paper:paper-api:26.3.build.+")
    compileOnly(sourceSets["oshopsApi"].output)
    testImplementation(sourceSets["oshopsApi"].output)
    compileOnly("io.papermc.paper:paper-api:26.3.build.+")
    // MySQL/MariaDB connection pool. Not shaded: Paper downloads it from plugin.yml "libraries".
    compileOnly("com.zaxxer:HikariCP:7.0.2")
    // Optional: placeholders when PlaceholderAPI is installed (soft dependency in plugin.yml).
    compileOnly("me.clip:placeholderapi:2.12.2")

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
    testImplementation("me.clip:placeholderapi:2.12.2")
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
    }

    compileTestJava {
        options.encoding = "UTF-8"
    }

    named<JavaCompile>("compileOshopsApiJava") {
        options.encoding = "UTF-8"
    }

    jar {
        exclude("de/drhadrian/oShops/**") // oShops' own classes are used at runtime
    }

    runServer {
        // Starts a local Paper test server with the plugin: ./gradlew runServer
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
        inputs.properties(props)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
