rootProject.name = "kait-preflight-kotlin-floor"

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
                            ?: error("Pass -PkaitRepository=<file URI of build/preflight-repo>, or run ./gradlew preflight from the repository root."),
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
            // -PconsumerKotlin=<version> tries another compiler; the gate always uses kotlin-consumer-floor.
            providers.gradleProperty("consumerKotlin").orNull?.let { version("kotlin-consumer-floor", it) }
        }
    }
}
