plugins {
    id("com.rtm516.mcxboxbroadcast.java-conventions")
}

dependencies {
    // Keep the entire private transport on Netty 4.1, including the Xbox HTTP/WebSocket codec.
    api(platform(libs.netty.bom))
    api(libs.gson)
    api(libs.java.websocket)
    api(libs.methanol)
    api(libs.minecraftauth)
    api(libs.protocol.codec)

    api(libs.nethernet.transport) {
        // Only used for server signing keys, which we don't need
        exclude(group = "org.bouncycastle")
    }

    api(libs.sqlite)

    annotationProcessor(libs.configurate.`interface`.ap)
    api(libs.configurate.`interface`)
    implementation(libs.configurate.yaml)
}

testing {
    suites {
        val test by getting(JvmTestSuite::class) {
            useJUnitJupiter(libs.versions.junit.jupiter.get())
        }
    }
}

tasks.test {
    // The plain HTTP fixtures must close the initial TLS request promptly so AUTO can fall back.
    systemProperty("sun.net.httpserver.maxReqTime", "1")
    systemProperty("sun.net.httpserver.timerMillis", "100")
}

sourceSets {
    main {
        blossom {
            val info = GitInfo(indraGit)
            javaSources {
                property("version", info.version)
                property("gitVersion", info.gitVersion)
                property("buildNumber", info.buildNumber.toString())
                property("branch", info.branch)
                property("commit", info.commit)
                property("repository", info.repository)
            }
        }
    }
}

description = "core"
