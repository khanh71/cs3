version = 1

cloudstream {
    description = "Xem phim Vietsub, Thuyết minh, Lồng tiếng chất lượng HD/4K kèm phụ đề rời từ VSMOV (vsmov.com)"
    authors = listOf("VSMOV Extension")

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
    iconUrl = "https://vsmov.com/favicon-vsm.png"
}
