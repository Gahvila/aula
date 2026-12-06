plugins {
    java
}

group = "net.gahvila"
version = findProperty("version") ?: "4.0"
description = "Aula"

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

repositories {
    mavenLocal()
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        content {
            includeGroup("net.minestom")
        }
    }
    maven("https://jitpack.io")
    maven("https://repo.gahvila.net/snapshots/")
}

dependencies {
    // Provided parent-first by GahvilaCore-MinestomServer at runtime
    compileOnly("net.minestom:minestom:26_3-20261205.145536-15") // 26_3 @ 064de0cf7a
    compileOnly("dev.hollowcube:polar:1.16.1")
    compileOnly("it.unimi.dsi:fastutil:8.5.12")
    compileOnly("net.kyori:adventure-text-minimessage:5.2.0")
    compileOnly("net.gahvila:gahvilacore-minestom:3.0-SNAPSHOT")
    compileOnly("com.google.code.gson:gson:2.13.1")
    compileOnly("org.slf4j:slf4j-api:2.0.16")
    compileOnly("org.xerial:sqlite-jdbc:3.49.1.0")
}

tasks {
    withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:removal"))
    }
    jar {
        archiveFileName.set("${rootProject.name}-${version}.jar")
        manifest {
            attributes["Implementation-Title"] = rootProject.name
            attributes["Implementation-Version"] = project.version.toString()
        }
    }
}
