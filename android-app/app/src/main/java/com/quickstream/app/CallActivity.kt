package com.quickstream.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.quickstream.app.databinding.ActivityCallBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pantalla de la llamada de un amigo: suena (aceptar / rechazar) y, al aceptar, este
 * móvil entra como invitado en el directo del amigo, con su cámara y su micro, y ve
 * la cuadrícula con todos. Se abre desde la notificación de la llamada (ver Friends).
 */
class CallActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ACCEPT = "accept"
        const val EXTRA_DECLINE = "decline"
        private const val DEFAULT_SERVER_URL = "https://camstream-9ynp.onrender.com"
    }

    private lateinit var binding: ActivityCallBinding
    private var call: IncomingCall? = null
    private var inCall = false
    private var sawHost = false
    private var micOn = true

    private val askPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.all { it }) joinCall()
        else {
            Toast.makeText(this, "Hace falta la cámara y el micrófono para salir en el directo", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Que se vea y encienda la pantalla aunque el móvil esté bloqueado, como una llamada.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityCallBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Friends.init(this)

        binding.btnAccept.setOnClickListener { accept() }
        binding.btnDecline.setOnClickListener { decline() }
        binding.btnHangUp.setOnClickListener { hangUp() }
        binding.btnCallMic.setOnClickListener {
            micOn = !micOn
            GuestCall.setMicEnabled(micOn)
            renderButtons()
        }
        binding.btnCallFlip.setOnClickListener { GuestCall.switchCamera(!GuestCall.isFrontCamera) }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (inCall) hangUp() else decline() }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                GuestCall.state.collect { s ->
                    if (!inCall) return@collect
                    binding.callGrid.render(s.tiles)
                    renderButtons()
                    if (s.tiles.any { it.identity == "host" }) sawHost = true
                    // Quien emite ha terminado (o se ha ido): se cuelga solo.
                    val ended = (sawHost && s.tiles.none { it.identity == "host" }) ||
                        (!s.connected && s.error != null)
                    if (ended) {
                        Toast.makeText(this@CallActivity, s.error ?: "El directo ha terminado", Toast.LENGTH_LONG).show()
                        hangUp()
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Friends.incoming.collect { c ->
                    // La llamada se ha cancelado mientras sonaba.
                    if (!inCall && c == null && call != null) finish()
                }
            }
        }
        handle(intent)
    }

    // Mientras se ve esta pantalla, conectado: aceptar o rechazar llega al momento.
    override fun onStart() {
        super.onStart()
        val base = getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
            .getString("serverUrl", null)?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL
        Friends.acquire(base)
    }

    override fun onStop() {
        Friends.release()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        if (inCall) return
        val c = Friends.incoming.value
        if (c == null) { finish(); return }
        call = c
        binding.txtCaller.text = (Friends.nameOf(c.fromId) ?: c.fromName) + " te llama"
        when {
            intent.getBooleanExtra(EXTRA_DECLINE, false) -> decline()
            intent.getBooleanExtra(EXTRA_ACCEPT, false) -> accept()
        }
    }

    private fun accept() {
        val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) joinCall() else askPermissions.launch(missing.toTypedArray())
    }

    private fun decline() {
        call?.let { Friends.answer(it, accept = false) }
        finish()
    }

    private fun joinCall() {
        val c = call ?: return
        if (inCall) return
        inCall = true
        Friends.answer(c, accept = true)
        binding.ringButtons.visibility = View.GONE
        binding.txtCallInfo.text = "Entrando en el directo…"
        lifecycleScope.launch {
            val grant = withContext(Dispatchers.IO) { fetchGuestToken(c) }
            if (grant == null || grant.optString("token").isEmpty()) {
                val msg = grant?.optString("error")?.takeIf { it.isNotEmpty() } ?: "No se pudo entrar en el directo."
                Toast.makeText(this@CallActivity, msg, Toast.LENGTH_LONG).show()
                inCall = false
                finish()
                return@launch
            }
            binding.ringPanel.visibility = View.GONE
            binding.callGrid.visibility = View.VISIBLE
            binding.callBar.visibility = View.VISIBLE
            GuestCall.connect(this@CallActivity, grant.optString("url"), grant.optString("token")) {
                GuestCall.publish(front = true, mic = true, camera = true)
            }
            renderButtons()
        }
    }

    private fun fetchGuestToken(c: IncomingCall): JSONObject? = try {
        val base = getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
            .getString("serverUrl", null)?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL
        val conn = URL("$base/livekit/guest-token").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        val body = JSONObject().put("room", c.room).put("code", c.code).put("name", Friends.myName.ifEmpty { "Invitado" })
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val ok = conn.responseCode in 200..299
        val text = (if (ok) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}"
        JSONObject(text)
    } catch (e: Exception) {
        null
    }

    private fun renderButtons() {
        binding.btnCallMic.text = if (micOn) "🎙️" else "🔇"
        binding.btnCallMic.backgroundTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(this, if (micOn) R.color.state_on else R.color.state_off)
        )
    }

    private fun hangUp() {
        inCall = false
        binding.callGrid.clear()
        GuestCall.leave()
        finish()
    }

    override fun onDestroy() {
        if (isFinishing && inCall) { binding.callGrid.clear(); GuestCall.leave() }
        super.onDestroy()
    }
}
