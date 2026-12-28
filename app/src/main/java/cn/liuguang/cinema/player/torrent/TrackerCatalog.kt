package cn.liuguang.cinema.player.torrent

internal object TrackerCatalog {
    const val DHT_ROUTERS =
        "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.aelitis.com:6881,dht.libtorrent.org:25401"

    val PUBLIC_TRACKERS: List<String> = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.tiny-vps.com:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.bittor.pw:1337/announce",
        "https://tracker.tamersunion.org:443/announce",
        "https://tracker.moeblog.cn:443/announce",
        "https://tracker.gbitt.info:443/announce"
    )

    fun merge(userTrackers: List<String>, maxTotal: Int = 32): List<String> {
        val merged = linkedSetOf<String>()
        for (tr in userTrackers) {
            if (merged.size >= maxTotal) break
            if (TorrentInputParser.isSafeTrackerUrl(tr)) merged += tr
        }
        for (tr in PUBLIC_TRACKERS) {
            if (merged.size >= maxTotal) break
            merged += tr
        }
        return merged.toList()
    }
}
