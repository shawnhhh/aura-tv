pluginManagement { repositories { google(); maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }; mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }; mavenCentral() } }
rootProject.name = "HERRIN"
include(":app")
include(":kernel-contract")
project(":kernel-contract").projectDir = file("fongmi-kernel/contract")
