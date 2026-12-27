pluginManagement {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
        maven("https://jitpack.io")
    }
}

rootProject.name = "CloudstreamNguonC"

include("NguonCProvider", "KKPhimProvider", "VSMOVProvider")
