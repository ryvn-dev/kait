rootProject.name = "kait-preflight-mcp-kotlin-floor"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    name = "kaitPreflight"
                    url = uri(
                        providers.gradleProperty("kaitRepository").orNull
                            ?: error("Pass -PkaitRepository=<file URI of build/preflight-repo>, or run ./gradlew preflightMcpKotlinFloor from the repository root."),
                    )
                }
            }
            filter {
                includeGroup("io.github.ryvn-dev")
            }
        }
        mavenCentral()
    }
    versionCatalogs {
        create("libs") {
            from(files("../../gradle/libs.versions.toml"))
            // -PconsumerKotlin=<version> tries another compiler; the gate always uses kotlin-mcp-consumer-floor.
            providers.gradleProperty("consumerKotlin").orNull?.let { version("kotlin-mcp-consumer-floor", it) }
        }
    }
}
