package com.surveillance.audio

import android.app.Activity
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import android.net.Uri
import java.util.Locale

/**
 * App 內建播放器：以 MediaPlayer 播放錄音，不跳出到外部程式
 * （.aac 在很多裝置上沒有 App 接手，外部 intent 常常直接失敗）。
 * 對話框關閉（含按返回鍵）即停止並釋放，回到列表不會卡住。
 *
 * 接受 Uri 而非 File：錄音可能存在 App 私有目錄（File）、
 * 音樂資料夾（MediaStore Uri）或自訂資料夾（SAF Uri），三者都要能播。
 */
class AudioPlayerDialog(
    private val activity: Activity,
    private val uri: Uri,
    private val displayName: String
) {

    private var mp: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private lateinit var seekBar: SeekBar
    private lateinit var tvElapsed: TextView
    private lateinit var tvTotal: TextView
    private lateinit var btnPlayPause: MaterialButton
    private var userSeeking = false
    /** 是否已有一條進度更新迴圈在跑，避免每次「暫停→播放」都疊加一條。 */
    private var ticking = false

    private val tick = object : Runnable {
        override fun run() {
            val p = mp
            if (p == null) { ticking = false; return }
            try {
                // 暫停或播完就結束這條迴圈（不再續 post），由 startTicking() 重新啟動。
                if (!p.isPlaying) { ticking = false; return }
                if (!userSeeking) {
                    seekBar.progress = p.currentPosition
                    tvElapsed.text = fmt(p.currentPosition)
                }
            } catch (_: Exception) { ticking = false; return }
            handler.postDelayed(this, 500)
        }
    }

    /** 只在沒有迴圈在跑時才啟動，確保同時最多一條。 */
    private fun startTicking() {
        if (ticking) return
        ticking = true
        handler.post(tick)
    }

    fun show() {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_player, null)
        view.findViewById<TextView>(R.id.tvPlayerName).text = displayName
        seekBar = view.findViewById(R.id.seekBar)
        tvElapsed = view.findViewById(R.id.tvElapsed)
        tvTotal = view.findViewById(R.id.tvTotal)
        btnPlayPause = view.findViewById(R.id.btnPlayPause)

        val player = MediaPlayer()
        mp = player
        try {
            player.setDataSource(activity, uri)
            player.setOnPreparedListener {
                val dur = it.duration
                if (dur > 0) { seekBar.max = dur; tvTotal.text = fmt(dur) }
                else { seekBar.isEnabled = false; tvTotal.text = "--:--" }
                it.start()
                setPlayingUi(true)
                startTicking()
            }
            player.setOnCompletionListener {
                setPlayingUi(false)
                if (seekBar.max > 0) { seekBar.progress = seekBar.max; tvElapsed.text = tvTotal.text }
            }
            player.setOnErrorListener { _, _, _ ->
                Toast.makeText(activity, "播放失敗（檔案可能損毀或未閉合）", Toast.LENGTH_SHORT).show(); true
            }
            player.prepareAsync()
        } catch (e: Exception) {
            Toast.makeText(activity, "無法播放: ${e.message}", Toast.LENGTH_SHORT).show()
            release(); return
        }

        btnPlayPause.setOnClickListener {
            val p = mp ?: return@setOnClickListener
            try {
                if (p.isPlaying) {
                    p.pause(); setPlayingUi(false)   // tick 會自行結束
                } else {
                    // 播完後位置停在結尾，直接 start() 等於沒反應，要先回到開頭。
                    val dur = p.duration
                    if (dur > 0 && p.currentPosition >= dur - END_EPSILON_MS) p.seekTo(0)
                    p.start(); setPlayingUi(true); startTicking()
                }
            } catch (_: Exception) {}
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) tvElapsed.text = fmt(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                userSeeking = false
                try { mp?.seekTo(sb.progress) } catch (_: Exception) {}
            }
        })

        dialog = AlertDialog.Builder(activity)
            .setView(view)
            .setOnDismissListener { release() }
            .create()
        dialog?.window?.setBackgroundDrawableResource(R.color.card_bg)
        dialog?.show()
    }

    private fun setPlayingUi(playing: Boolean) {
        btnPlayPause.text = if (playing) "暫停" else "播放"
        btnPlayPause.setIconResource(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
    }

    private fun release() {
        ticking = false
        handler.removeCallbacks(tick)
        try { mp?.stop() } catch (_: Exception) {}
        try { mp?.release() } catch (_: Exception) {}
        mp = null
    }

    private fun fmt(ms: Int): String {
        val s = ms / 1000
        return String.format(Locale.getDefault(), "%02d:%02d", s / 60, s % 60)
    }

    private companion object {
        /** 判定「已播到結尾」的容差：MediaPlayer 的 currentPosition 不一定剛好等於 duration。 */
        const val END_EPSILON_MS = 50
    }
}
