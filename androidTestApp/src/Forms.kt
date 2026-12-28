package no.rosbach.pass.test

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** A login form as another app has it, in a process of its own. Its button ends it, as after a login. */
class NativeFormActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val user = EditText(this).apply {
            hint = USER
            isSingleLine = true
            setAutofillHints(View.AUTOFILL_HINT_USERNAME)
        }
        val password = EditText(this).apply {
            hint = PASSWORD
            // Shown, so that a self-test can read it.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
        }
        val padding = resources.displayMetrics.heightPixels / 6
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, padding, 0, 0)
            addView(user, MATCH_PARENT, WRAP_CONTENT)
            addView(password, MATCH_PARENT, WRAP_CONTENT)
            addView(Button(context).apply { text = LOG_IN; setOnClickListener { finish() } })
        }
        setContentView(form)
    }

    companion object {
        const val USER = "Native user"
        const val PASSWORD = "Native password"
        const val LOG_IN = "Log in"
    }
}

/** Shows a page of [FormServer], in the same process as [NativeFormActivity]. It is no browser that anyone trusts. */
class WebFormActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val page = WebView(this).apply {
            webViewClient = WebViewClient()
            settings.javaScriptEnabled = true
            loadUrl(checkNotNull(intent.dataString))
        }
        setContentView(page)
    }

    companion object {
        fun intent(context: Context, url: String): Intent =
            Intent(context, WebFormActivity::class.java).setData(Uri.parse(url))
    }
}

/**
 * Pages with login forms, at `localhost` and at `127.0.0.1`, which are two sites. In the page, `OTHER` is where the
 * other one is.
 */
class FormServer(private val pages: Map<String, String>) : AutoCloseable {
    private val socket = ServerSocket(0, BACKLOG, InetAddress.getByName(OTHER_HOST))

    init {
        val _ = thread(isDaemon = true) {
            try {
                while (true) socket.accept().use(::answer)
            } catch (_: IOException) {
                // It was closed.
            }
        }
    }

    fun url(page: String): String = "http://$HOST:${socket.localPort}/$page"

    private fun answer(client: Socket) = try {
        val request = client.getInputStream().bufferedReader().readLine().orEmpty()
        val name = request.split(' ').getOrElse(1) { "" }.removePrefix("/").substringBefore('?')
        val page = pages[name]?.replace("OTHER", "http://$OTHER_HOST:${socket.localPort}")
        val body = "<!DOCTYPE html><meta name=viewport content='width=device-width'>$page".encodeToByteArray()
        val status = if (page == null) "404 Not Found" else "200 OK"
        val head = "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        client.getOutputStream().write(head.encodeToByteArray() + body)
    } catch (_: IOException) {
        // The web view asked for something, and then didn't want it.
    }

    override fun close() = socket.close()

    companion object {
        const val HOST = "localhost"
        const val OTHER_HOST = "127.0.0.1"
        private const val BACKLOG = 10
    }
}
