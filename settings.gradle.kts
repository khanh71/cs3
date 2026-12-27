pluginManagement {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
        maven("https://jitpack.io")
    }
}

rootProject.name = "LotusStream"

include("NguonC", "KKPhim", "VSMOV", "KhoPhim")
