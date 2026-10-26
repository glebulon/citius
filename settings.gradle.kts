pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Insta360 camera SDK. Credentials stay outside source control:
        // ~/.gradle/gradle.properties or INSTA360_MAVEN_USER / INSTA360_MAVEN_PASSWORD.
        maven {
            url = uri("https://androidsdk.insta360.com/repository/maven-public/")
            credentials {
                username = providers.gradleProperty("insta360MavenUser")
                    .orElse(providers.environmentVariable("INSTA360_MAVEN_USER")).orNull
                password = providers.gradleProperty("insta360MavenPassword")
                    .orElse(providers.environmentVariable("INSTA360_MAVEN_PASSWORD")).orNull
            }
            content { includeGroupByRegex("com\\.arashivision.*|com\\.insta360.*") }
        }
    }
}

rootProject.name = "Citius"
include(":app")
