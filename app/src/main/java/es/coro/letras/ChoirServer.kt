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
 * Servidor del cancionero (Ministerio de Música Voces de Magdala), dentro de la app.
 * Sirve una sola pantalla (index.html) para todos. Solo quien manda la contraseña del
 * director puede crear/editar/borrar canciones y carpetas; los cambios llegan solos a todos
 * los demás (long-poll).
 */
@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
class ChoirServer(
    private val ctx: Context,
    private val port: Int
) : NanoHTTPD(port) {

    companion object {
        // Contraseña del director. Para cambiarla, edita este valor y vuelve a compilar.
        const val PIN = "2208"
    }

    private val lock = Object()
    private val songsFile = File(ctx.filesDir, "songs.json")
    private val foldersFile = File(ctx.filesDir, "folders.json")
    private var songs = JSONArray()
    private var folders = JSONArray()
    private var version = 1L
    private var rev = 1L
    private val seen = HashMap<String, Long>()
    private val fails = HashMap<String, MutableList<Long>>()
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

    private fun snapshot(): JSONObject =
        JSONObject().put("version", version).put("rev", rev).put("viewers", viewers())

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
        r.addHeader("Access-Control-Allow-Origin", "*")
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

    // 1 = contraseña correcta, 2 = demasiados intentos fallidos, 0 = no es director
    private fun adminStatus(s: IHTTPSession): Int {
        val given = s.headers["x-pin"]
        if (given.isNullOrEmpty()) return 0
        val ip = s.remoteIpAddress ?: ""
        val now = System.currentTimeMillis()
        synchronized(fails) {
            val recent = (fails[ip] ?: mutableListOf()).filter { now - it < 60000 }.toMutableList()
            if (recent.size >= 5) {
                fails[ip] = recent
                return 2
            }
            if (given == PIN) {
                fails.remove(ip)
                return 1
            }
            recent.add(now)
            fails[ip] = recent
            return 0
        }
    }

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
                get && uri == "/api/info" -> json(
                    JSONObject()
                        .put("urls", JSONArray(urls()))
                        .put("canEdit", adminStatus(session) == 1)
                        .toString()
                )
                else -> {
                    // Todo lo que sigue es solo para el director.
                    val st = adminStatus(session)
                    when {
                        st == 2 -> json("""{"error":"Demasiados intentos. Espera un minuto."}""", Response.Status.FORBIDDEN)
                        st != 1 -> json("""{"error":"Contraseña incorrecta"}""", Response.Status.UNAUTHORIZED)
                        post && uri == "/api/check" -> json("""{"ok":true}""")
                        post && uri == "/api/song/save" -> saveSong(body(session))
                        post && uri == "/api/song/delete" -> deleteSong(body(session))
                        post && uri == "/api/folder/save" -> saveFolder(body(session))
                        post && uri == "/api/folder/delete" -> deleteFolder(body(session))
                        else -> json("""{"error":"No encontrado"}""", Response.Status.NOT_FOUND)
                    }
                }
            }
        } catch (e: Exception) {
            json(JSONObject().put("error", e.message ?: "Error").toString(), Response.Status.BAD_REQUEST)
        }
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
