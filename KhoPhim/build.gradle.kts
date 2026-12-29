import java.io.StringReader
import java.util.Properties

version = 1

// Configuration-Cache-compatible lazy providers for local.properties, -P properties, and environment variables
val localPropertiesProvider = providers
    .fileContents(rootProject.layout.projectDirectory.file("local.properties"))
    .asText
    .map { text ->
        Properties().apply { load(StringReader(text)) }
    }

fun firstNonBlankConfig(
    gradlePropName: String,
    localPropKeys: List<String>,
    envNames: List<String>,
    fallback: String,
): Provider<String> {
    var chain: Provider<String> = providers.gradleProperty(gradlePropName)
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    for (localKey in localPropKeys) {
        val fromLocal = localPropertiesProvider
            .map { props -> props.getProperty(localKey)?.trim().orEmpty() }
            .filter { it.isNotEmpty() }
        chain = chain.orElse(fromLocal)
    }

    for (envName in envNames) {
        val fromEnv = providers.environmentVariable(envName)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        chain = chain.orElse(fromEnv)
    }

    return chain.orElse(fallback)
}

fun escapeBuildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val configuredApiKeyProvider = firstNonBlankConfig(
    gradlePropName = "khophimApiKey",
    localPropKeys = listOf("khophim.api.key", "PUBLISHER_API_KEY"),
    envNames = listOf("KHOPHIM_API_KEY", "PUBLISHER_API_KEY"),
    fallback = "",
)

val configuredApiBaseProvider = firstNonBlankConfig(
    gradlePropName = "khophimApiBase",
    localPropKeys = listOf("khophim.api.base"),
    envNames = listOf("KHOPHIM_API_BASE", "PUBLISHER_API_BASE"),
    fallback = "https://kp.streamhub.solutions/publisher",
)

android {
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        buildConfigField("String", "KHOPHIM_DEFAULT_API_KEY", escapeBuildConfigString(configuredApiKeyProvider.get()))
        buildConfigField("String", "KHOPHIM_DEFAULT_API_BASE", escapeBuildConfigString(configuredApiBaseProvider.get()))
    }
}

cloudstream {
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
