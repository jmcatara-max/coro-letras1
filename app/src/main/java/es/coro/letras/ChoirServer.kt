package es.coro.letras

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

/**
 * Mismo servidor que server.js, pero dentro de la app: sirve las dos pantallas
 * (/ para coristas, /director) y sincroniza la letra con "long-poll".
 */
@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
class ChoirServer(
    private val ctx: Context,
    private val pin: String,
    private val port: Int
) : NanoHTTPD(port) {

    private val lock = Object()
    private val file = File(ctx.filesDir, "songs.json")
    private var songs = JSONArray()
    private var liveSongId: String? = null
    private var liveIdx = 0
    private var liveBlank = true
    private var version = 1L
    private val seen = HashMap<String, Pair<Long, Boolean>>()
    private val activeMs = 30000L

    init {
        songs = try {
            val text = if (file.exists()) file.readText(Charsets.UTF_8)
            else ctx.assets.open("songs.json").bufferedReader(Charsets.UTF_8).readText()
            JSONArray(text)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    // ---------- estado ----------

    private fun saveSongs() = file.writeText(songs.toString(), Charsets.UTF_8)

    private fun stanzas(text: String): List<String> =
        text.split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() }

    private fun findSong(id: String?): JSONObject? {
        if (id.isNullOrEmpty()) return null
        for (i in 0 until songs.length()) {
            val s = songs.getJSONObject(i)
            if (s.getString("id") == id) return s
        }
        return null
    }

    private fun viewers(): Int {
        val now = System.currentTimeMillis()
        var n = 0
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value.first > activeMs) it.remove() else if (e.value.second) n++
        }
        return n
    }

    private fun snapshot(): JSONObject {
        val song = findSong(liveSongId)
        val st = if (song != null) stanzas(song.getString("text")) else emptyList()
        val blank = liveBlank || song == null
        return JSONObject()
            .put("version", version)
            .put("songId", if (song != null) song.getString("id") else JSONObject.NULL)
            .put("title", song?.getString("title") ?: "")
            .put("blank", blank)
            .put("idx", liveIdx)
            .put("total", st.size)
            .put("current", if (blank) "" else st.getOrElse(liveIdx) { "" })
            .put("next", if (blank) "" else st.getOrElse(liveIdx + 1) { "" })
            .put("viewers", viewers())
    }

    // Siempre dentro de synchronized(lock)
    private fun bump() {
        version++
        lock.notifyAll()
    }

    private fun touch(id: String, singer: Boolean) {
        if (id.isEmpty()) return
        val prev = seen[id]
        val now = System.currentTimeMillis()
        val isNew = prev == null || now - prev.first > activeMs
        seen[id] = Pair(now, singer)
        if (isNew) bump()
    }

    // ---------- utilidades HTTP ----------

    private fun json(body: String, status: Response.Status = Response.Status.OK): Response {
        val r = newFixedLengthResponse(status, "application/json; charset=utf-8", body)
        r.addHeader("Cache-Control", "no-store")
        return r
    }

    private fun html(name: String): Response {
        val text = ctx.assets.open(name).bufferedReader(Charsets.UTF_8).readText()
        val r = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", text)
        r.addHeader("Cache-Control", "no-store")
        return r
    }

    private fun body(session: IHTTPSession): JSONObject {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val raw = files["postData"] ?: return JSONObject()
        return JSONObject(raw)
    }

    private fun isLocal(s: IHTTPSession): Boolean {
        val ip = s.remoteIpAddress ?: ""
        return ip == "127.0.0.1" || ip == "::1" || ip == "0:0:0:0:0:0:0:1" || ip.startsWith("::ffff:127.")
    }

    // Director: desde este mismo móvil sin PIN; desde otro aparato, con PIN.
    private fun isAllowed(s: IHTTPSession): Boolean = isLocal(s) || s.headers["x-pin"] == pin

    fun urls(): List<String> {
        val out = ArrayList<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) {
                    if (a is Inet4Address && !a.isLoopbackAddress) out.add("http://${a.hostAddress}:$port")
                }
            }
        } catch (e: Exception) {
            // sin red: lista vacía
        }
        return out
    }

    // ---------- rutas ----------

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val get = session.method == Method.GET
        val post = session.method == Method.POST
        return try {
            when {
                get && (uri == "/" || uri == "/director") ->
                    html(if (uri == "/") "cantante.html" else "director.html")
                get && uri == "/api/poll" -> poll(session)
                get && uri == "/api/songs" -> synchronized(lock) { json(songs.toString()) }
                get && uri == "/api/info" -> info(session)
                !isAllowed(session) -> json("""{"error":"PIN incorrecto"}""", Response.Status.UNAUTHORIZED)
                post && uri == "/api/check" -> json("""{"ok":true}""")
                post && uri == "/api/show" -> show(body(session))
                post && uri == "/api/song/save" -> saveSong(body(session))
                post && uri == "/api/song/delete" -> deleteSong(body(session))
                else -> json("""{"error":"No encontrado"}""", Response.Status.NOT_FOUND)
            }
        } catch (e: Exception) {
            json(JSONObject().put("error", e.message ?: "Error").toString(), Response.Status.BAD_REQUEST)
        }
    }

    private fun info(session: IHTTPSession): Response {
        val o = JSONObject().put("urls", JSONArray(urls()))
        if (isLocal(session)) o.put("pin", pin)
        return json(o.toString())
    }

    // Espera (hasta 20 s) a que cambie algo y responde con el estado actual.
    private fun poll(session: IHTTPSession): Response {
        val p = session.parameters
        val v = p["v"]?.firstOrNull()?.toLongOrNull() ?: -1L
        val c = p["c"]?.firstOrNull() ?: ""
        val singer = p["rol"]?.firstOrNull() != "director"
        synchronized(lock) {
            touch(c, singer)
            val deadline = System.currentTimeMillis() + 20000
            while (v == version) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                try {
                    lock.wait(left)
                } catch (e: InterruptedException) {
                    break
                }
            }
            return json(snapshot().toString())
        }
    }

    private fun show(b: JSONObject): Response = synchronized(lock) {
        if (b.optBoolean("blank", false)) {
            liveBlank = true
        } else {
            val song = findSong(b.optString("songId"))
                ?: return@synchronized json("""{"error":"Canción no encontrada"}""", Response.Status.NOT_FOUND)
            val n = stanzas(song.getString("text")).size
            liveSongId = song.getString("id")
            liveIdx = maxOf(0, minOf(n - 1, b.optInt("idx", 0)))
            liveBlank = n == 0
        }
        bump()
        json(snapshot().toString())
    }

    private fun saveSong(b: JSONObject): Response = synchronized(lock) {
        val title = b.optString("title").trim().take(120)
        val text = b.optString("text").replace("\r", "")
        if (title.isEmpty()) {
            return@synchronized json("""{"error":"Falta el título"}""", Response.Status.BAD_REQUEST)
        }
        val existing = findSong(b.optString("id"))
        val song = existing ?: JSONObject()
            .put("id", UUID.randomUUID().toString().take(8))
            .also { songs.put(it) }
        song.put("title", title)
        song.put("text", text)
        saveSongs()
        if (liveSongId == song.getString("id")) {
            liveIdx = minOf(liveIdx, maxOf(0, stanzas(text).size - 1))
        }
        bump()
        json(song.toString())
    }

    private fun deleteSong(b: JSONObject): Response = synchronized(lock) {
        val id = b.optString("id")
        val kept = JSONArray()
        for (i in 0 until songs.length()) {
            val s = songs.getJSONObject(i)
            if (s.getString("id") != id) kept.put(s)
        }
        songs = kept
        if (liveSongId == id) {
            liveSongId = null
            liveIdx = 0
            liveBlank = true
        }
        saveSongs()
        bump()
        json("""{"ok":true}""")
    }
}
