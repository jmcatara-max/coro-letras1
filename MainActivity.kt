package es.coro.letras

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import fi.iki.elonen.NanoHTTPD
import java.util.Random

/**
 * Arranca el servidor dentro de la app y muestra la pantalla del director.
 * Los coristas no instalan nada: abren en su navegador la dirección que aparece arriba.
 */
class MainActivity : Activity() {

    private var server: ChoirServer? = null
    private lateinit var web: WebView
    private val port = 8080

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Mientras la app esté abierta, la pantalla no se apaga (si se apagase, el servidor podría dormirse).
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val prefs = getSharedPreferences("coro", MODE_PRIVATE)
        val pin = prefs.getString("pin", null) ?: run {
            val nuevo = (1000 + Random().nextInt(9000)).toString()
            prefs.edit().putString("pin", nuevo).apply()
            nuevo
        }

        try {
            server = ChoirServer(applicationContext, pin, port).also {
                it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "No se pudo iniciar el servidor: ${e.message}", Toast.LENGTH_LONG).show()
        }

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        // La pantalla del director usa confirm()/alert(); en WebView hay que mostrarlos a mano.
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("Aceptar") { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("Aceptar") { _, _ -> result.confirm() }
                    .setNegativeButton("Cancelar") { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }
        }
        setContentView(web)
        web.loadUrl("http://localhost:$port/director")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        server?.stop()
        web.destroy()
        super.onDestroy()
    }
}
