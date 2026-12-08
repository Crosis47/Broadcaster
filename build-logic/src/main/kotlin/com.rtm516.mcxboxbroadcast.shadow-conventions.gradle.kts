plugins {
    id("com.rtm516.mcxboxbroadcast.java-conventions")
    id("com.gradleup.shadow")
}

tasks {
    shadowJar {
        archiveClassifier.set("")
        archiveVersion.set("")

        mergeServiceFiles()
        filesMatching("META-INF/services/**") {
            duplicatesStrategy = DuplicatesStrategy.INCLUDE
        }

        append("META-INF/io.netty.versions.properties")
        filesMatching("META-INF/io.netty.versions.properties") {
            duplicatesStrategy = DuplicatesStrategy.INCLUDE
        }

        // Each JNI library names platforms differently. Keep the supported OS/architecture pairs.
        val nativePlatforms = mapOf(
            "org/sqlite/native/" to setOf(
                "FreeBSD/x86_64", "Linux/aarch64", "Linux/x86_64",
                "Mac/aarch64", "Mac/x86_64", "Windows/aarch64", "Windows/x86_64"
            ),
            "com/sun/jna/" to setOf(
                "freebsd-x86-64", "linux-aarch64", "linux-x86-64",
                "darwin-aarch64", "darwin-x86-64", "win32-aarch64", "win32-x86-64"
            ),
            "org/jline/nativ/" to setOf(
                "FreeBSD/x86_64", "Linux/arm64", "Linux/x86_64",
                "Mac/arm64", "Mac/x86_64", "Windows/arm64", "Windows/x86_64"
            )
        )
        val nativeExtensions = setOf("so", "dll", "dylib", "jnilib")
        exclude { entry ->
            entry.name.substringAfterLast('.') in nativeExtensions &&
                nativePlatforms.any { (prefix, supported) ->
                    entry.path.startsWith(prefix) && entry.path.removePrefix(prefix).substringBeforeLast('/') !in supported
                }
        }
    }

    build {
        dependsOn(shadowJar)
    }
}
