import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    id("com.rtm516.mcxboxbroadcast.shadow-conventions")
    id("com.rtm516.mcxboxbroadcast.modrinth-uploading-conventions")
}

relocate("org.yaml.snakeyaml")
relocate("org.spongepowered.configurate")
relocate("com.google.gson")

// Redirect MinecraftAuth's factory, including the call used for signed Xbox clock checks.
// Its optional HTTP executor detection probes other plugins' classpaths on Geyser.
tasks.named<ShadowJar>("shadowJar") {
    exclude("net/raphimc/minecraftauth/MinecraftAuth.class")
    relocate("net.raphimc.minecraftauth.MinecraftAuth", "com.rtm516.mcxboxbroadcast.bootstrap.geyser.AuthHttpClientFactory")

    // Commons tries Brotli4j first. Resolve that probe to the bundled Java decoder.
    relocate("com.aayushatharva.brotli4j.decoder.BrotliInputStream", "com.rtm516.mcxboxbroadcast.shaded.org.brotli.dec.BrotliInputStream")
}
relocate("net.raphimc.minecraftauth")
relocate("net.lenni0451.commons.httpclient")
relocate("net.lenni0451.commons.gson")
relocate("org.brotli.dec")
relocate("io.airlift.compress")

// Xbox signaling and its codec never cross the Geyser API boundary.
// Cloudburst's math services use the host thread's context class loader.
relocate("org.cloudburstmc.netty")
relocate("org.cloudburstmc.protocol")
relocate("org.cloudburstmc.nbt")
relocate("io.netty")

java.sourceCompatibility = JavaVersion.VERSION_21

dependencies {
    api(project(":core"))
    compileOnly(libs.bundles.geyser) {
        exclude(group = "io.netty")
        exclude(group = "org.cloudburstmc.protocol")
        exclude(group = "org.cloudburstmc.netty")
        exclude(group = "net.raphimc", module = "MinecraftAuth")
    }

    // Commons eagerly probes for both codecs, even on uncompressed auth responses.
    runtimeOnly(libs.brotli.dec)
    runtimeOnly(libs.aircompressor)

    testImplementation(libs.geyser.api) { isTransitive = false }
}

testing {
    suites {
        val test by getting(JvmTestSuite::class) {
            useJUnitJupiter(libs.versions.junit.jupiter.get())
        }
    }
}

tasks.test {
    val extensionJar = tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile }
    inputs.file(extensionJar)
    systemProperty("mcxboxbroadcast.extensionJar", extensionJar.get().asFile.absolutePath)
}

sourceSets {
    main {
        blossom {
            val info = GitInfo(indraGit)
            resources {
                property("version", info.version)
            }
        }
    }
}

modrinth {
    val releasedJar = providers.gradleProperty("modrinthJar").orNull
    uploadFile.set(if (releasedJar == null) tasks.getByPath("shadowJar") else rootProject.file(releasedJar))
}

nameJar("MCXboxBroadcastExtension")

description = "bootstrap-geyser"
