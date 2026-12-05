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
 * Mismo servidor que server.js, pero dentro de la app. Sirve una sola pantalla (index.html)
 * para todos; el administrador (este móvil, o quien sepa el PIN) puede editar canciones y carpetas,
 * y todos los cambios se sincronizan con "long-poll".
 */
@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
class ChoirServer(
    private val ctx: Context,
    private val pin: String,
    private val port: Int
) : NanoHTTPD(port) {

    private val lock = Object()
    private val songsFile = File(ctx.filesDir, "songs.json")
    private val foldersFile = File(ctx.filesDir, "folders.json")
    private var songs = JSONArray()
    private var folders = JSONArray()
    private var liveSongId: String? = null
    private var liveIdx = 0
    private var liveBlank = true
    private var version = 1L
    private var rev = 1L
    private val seen = HashMap<String, Long>()
    private val activeMs = 30000L

    init {
        songs = try {
            val text = if (songsFile.exists()) songsFile.readText(Charsets.UTF_8)
            else ctx.assets.open("songs.json").bufferedReader(Charsets.UTF_8).readText()
            JSONArray(text)
        } catch (e: Exception) {
            JSONArray()
        }
        folders = try {
            if (foldersFile.exists()) JSONArray(foldersFile.readText(Charsets.UTF_8)) else JSONArray()
        } catch (e: Exception) {
            JSONArray()
        }
    }

    // ---------- estado ----------

    private fun saveSongs() = songsFile.writeText(songs.toString(), Charsets.UTF_8)
    private fun saveFolders() = foldersFile.writeText(folders.toString(), Charsets.UTF_8)

    private fun newId(): String = UUID.randomUUID().toString().take(8)

    private fun stanzas(text: String): List<String> =
        text.split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() }

    private fun find(arr: JSONArray, id: String?): JSONObject? {
        if (id.isNullOrEmpty()) return null
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.getString("id") == id) return o
        }
        return null
    }

    private fun viewers(): Int {
        val now = System.currentTimeMillis()
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value > activeMs) it.remove()
        }
        return seen.size
    }

    private fun snapshot(): JSONObject {
        val song = find(songs, liveSongId)
        val liveObj = JSONObject()
            .put("songId", if (song != null) song.getString("id") else JSONObject.NULL)
            .put("idx", liveIdx)
            .put("blank", liveBlank || song == null)
        return JSONObject()
            .put("version", version)
            .put("rev", rev)
            .put("live", liveObj)
            .put("viewers", viewers())
    }

    // Siempre dentro de synchronized(lock)
    private fun bump(dataChanged: Boolean) {
        version++
        if (dataChanged) rev++
        lock.notifyAll()
    }

    private fun touch(id: String) {
        if (id.isEmpty()) return
        val prev = seen[id]
        val now = System.currentTimeMillis()
        seen[id] = now
        if (prev == null || now - prev > activeMs) bump(false)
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

    // Administrador: este mismo móvil, o cualquiera que sepa el PIN.
    private fun isAdmin(s: IHTTPSession): Boolean = isLocal(s) || s.headers["x-pin"] == pin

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
                get && (uri == "/" || uri == "/director") -> html("index.html")
                get && uri == "/api/poll" -> poll(session)
                get && uri == "/api/data" -> synchronized(lock) {
                    json(JSONObject().put("rev", rev).put("songs", songs).put("folders", folders).toString())
                }
                get && uri == "/api/info" -> info(session)
                !isAdmin(session) -> json("""{"error":"PIN incorrecto"}""", Response.Status.UNAUTHORIZED)
                post && uri == "/api/check" -> json("""{"ok":true}""")
                post && uri == "/api/show" -> show(body(session))
                post && uri == "/api/song/save" -> saveSong(body(session))
                post && uri == "/api/song/delete" -> deleteSong(body(session))
                post && uri == "/api/folder/save" -> saveFolder(body(session))
                post && uri == "/api/folder/delete" -> deleteFolder(body(session))
                else -> json("""{"error":"No encontrado"}""", Response.Status.NOT_FOUND)
            }
        } catch (e: Exception) {
            json(JSONObject().put("error", e.message ?: "Error").toString(), Response.Status.BAD_REQUEST)
        }
    }

    private fun info(session: IHTTPSession): Response {
        val o = JSONObject()
            .put("urls", JSONArray(urls()))
            .put("canEdit", isAdmin(session))
        if (isLocal(session)) o.put("pin", pin)
        return json(o.toString())
    }

    // Espera (hasta 20 s) a que cambie algo y responde con el estado actual.
    private fun poll(session: IHTTPSession): Response {
        val p = session.parameters
        val v = p["v"]?.firstOrNull()?.toLongOrNull() ?: -1L
        val c = p["c"]?.firstOrNull() ?: ""
        synchronized(lock) {
            touch(c)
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
            val song = find(songs, b.optString("songId"))
                ?: return@synchronized json("""{"error":"Canción no encontrada"}""", Response.Status.NOT_FOUND)
            val n = stanzas(song.getString("text")).size
            liveSongId = song.getString("id")
            liveIdx = maxOf(0, minOf(n - 1, b.optInt("idx", 0)))
            liveBlank = n == 0
        }
        bump(false)
        json(snapshot().toString())
    }

    private fun saveSong(b: JSONObject): Response = synchronized(lock) {
        val title = b.optString("title").trim().take(120)
        val text = b.optString("text").replace("\r", "")
        if (title.isEmpty()) {
            return@synchronized json("""{"error":"Falta el título"}""", Response.Status.BAD_REQUEST)
        }
        val existing = find(songs, b.optString("id"))
        val song = existing ?: JSONObject().put("id", newId()).also { songs.put(it) }
        song.put("title", title)
        song.put("text", text)
        saveSongs()
        if (liveSongId == song.getString("id")) {
            liveIdx = minOf(liveIdx, maxOf(0, stanzas(text).size - 1))
        }
        bump(true)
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
        for (i in 0 until folders.length()) {
            val f = folders.getJSONObject(i)
            val old = f.getJSONArray("songIds")
            val nuevo = JSONArray()
            for (j in 0 until old.length()) if (old.getString(j) != id) nuevo.put(old.getString(j))
            f.put("songIds", nuevo)
        }
        if (liveSongId == id) {
            liveSongId = null
            liveIdx = 0
            liveBlank = true
        }
        saveSongs()
        saveFolders()
        bump(true)
        json("""{"ok":true}""")
    }

    private fun saveFolder(b: JSONObject): Response = synchronized(lock) {
        val name = b.optString("name").trim().take(80)
        if (name.isEmpty()) {
            return@synchronized json("""{"error":"Falta el nombre de la carpeta"}""", Response.Status.BAD_REQUEST)
        }
        val given = b.optJSONArray("songIds") ?: JSONArray()
        val ids = JSONArray()
        val added = HashSet<String>()
        for (i in 0 until given.length()) {
            val id = given.optString(i)
            if (find(songs, id) != null && added.add(id)) ids.put(id)
        }
        val existing = find(folders, b.optString("id"))
        val folder = existing ?: JSONObject().put("id", newId()).also { folders.put(it) }
        folder.put("name", name)
        folder.put("songIds", ids)
        saveFolders()
        bump(true)
        json(folder.toString())
    }

    private fun deleteFolder(b: JSONObject): Response = synchronized(lock) {
        val id = b.optString("id")
        val kept = JSONArray()
        for (i in 0 until folders.length()) {
            val f = folders.getJSONObject(i)
            if (f.getString("id") != id) kept.put(f)
        }
        folders = kept
        saveFolders()
        bump(true)
        json("""{"ok":true}""")
    }
}
