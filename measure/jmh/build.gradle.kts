plugins {
    id("java")
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    implementation("io.papermc.paper:paper-api:26.3.build.278-stable")
    implementation(fileTree("../jars") { include("oStats*.jar") })
    implementation("org.openjdk.jmh:jmh-core:1.37")
    annotationProcessor("org.openjdk.jmh:jmh-generator-annprocess:1.37")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

tasks.register<JavaExec>("jmh") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "org.openjdk.jmh.Main"
    args(providers.gradleProperty("jmhArgs").getOrElse("-l").split(" "))
}
