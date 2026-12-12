package ua.pp.chds.acast

import android.view.View
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView

/** The bar at the bottom of the screen that controls what a DLNA TV or another screen is playing. Hidden when nothing plays. */
class PlayerBar(private val bar: View) {
    private val title = bar.findViewById<TextView>(R.id.dlna_title)
    private val status = bar.findViewById<TextView>(R.id.dlna_status)
    private val playPause = bar.findViewById<ImageButton>(R.id.dlna_play_pause)
    private val seekRow = bar.findViewById<View>(R.id.dlna_seek_row)
    private val seek = bar.findViewById<SeekBar>(R.id.dlna_seek)
    private val time = bar.findViewById<TextView>(R.id.dlna_time)
    private val duration = bar.findViewById<TextView>(R.id.dlna_duration)
    private var dragging = false
    private var controls: TvControls? = null

    init {
        playPause.setOnClickListener { controls?.playPause() }
        bar.findViewById<View>(R.id.dlna_stop).setOnClickListener { controls?.stop() }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) time.text = format(progress)
            }

            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                controls?.seek(bar.progress)
            }
        })
    }

    fun show(state: TvState?, controls: TvControls) {
        this.controls = controls
        bar.visibility = if (state == null) View.GONE else View.VISIBLE
        if (state == null) {
            dragging = false
            return
        }
        val playing = state.transport == Transport.PLAYING
        val text = when (state.transport) {
            Transport.PLAYING -> R.string.dlna_playing
            Transport.PAUSED -> R.string.dlna_paused
            else -> R.string.dlna_loading
        }
        title.text = state.title
        status.text = bar.context.getString(text, state.tv.name)
        playPause.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        playPause.contentDescription = bar.context.getString(if (playing) R.string.pause else R.string.play)
        playPause.isEnabled = state.transport != Transport.BUSY

        seekRow.visibility = if (state.duration > 0) View.VISIBLE else View.GONE
        if (dragging) return
        seek.max = state.duration
        seek.progress = state.time
        time.text = format(state.time)
        duration.text = format(state.duration)
    }

    private fun format(seconds: Int) = DlnaClient.formatTime(seconds).removePrefix("00:")
}
