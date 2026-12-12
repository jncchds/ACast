package ua.pp.chds.acast

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.io.IOException

/** "Play on another screen": shows how to open the receiver page there and waits until one connects. */
class ScreenDialog(private val activity: AppCompatActivity) {
    private val main = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private var known = emptySet<String>()
    private var onPick: ((Tv?) -> Unit)? = null
    private val giveUp: Runnable = Runnable { toast(R.string.screen_no_answer) }

    fun show(onCancel: () -> Unit = {}, onPick: (Tv?) -> Unit) {
        val address = try {
            PhoneRelay.startForScreens()
            LocalNet.wifiAddress() ?: throw IOException(activity.getString(R.string.relay_no_wifi))
        } catch (e: IOException) {
            Toast.makeText(activity, activity.getString(R.string.status_load_failed, e.message), Toast.LENGTH_LONG).show()
            onCancel()
            return
        }
        known = WebScreens.screens.map { it.id }.toSet()
        this.onPick = onPick
        val code = LocalNet.code(address, PhoneRelay.port)?.chunked(3)?.joinToString(" ") ?: activity.getString(R.string.screen_no_code)
        val page = BuildConfig.TV_PAGE.substringAfter("://")
        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.screen_title)
            .setMessage(activity.getString(R.string.screen_help, page, code, "http://$address:${PhoneRelay.port}"))
            .setPositiveButton(R.string.screen_scan, null)
            .setNegativeButton(android.R.string.cancel) { d, _ -> d.cancel() }
            .setOnCancelListener {
                close()
                onCancel()
            }
            .show()
            // Set here rather than in the builder, so scanning doesn't close the dialog.
            .also { d -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { scan() } }
    }

    private fun scan() {
        // Google Play services shows the camera, so the app needs no camera permission.
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(activity, options).startScan()
            .addOnSuccessListener { answer(it.rawValue.orEmpty()) }
            .addOnFailureListener { Toast.makeText(activity, it.message, Toast.LENGTH_LONG).show() }
    }

    /** The QR code came from another app: the next video goes to that screen. */
    fun pair(link: String) {
        if (dialog == null) show { tv ->
            Dlna.target = null
            WebScreens.target = tv as? WebScreen
            if (tv != null) Toast.makeText(activity, activity.getString(R.string.dlna_chosen, tv.name), Toast.LENGTH_LONG).show()
        }
        if (dialog != null) answer(link)
    }

    private fun answer(text: String) {
        val link = PairLink.parse(text) ?: return toast(R.string.screen_bad_qr)
        toast(R.string.screen_pairing)
        main.removeCallbacks(giveUp)
        main.postDelayed(giveUp, 15_000)
        // The scanner covered the app, which may have stopped the server.
        runCatching { PhoneRelay.startForScreens() }
        val port = PhoneRelay.port
        Thread { runCatching { link.answer(port) } }.start()
    }

    /** A screen that wasn't there before is the one the user just set up. */
    fun onScreens() {
        val open = dialog ?: return
        val screen = WebScreens.screens.firstOrNull { it.id !in known } ?: return
        val pick = onPick
        open.dismiss()
        close()
        pick?.invoke(screen)
    }

    private fun close() {
        main.removeCallbacks(giveUp)
        dialog = null
        onPick = null
    }

    private fun toast(text: Int) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
}
