
package es.coro.letras

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Calendar
import java.util.UUID

class ChoirServer(
    private val context: Context,
    port: Int = 8080
) : NanoHTTPD(port) {

    private val lock = Any()

    private val prefs = context.getSharedPreferences(
        "choir_prefs",
        Context.MODE_PRIVATE
    )

    private val songsFile = File(context.filesDir, "songs.json")
    private val vespersFile = File(context.filesDir, "vespers_catholic.json")

    // IMPORTANTE: debe declararse antes de cargar las vísperas.
    private val dayKeys = listOf(
        "sunday",
        "monday",
        "tuesday",
        "wednesday",
        "thursday",
        "friday",
        "saturday"
    )

    private val appName: String = "Ministerio de Música Voces de Magdala"
    private val pin: String = "2208"

    private var songs: MutableList<JSONObject> = loadInitialSongs()
    private var vespersByDay: MutableMap<String, JSONObject> = loadInitialVespers()

    private var dayFolder: String? =
        prefs.getString("day_folder", null)?.trim()?.ifEmpty { null }

    private var version: Long = 1L
    private var liveBlank: Boolean = true
    private var liveSongId: String? = null
    private var liveIdx: Int = 0

    private val singerSeen = HashMap<String, Long>()

    private fun defaultVespersMap(): MutableMap<String, JSONObject> {
        val map = LinkedHashMap<String, JSONObject>()

        fun entry(dayName: String, title: String, summary: String): JSONObject {
            return JSONObject().apply {
                put("dayName", dayName)
                put("title", title)
                put("text", """
VÍSPERAS CATÓLICAS · $dayName ($title)

1. Introducción
Dios mío, ven en mi auxilio.
Señor, date prisa en socorrerme.
Gloria al Padre, y al Hijo, y al Espíritu Santo...

2. Himno de la tarde
Cae la tarde y el Señor reúne a su Iglesia en oración.

3. Salmodia y cántico
Alabanza a Dios por la jornada vivida y confianza en su misericordia.

4. Lectura breve y responsorio
Escucha de la Palabra del Señor y respuesta de la asamblea.

5. Cántico evangélico (Magníficat)
Proclama mi alma la grandeza del Señor... (con su antífona propia del día).

6. Preces y Padrenuestro
Súplicas por la Iglesia, el mundo y los hermanos, concluyendo con el Padrenuestro.

7. Oración conclusiva y despedida
Oración final de la tarde.
El Señor nos bendiga, nos guarde de todo mal y nos lleve a la vida eterna. Amén.

Notas del día: $summary
                """.trimIndent())
            }
        }

        map["sunday"] = entry(
            "Domingo",
            "Vísperas del Domingo",
            "Día del Señor y resurrección de Cristo."
        )

        map["monday"] = entry(
            "Lunes",
            "Vísperas de la Feria I · Semana I",
            "Inicio de la semana litúrgica."
        )

        map["tuesday"] = entry(
            "Martes",
            "Vísperas de la Feria II · Semana I",
            "Oración vespertina católica del martes."
        )

        map["wednesday"] = entry(
            "Miércoles",
            "Vísperas de la Feria III · Semana I",
            "Oración vespertina católica del miércoles."
        )

        map["thursday"] = entry(
            "Jueves",
            "Vísperas de la Feria IV · Semana I",
            "Día de acción de gracias eucarística."
        )

        map["friday"] = entry(
            "Viernes",
            "Vísperas de la Feria V · Semana I",
            "Memoria de la pasión redentora del Señor."
        )

        map["saturday"] = entry(
            "Sábado",
            "Vísperas del Sábado / I Vísperas del Domingo",
            "Preparación del día del Señor y memoria mariana."
        )

        return map
    }

    private fun loadInitialVespers(): MutableMap<String, JSONObject> {
        val base = defaultVespersMap()

        if (!vespersFile.exists()) {
            writeVespersFile(base)
            return base
        }

        return try {
            val root = JSONObject(vespersFile.readText(Charsets.UTF_8))

            for (key in dayKeys) {
                val obj = root.optJSONObject(key)

                if (obj != null) {
                    val fallback = base[key]!!

                    base[key] = JSONObject().apply {
                        put("dayName", obj.optString("dayName", fallback.optString("dayName")))
                        put("title", obj.optString("title", fallback.optString("title")))
                        put("text", obj.optString("text", fallback.optString("text")))
                    }
                }
            }

            base
        } catch (_: Exception) {
            base
        }
    }

    private fun writeVespersFile(map: Map<String, JSONObject>) {
        val root = JSONObject()

        for (key in dayKeys) {
            map[key]?.let { root.put(key, it) }
        }

        vespersFile.writeText(root.toString(2), Charsets.UTF_8)
    }

    private fun todayKey(): String {
        return when (Calendar.getInstance().get(Calendar.DAY_OF_WEEK)) {
            Calendar.SUNDAY -> "sunday"
            Calendar.MONDAY -> "monday"
            Calendar.TUESDAY -> "tuesday"
            Calendar.WEDNESDAY -> "wednesday"
            Calendar.THURSDAY -> "thursday"
            Calendar.FRIDAY -> "friday"
            Calendar.SATURDAY -> "saturday"
            else -> "sunday"
        }
    }

    private fun todayVespersJson(): JSONObject {
        val key = todayKey()
        val obj = vespersByDay[key] ?: defaultVespersMap()[key]!!

        return JSONObject().apply {
            put("dayKey", key)
            put("dayName", obj.optString("dayName", ""))
            put("title", obj.optString("title", ""))
            put("text", obj.optString("text", ""))
        }
    }

    private fun allVespersJson(): JSONObject {
        val root = JSONObject()

        for (key in dayKeys) {
            vespersByDay[key]?.let { root.put(key, it) }
        }

        return root
    }

    private fun normalizeFolders(rawFolders: List<String>): List<String> {
        val cleaned = rawFolders
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        return if (cleaned.isEmpty()) listOf("General") else cleaned
    }

    private fun extractFolders(obj: JSONObject): List<String> {
        val list = ArrayList<String>()
        val arr = obj.optJSONArray("folders")

        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty()) list.add(item)
            }
        }

        val singleFolder = obj.optString("folder", "").trim()

        if (singleFolder.isNotEmpty()) {
            list.add(singleFolder)
        }

        return normalizeFolders(list)
    }

    private fun applyFolders(obj: JSONObject, folderList: List<String>) {
        val normalized = normalizeFolders(folderList)
        obj.put("folders", JSONArray(normalized))
        obj.put("folder", normalized.first())
    }

    private fun loadInitialSongs(): MutableList<JSONObject> {
        val rawText = if (songsFile.exists()) {
            songsFile.readText(Charsets.UTF_8)
        } else {
            context.assets.open("songs.json")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }

        val arr = JSONArray(rawText)
        val list = ArrayList<JSONObject>(arr.length())

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            applyFolders(obj, extractFolders(obj))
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
        val sentPin = (
            session.headers["x-pin"]
                ?: session.headers["X-Pin"]
                ?: ""
            ).trim()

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
        val resp = newFixedLengthResponse(
            status,
            "application/json; charset=utf-8",
            body
        )

        resp.addHeader("Cache-Control", "no-store")
        return resp
    }

    private fun assetResponse(assetName: String, mimeType: String): Response {
        val text = context.assets.open(assetName)
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }

        val resp = newFixedLengthResponse(
            Response.Status.OK,
            mimeType,
            text
        )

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

    private fun dayFolderSongsArray(): JSONArray {
        val arr = JSONArray()
        val target = dayFolder

        if (target.isNullOrBlank()) return arr

        songs.forEach { obj ->
            val folders = extractFolders(obj)

            if (folders.contains(target)) {
                applyFolders(obj, folders)
                arr.put(obj)
            }
        }

        return arr
    }

    private fun snapshot(viewersCount: Int): JSONObject {
        val song = findSong(liveSongId)

        val allStanzas = if (song != null) {
            stanzas(song.optString("text", ""))
        } else {
            emptyList()
        }

        val safeIdx = if (allStanzas.isEmpty()) {
            0
        } else {
            liveIdx.coerceIn(0, allStanzas.lastIndex)
        }

        val current = if (song != null && allStanzas.isNotEmpty()) {
            allStanzas[safeIdx]
        } else {
            ""
        }

        val next = if (song != null && safeIdx + 1 < allStanzas.size) {
            allStanzas[safeIdx + 1]
        } else {
            ""
        }

        val songFolders = if (song != null) {
            extractFolders(song)
        } else {
            listOf("General")
        }

        return JSONObject().apply {
            put("version", version)
            put("blank", liveBlank)
            put("songId", song?.optString("id") ?: JSONObject.NULL)
            put("title", song?.optString("title", "") ?: "")
            put("fullText", song?.optString("text", "") ?: "")
            put("folder", songFolders.first())
            put("folders", JSONArray(songFolders))
            put("dayFolder", dayFolder ?: JSONObject.NULL)
            put("daySongs", dayFolderSongsArray())
            put("todayVespers", todayVespersJson())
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

                    "/", "/inicio.html" ->
                        assetResponse("inicio.html", "text/html; charset=utf-8")

                    "/director" ->
                        assetResponse("director.html", "text/html; charset=utf-8")

                    "/cantante.html" ->
                        assetResponse("cantante.html", "text/html; charset=utf-8")

                    "/api/songs" -> {
                        val arr = JSONArray()

                        songs.forEach { obj ->
                            applyFolders(obj, extractFolders(obj))
                            arr.put(obj)
                        }

                        jsonResponse(Response.Status.OK, arr.toString())
                    }

                    "/api/vespers" -> {
                        val resp = JSONObject().apply {
                            put("today", todayVespersJson())
                            put("days", allVespersJson())
                        }

                        jsonResponse(Response.Status.OK, resp.toString())
                    }

                    "/api/info" -> {
                        val info = JSONObject().apply {
                            put("appName", appName)
                            put("urls", JSONArray(localUrls()))
                            put("pin", pin)
                            put("dayFolder", dayFolder ?: JSONObject.NULL)
                        }

                        jsonResponse(Response.Status.OK, info.toString())
                    }

                    "/api/poll" -> {
                        val params = session.parameters
                        val rol = params["rol"]?.firstOrNull() ?: "singer"
                        val cid = params["c"]?.firstOrNull() ?: "anon"
                        val clientVersion =
                            params["v"]?.firstOrNull()?.toLongOrNull() ?: -1L

                        val now = System.currentTimeMillis()

                        if (rol == "singer") {
                            singerSeen[cid] = now
                        }

                        val deadline = now + 25_000L

                        while (version == clientVersion) {
                            val remaining =
                                deadline - System.currentTimeMillis()

                            if (remaining <= 0L) break

                            (lock as Object).wait(remaining)
                        }

                        val viewers = activeViewers(System.currentTimeMillis())

                        jsonResponse(
                            Response.Status.OK,
                            snapshot(viewers).toString()
                        )
                    }

                    else -> jsonResponse(
                        Response.Status.NOT_FOUND,
                        """{"error":"No encontrado"}"""
                    )
                }
            }

            if (method == Method.POST) {

                if (!isAuthorized(session)) {
                    return jsonResponse(
                        Response.Status.UNAUTHORIZED,
                        """{"error":"Contraseña incorrecta"}"""
                    )
                }

                return when (uri) {

                    "/api/check" ->
                        jsonResponse(Response.Status.OK, """{"ok":true}""")

                    "/api/vespers/save" -> {
                        val body = parseBody(session)

                        val dayKey = body.optString(
                            "dayKey",
                            todayKey()
                        ).trim().lowercase()

                        if (dayKey !in dayKeys) {
                            return jsonResponse(
                                Response.Status.BAD_REQUEST,
                                """{"error":"Día no válido"}"""
                            )
                        }

                        val currentEntry =
                            vespersByDay[dayKey] ?: defaultVespersMap()[dayKey]!!

                        val title = body.optString(
                            "title",
                            currentEntry.optString("title")
                        ).trim()

                        val text = body.optString(
                            "text",
                            currentEntry.optString("text")
                        )

                        vespersByDay[dayKey] = JSONObject().apply {
                            put("dayName", currentEntry.optString("dayName"))
                            put(
                                "title",
                                if (title.isEmpty()) {
                                    currentEntry.optString("title")
                                } else {
                                    title
                                }
                            )
                            put("text", text)
                        }

                        writeVespersFile(vespersByDay)
                        bump()

                        jsonResponse(Response.Status.OK, """{"ok":true}""")
                    }

                    "/api/day-folder" -> {
                        val body = parseBody(session)
                        val folderVal = body.optString("folder", "").trim()

                        dayFolder = folderVal.ifEmpty { null }

                        prefs.edit()
                            .putString("day_folder", dayFolder)
                            .apply()

                        bump()

                        jsonResponse(
                            Response.Status.OK,
                            """{"ok":true,"dayFolder":${if (dayFolder != null) JSONObject.quote(dayFolder) else "null"}}"""
                        )
                    }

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
                            return jsonResponse(
                                Response.Status.BAD_REQUEST,
                                """{"error":"Falta el título"}"""
                            )
                        }

                        val folderList = extractFolders(body)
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
                                applyFolders(this, folderList)
                                put("text", text)
                            }

                        } else {

                            val generatedId = if (reqId.isNotEmpty()) {
                                reqId
                            } else {
                                title.lowercase()
                                    .replace(Regex("[^a-z0-9]+"), "-")
                                    .trim('-') + "-" +
                                    UUID.randomUUID().toString().take(4)
                            }

                            JSONObject().apply {
                                put("id", generatedId)
                                put("title", title)
                                applyFolders(this, folderList)
                                put("text", text)
                            }.also {
                                songs.add(it)
                            }
                        }

                        writeSongsFile(songs)
                        bump()

                        jsonResponse(Response.Status.OK, songObj.toString())
                    }

                    "/api/song/folders" -> {
                        val body = parseBody(session)
                        val id = body.optString("id", "").trim()

                        val song = findSong(id)
                            ?: return jsonResponse(
                                Response.Status.NOT_FOUND,
                                """{"error":"Canción no encontrada"}"""
                            )

                        val folderList = extractFolders(body)

                        applyFolders(song, folderList)
                        writeSongsFile(songs)
                        bump()

                        jsonResponse(Response.Status.OK, song.toString())
                    }

                    "/api/song/delete" -> {
                        val body = parseBody(session)
                        val id = body.optString("id", "").trim()

                        val removed = songs.removeAll {
                            it.optString("id") == id
                        }

                        if (!removed) {
                            return jsonResponse(
                                Response.Status.NOT_FOUND,
                                """{"error":"Canción no encontrada"}"""
                            )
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

                    else -> jsonResponse(
                        Response.Status.NOT_FOUND,
                        """{"error":"No encontrado"}"""
                    )
                }
            }

            return jsonResponse(
                Response.Status.NOT_FOUND,
                """{"error":"No encontrado"}"""
            )
        }
    }
}
