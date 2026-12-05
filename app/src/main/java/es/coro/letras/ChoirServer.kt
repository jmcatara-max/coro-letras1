package es.coro.letras

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

class ChoirServer(
    private val context: Context,
    port: Int = 8080
) : NanoHTTPD(port) {

    private val lock = Any()
    private val prefs = context.getSharedPreferences("app_debug", Context.MODE_PRIVATE)
    private val songsFile = File(context.filesDir, "songs.json")

    private val pin: String = prefs.getString("pin", null) ?: run {
        val generated = (1000..9999).random().toString()
        prefs.edit().putString("pin", generated).apply()
        generated
    }

    private var songs: MutableList<JSONObject> = loadInitialSongs()
    private var version: Long = 1L
    private var liveBlank: Boolean = true
    private var liveSongId: String? = null
    private var liveIdx: Int = 0
    private val singerSeen = HashMap<String, Long>()

    private fun loadInitialSongs(): MutableList<JSONObject> {
        val rawText = if (songsFile.exists()) {
            songsFile.readText(Charsets.UTF_8)
        } else {
            context.assets.open("songs.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val arr = JSONArray(rawText)
        val list = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (!obj.has("folder") || obj.optString("folder").isBlank()) {
                obj.put("folder", "General")
            }
            list.add(obj)
        }
        if (!songsFile.exists()) {
            writeSongsFile(list)
        }
        return list
    }

    private fun writeSongsFile(list: List<JSONObject>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        songsFile.writeText(arr.toString(2), Charsets.UTF_8)
    }

    private fun findSong(id: String?): JSONObject? {
        if (id.isNullOrBlank()) return null
        return songs.firstOrNull { it.optString("id") == id }
    }

    private fun stanzas(text: String): List<String> {
        return text.split(Regex("\\n\\s*\\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun bump() {
        version += 1
        (lock as Object).notifyAll()
    }

    private fun isAuthorized(session: IHTTPSession): Boolean {
        val sentPin = session.headers["x-pin"] ?: return false
        return sentPin == pin
    }

    private fun parseBody(session: IHTTPSession): JSONObject {
        val map = HashMap<String, String>()
        session.parseBody(map)
        val postData = map["postData"] ?: "{}"
        return JSONObject(postData)
    }

    private fun jsonResponse(
        status: Response.IStatus,
        body: String
    ): Response {
        val resp = newFixedLengthResponse(status, "application/json; charset=utf-8", body)
        resp.addHeader("Cache-Control", "no-store")
        return resp
    }

    private fun assetResponse(assetName: String, mimeType: String): Response {
        val text = context.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val resp = newFixedLengthResponse(Response.Status.OK, mimeType, text)
        resp.addHeader("Cache-Control", "no-store")
        return resp
    }

    private fun localUrls(): List<String> {
        val urls = ArrayList<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return urls
        while (interfaces.hasMoreElements()) {
            val ni = interfaces.nextElement()
            if (!ni.isUp || ni.isLoopback) continue
            val addrs = ni.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    urls.add("http://$ip:$listeningPort/cantante.html")
                }
            }
        }
        return urls
    }

    private fun snapshot(viewersCount: Int): JSONObject {
        val song = findSong(liveSongId)
        val allStanzas = if (song != null) stanzas(song.optString("text", "")) else emptyList()
        val safeIdx = if (allStanzas.isEmpty()) 0 else liveIdx.coerceIn(0, allStanzas.lastIndex)
        val current = if (song != null && allStanzas.isNotEmpty()) allStanzas[safeIdx] else ""
        val next = if (song != null && safeIdx + 1 < allStanzas.size) allStanzas[safeIdx + 1] else ""

        return JSONObject().apply {
            put("version", version)
            put("blank", liveBlank)
            put("songId", song?.optString("id") ?: JSONObject.NULL)
            put("title", song?.optString("title", "") ?: "")
            put("folder", song?.optString("folder", "General") ?: "General")
            put("idx", safeIdx)
            put("total", allStanzas.size)
            put("current", current)
            put("next", next)
            put("viewers", viewersCount)
        }
    }

    private fun activeViewers(now: Long): Int {
        val iterator = singerSeen.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value > 15_000L) {
                iterator.remove()
            }
        }
        return singerSeen.size
    }

    override fun serve(session: IHTTPSession): Response {
        synchronized(lock) {
            val uri = session.uri ?: "/"
            val method = session.method

            if (method == Method.GET) {
                return when (uri) {
                    "/", "/inicio.html" -> assetResponse("inicio.html", "text/html; charset=utf-8")
                    "/director" -> assetResponse("director.html", "text/html; charset=utf-8")
                    "/cantante.html" -> assetResponse("cantante.html", "text/html; charset=utf-8")
                    "/api/songs" -> {
                        val arr = JSONArray()
                        songs.forEach { arr.put(it) }
                        jsonResponse(Response.Status.OK, arr.toString())
                    }
                    "/api/info" -> {
                        val info = JSONObject().apply {
                            put("urls", JSONArray(localUrls()))
                            put("pin", pin)
                        }
                        jsonResponse(Response.Status.OK, info.toString())
                    }
                    "/api/poll" -> {
                        val params = session.parameters
                        val rol = params["rol"]?.firstOrNull() ?: "singer"
                        val cid = params["c"]?.firstOrNull() ?: "anon"
                        val clientVersion = params["v"]?.firstOrNull()?.toLongOrNull() ?: -1L
                        val now = System.currentTimeMillis()

                        if (rol == "singer") {
                            singerSeen[cid] = now
                        }

                        val deadline = now + 25_000L
                        while (version == clientVersion) {
                            val remaining = deadline - System.currentTimeMillis()
                            if (remaining <= 0L) break
                            (lock as Object).wait(remaining)
                        }

                        val viewers = activeViewers(System.currentTimeMillis())
                        jsonResponse(Response.Status.OK, snapshot(viewers).toString())
                    }
                    else -> jsonResponse(Response.Status.NOT_FOUND, """{"error":"No encontrado"}""")
                }
            }

            if (method == Method.POST) {
                if (!isAuthorized(session)) {
                    return jsonResponse(Response.Status.UNAUTHORIZED, """{"error":"PIN incorrecto"}""")
                }

                return when (uri) {
                    "/api/check" -> jsonResponse(Response.Status.OK, """{"ok":true}""")
                    "/api/show" -> {
                        val body = parseBody(session)
                        if (body.has("blank")) {
                            liveBlank = body.optBoolean("blank", false)
                        } else {
                            liveBlank = false
                        }
                        if (body.has("songId")) {
                            liveSongId = body.optString("songId").ifBlank { null }
                        }
                        if (body.has("idx")) {
                            liveIdx = body.optInt("idx", 0).coerceAtLeast(0)
                        }
                        bump()
                        jsonResponse(Response.Status.OK, """{"ok":true}""")
                    }
                    "/api/song/save" -> {
                        val body = parseBody(session)
                        val title = body.optString("title", "").trim()
                        if (title.isEmpty()) {
                            return jsonResponse(Response.Status.BAD_REQUEST, """{"error":"Falta el título"}""")
                        }
                        val folder = body.optString("folder", "General").trim().ifEmpty { "General" }
                        val text = body.optString("text", "")
                        val reqId = body.optString("id", "").trim()

                        val existingIndex = if (reqId.isNotEmpty()) {
                            songs.indexOfFirst { it.optString("id") == reqId }
                        } else {
                            -1
                        }

                        val songObj = if (existingIndex >= 0) {
                            songs[existingIndex].apply {
                                put("title", title)
                                put("folder", folder)
                                put("text", text)
                            }
                        } else {
                            val generatedId = if (reqId.isNotEmpty()) {
                                reqId
                            } else {
                                title.lowercase()
                                    .replace(Regex("[^a-z0-9]+"), "-")
                                    .trim('-') + "-" + UUID.randomUUID().toString().take(4)
                            }
                            JSONObject().apply {
                                put("id", generatedId)
                                put("title", title)
                                put("folder", folder)
                                put("text", text)
                            }.also { songs.add(it) }
                        }

                        writeSongsFile(songs)
                        bump()
                        jsonResponse(Response.Status.OK, songObj.toString())
                    }
                    "/api/song/delete" -> {
                        val body = parseBody(session)
                        val id = body.optString("id", "").trim()
                        val removed = songs.removeAll { it.optString("id") == id }
                        if (!removed) {
                            return jsonResponse(Response.Status.NOT_FOUND, """{"error":"Canción no encontrada"}""")
                        }
                        if (liveSongId == id) {
                            liveSongId = null
                            liveBlank = true
                            liveIdx = 0
                        }
                        writeSongsFile(songs)
                        bump()
                        jsonResponse(Response.Status.OK, """{"ok":true}""")
                    }
                    else -> jsonResponse(Response.Status.NOT_FOUND, """{"error":"No encontrado"}""")
                }
            }

            return jsonResponse(Response.Status.NOT_FOUND, """{"error":"No encontrado"}""")
        }
    }
}
