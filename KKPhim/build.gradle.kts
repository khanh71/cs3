version = 5

cloudstream {
    authors = listOf("KKPhim Extension")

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
    iconUrl = "https://kkphim1.com/uploads/favicon-Kgmpf3nB.png"
}
