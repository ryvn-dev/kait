rootProject.name = "kait-preflight-bom-consumer"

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
