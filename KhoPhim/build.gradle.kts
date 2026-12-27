import java.util.Properties

version = 1

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) {
        f.inputStream().use { load(it) }
    }
}

fun escapeBuildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val configuredApiKey: String = (
    (findProperty("khophimApiKey") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: localProps.getProperty("khophim.api.key")?.trim()?.takeIf { it.isNotEmpty() }
        ?: localProps.getProperty("PUBLISHER_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv("KHOPHIM_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv("PUBLISHER_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }
        ?: ""
)

val configuredApiBase: String = (
    (findProperty("khophimApiBase") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: localProps.getProperty("khophim.api.base")?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv("KHOPHIM_API_BASE")?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv("PUBLISHER_API_BASE")?.trim()?.takeIf { it.isNotEmpty() }
        ?: "https://kp.streamhub.solutions/publisher"
)

android {
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        buildConfigField("String", "KHOPHIM_DEFAULT_API_KEY", escapeBuildConfigString(configuredApiKey))
        buildConfigField("String", "KHOPHIM_DEFAULT_API_BASE", escapeBuildConfigString(configuredApiBase))
    }
}

cloudstream {
    description = "Xem phim Vietsub, Thuyết minh, Lồng tiếng chất lượng FHD từ KhoPhim (khophim.top)"
    authors = listOf("KhoPhim Extension")

    /**
     * Status int:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     */
    status = 1

    tvTypes = listOf(
        "Movie",
        "TvSeries",
        "Anime",
        "AnimeMovie",
        "AsianDrama"
    )

    requiresResources = false
    language = "vi"
    iconUrl = "https://khophim.top/apple-icon.png"
}
