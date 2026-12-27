version = 11

cloudstream {
    description = "Xem phim Vietsub, Thuyết minh, Lồng tiếng chất lượng cao từ Nguồn C (phim.nguonc.com)"
    authors = listOf("NguonC Extension")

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
    iconUrl = "https://img.nguonc.com/images/img-6f4dad12be11077f1fd5ff0bc0c4f8d72b9708c882e65dc1bdbad6bac79e1455.png"
}
