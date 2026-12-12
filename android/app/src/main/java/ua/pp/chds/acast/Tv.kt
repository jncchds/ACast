package ua.pp.chds.acast

/** Something other than a Chromecast that plays our videos: a DLNA TV or a browser with the receiver page. */
interface Tv {
    val id: String
    val name: String
}

enum class Transport { PLAYING, PAUSED, STOPPED, BUSY }

/** What a TV is playing. A duration of 0 means live or not known. */
data class TvState(val tv: Tv, val title: String, val transport: Transport, val time: Int, val duration: Int)

/** Commands for what is playing, for [PlayerBar]. */
interface TvControls {
    fun playPause()
    fun seek(seconds: Int)
    fun stop()
}
