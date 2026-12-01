pluginManagement {
    repositories {
        google()
        // Regional Maven Central mirror: keep Android plugin transitives resolvable
        // when repo.maven.apache.org is unavailable from hosted CI runners.
        maven {
            name = "MavenCentralAsiaMirror"
            url = uri("https://maven-central-asia.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        // Regional Maven Central mirror for ordinary Java/Kotlin dependencies.
        maven {
            name = "MavenCentralAsiaMirror"
            url = uri("https://maven-central-asia.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "Glue5"
