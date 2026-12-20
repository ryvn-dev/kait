rootProject.name = "kait-preflight-maven-consumer"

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
                            ?: error("Pass -PkaitRepository=<file URI of build/preflight-repo>, or run ./gradlew rehearseRelease from the repository root."),
                    )
                    // Resolve Kait the way Maven does: from the POMs, ignoring the Gradle module metadata.
                    metadataSources {
                        mavenPom()
                        ignoreGradleMetadataRedirection()
                    }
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
        }
    }
}
