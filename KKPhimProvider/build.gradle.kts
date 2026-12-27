version = 1

cloudstream {
    description = "Xem phim Vietsub, Thuyết minh, Lồng tiếng chất lượng cao từ KKPhim (kkphim1.com)"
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
