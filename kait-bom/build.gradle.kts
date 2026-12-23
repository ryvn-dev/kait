plugins {
    `java-platform`
}

// Every published Kait artifact at this build's version, and nothing of anyone else's.
@Suppress("UNCHECKED_CAST")
val publishedModulePaths = rootProject.extra["publishedModulePaths"] as List<String>

dependencies {
    constraints {
        publishedModulePaths.forEach { api(project(it)) }
    }
}
