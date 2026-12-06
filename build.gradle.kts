import io.github.klahap.dotenv.DotEnvBuilder

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
    `java-library`
    `maven-publish`
    id("com.gradleup.shadow") version "9.6.1"
    id("com.github.gmazzo.buildconfig") version "6.1.2"
    id("io.github.klahap.dotenv") version "1.1.3"
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
}

ktlint {
    version.set("1.8.0")
    filter {
        exclude { element ->
            element.file.invariantSeparatorsPath.contains("/build/generated/")
        }
    }
}

group = "moe.styx"
version = "0.6.10"

repositories {
    mavenCentral()
    mavenLocal()
    maven("https://repo.styx.moe/releases")
    maven("https://repo.styx.moe/snapshots")
    maven("https://jitpack.io")
}

dependencies {
    implementation("moe.styx:styx-common:0.7.4")
    implementation("moe.styx:styx-db:0.6.3")
    implementation("com.github.Vodes:PircBot:0.2")
    implementation("pw.vodes:anitomy-kmp-jvm:2.0.0-alpha3")

    implementation("com.github.ajalt.mordant:mordant:3.1.1")
    implementation("de.androidpit:color-thief:1.1.2")
    implementation("com.google.guava:guava:33.8.0-jre")
    implementation("org.apache.commons:commons-lang3:3.22.0")
    implementation("org.postgresql:postgresql:42.7.15")
    implementation("com.apptasticsoftware:rssreader:3.12.0")
    implementation("org.apache.commons:commons-collections4:4.6.0")
    implementation("com.twelvemonkeys.imageio:imageio-core:3.15.3")
    runtimeOnly("com.twelvemonkeys.imageio:imageio-webp:3.15.3")

    implementation("org.javacord:javacord:3.8.0")
    implementation("org.slf4j:slf4j-simple:2.0.20")
    runtimeOnly("org.apache.logging.log4j:log4j-to-slf4j:2.26.1")
    implementation("commons-net:commons-net:3.13.0")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-client-mock:3.6.2")
}

val envVars = DotEnvBuilder.dotEnv {
    addSystemEnv()
    addFileIfExists("$rootDir/.env")
}

buildConfig {
    packageName("moe.styx.downloader")
    val isDev = envVars.get("STYX_DEV")?.isNotBlank() == true
    buildConfigField("APP_NAME", project.name.replace("Downloader", "DL"))
    buildConfigField("APP_VERSION", provider { "${project.version}".let { if (isDev) "$it-dev" else it } })
    buildConfigField("IS_DEV", isDev)
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("moe.styx.downloader.MainKt")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    withSourcesJar()
    withJavadocJar()
}

tasks.shadowJar {
    @Suppress("DEPRECATION")
    enableKotlinModuleRemapping = false
}

tasks.register("shadow-ci") {
    dependsOn("shadowJar")
    doLast {
        val buildDir = File(projectDir, "build")
        buildDir.walk().find { it.extension == "jar" && it.name.contains("-all") }?.copyTo(File(projectDir, "app.jar"))
    }
}

publishing {
    repositories {
        maven {
            name = "Styx"
            url = if (version.toString().contains("-SNAPSHOT", true))
                uri("https://repo.styx.moe/snapshots")
            else
                uri("https://repo.styx.moe/releases")
            credentials {
                username = envVars.get("STYX_REPO_TOKEN")
                password = envVars.get("STYX_REPO_SECRET")
            }
            authentication {
                create<BasicAuthentication>("basic")
            }
        }
    }
    publications {
        create<MavenPublication>("build") {
            groupId = project.group.toString()
            artifactId = "styx-downloader"
            version = project.version.toString()

            from(components["java"])
        }
    }
}
