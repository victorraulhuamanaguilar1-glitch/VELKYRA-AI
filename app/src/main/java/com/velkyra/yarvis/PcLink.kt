package com.velkyra.yarvis

import android.content.Context
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/**
 * Control de la laptop por voz con «VELKYRA PC Link» (programa para Windows), dentro del wifi de la casa.
 * Busca la laptop en la red, se conecta con el código de 6 números y le manda órdenes.
 */
object PcLink {

    private const val PUERTO_UDP = 47800
    private const val PUERTO_HTTP = 47801
    const val DESCARGA = "https://github.com/victorraulhuamanaguilar1-glitch/VELKYRA-AI/releases/latest/download/VELKYRA_PC_Link.exe"

    private fun sp() = Yarvis.ctx.getSharedPreferences("yarvis", Context.MODE_PRIVATE)

    val conectada get() = sp().getString("pc_token", "").orEmpty().isNotBlank()
    val nombre get() = sp().getString("pc_nombre", "su laptop").orEmpty()
    private val ip get() = sp().getString("pc_ip", "").orEmpty()

    /** Busca la laptop en el wifi. Devuelve (ip, nombre) o null. Se llama desde un hilo secundario. */
    fun buscar(): Pair<String, String>? {
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 1500
                val msg = "VELKYRA_PC?".toByteArray()
                val buf = ByteArray(256)
                repeat(3) {
                    s.send(DatagramPacket(msg, msg.size, InetAddress.getByName("255.255.255.255"), PUERTO_UDP))
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        val t = String(p.data, 0, p.length)
                        if (t.startsWith("VELKYRA_PC|")) return p.address.hostAddress.orEmpty() to t.split("|").getOrElse(1) { "laptop" }
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
        return null
    }

    /** Se conecta con el código de 6 números que muestra la laptop. Devuelve null si salió bien, o el problema. */
    fun emparejar(ipPc: String, nombrePc: String, pin: String): String? = try {
        val r = post(ipPc, "/emparejar", JSONObject().put("pin", pin).put("telefono", "ODÍN de ${Prefs.nombre.ifBlank { "su celular" }}"))
        if (r.optBoolean("ok")) {
            sp().edit().putString("pc_ip", ipPc).putString("pc_nombre", r.optString("nombre", nombrePc)).putString("pc_token", r.getString("token")).apply()
            null
        } else r.optString("msg", "Código incorrecto")
    } catch (e: Exception) { "No pude conectarme con la laptop." }

    fun desconectar() = sp().edit().remove("pc_token").remove("pc_ip").remove("pc_nombre").apply()

    /** Manda una orden. Si cambió la IP de la laptop, la vuelve a buscar. Se llama desde un hilo secundario. */
    fun orden(accion: String, valor: String = ""): String {
        val tr = Prefs.trato
        if (!conectada) return "Aún no he conectado su laptop, $tr. Instale VELKYRA PC Link en la laptop y diga: conecta con mi laptop."
        val cuerpo = JSONObject().put("token", sp().getString("pc_token", "")).put("accion", accion).put("valor", valor)
        fun intentar(direccion: String): String? = try {
            val r = post(direccion, "/orden", cuerpo)
            r.optString("msg").ifBlank { "Listo." }
        } catch (e: java.io.IOException) {
            if (e.message?.contains("403") == true) "La laptop ya no reconoce este celular, $tr. Vuelva a conectarla." else null
        } catch (_: Exception) { null }
        intentar(ip)?.let { return it }
        val nueva = buscar() ?: return "No encuentro su laptop en el wifi, $tr. Revise que esté encendida, en la misma red y con VELKYRA PC Link abierto."
        sp().edit().putString("pc_ip", nueva.first).apply()
        return intentar(nueva.first) ?: "Su laptop no respondió, $tr."
    }

    // --- Pantalla, control, archivos y eventos (PC Link 2) ---------------------------------------

    private val token get() = sp().getString("pc_token", "").orEmpty()
    private fun base() = "http://$ip:$PUERTO_HTTP"

    /** Captura de la pantalla de la laptop (JPEG). Se llama desde un hilo secundario. */
    fun pantalla(ancho: Int = 1280, calidad: Int = 55): ByteArray? = try {
        val c = URL("${base()}/pantalla?token=$token&ancho=$ancho&calidad=$calidad").openConnection() as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 8000
        try { if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null } finally { c.disconnect() }
    } catch (_: Exception) { null }

    /** Mouse y teclado: {"tipo":"clic","x":0.5,"y":0.5} · {"tipo":"texto","texto":"hola"} · {"tipo":"tecla","tecla":"ctrl+s"}. */
    fun control(datos: JSONObject): Boolean = try {
        post(ip, "/control", datos.put("token", token)).optBoolean("ok")
    } catch (_: Exception) { false }

    /** Manda un archivo a la laptop (queda en Descargas › Del celular). Devuelve el mensaje de la laptop o null si falló. */
    fun subir(nombre: String, entrada: java.io.InputStream, tam: Long): String? {
        val nom = android.net.Uri.encode(nombre)
        fun intentar(direccion: String): String? = try {
            val c = URL("http://$direccion:$PUERTO_HTTP/subir?token=$token&nombre=$nom").openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"
                c.doOutput = true
                c.connectTimeout = 4000
                c.readTimeout = 120000
                if (tam > 0) c.setFixedLengthStreamingMode(tam) else c.setChunkedStreamingMode(64 * 1024)
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.outputStream.use { o -> entrada.copyTo(o, 64 * 1024) }
                if (c.responseCode == 200) JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("msg", "Enviado.") else null
            } finally { c.disconnect() }
        } catch (_: Exception) { null }
        return intentar(ip)
    }

    /** Se asegura de saber la IP actual de la laptop (por si el router la cambió). */
    fun ubicar(): Boolean {
        if (!conectada) return false
        if (estaEnLinea(ip)) return true
        val n = buscar() ?: return false
        sp().edit().putString("pc_ip", n.first).apply()
        return true
    }

    private fun estaEnLinea(direccion: String): Boolean = try {
        val c = URL("http://$direccion:$PUERTO_HTTP/estado").openConnection() as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 2000
        try { c.responseCode == 200 } finally { c.disconnect() }
    } catch (_: Exception) { false }

    /** Descarga un archivo que la laptop ofreció. */
    fun descargar(id: String, destino: java.io.File): Boolean = try {
        val c = URL("${base()}/descargar?token=$token&id=$id").openConnection() as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 120000
        try {
            if (c.responseCode == 200) { c.inputStream.use { i -> destino.outputStream().use { i.copyTo(it) } }; true } else false
        } finally { c.disconnect() }
    } catch (_: Exception) { false }

    /** Espera (hasta 25 s) a que pase algo en la laptop. Null si no hay conexión. */
    fun esperar(): JSONObject? = try {
        val c = URL("${base()}/esperar?token=$token").openConnection() as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 35000
        try {
            when (c.responseCode) {
                200 -> JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                403 -> JSONObject().put("tipo", "sin_permiso")
                else -> null
            }
        } finally { c.disconnect() }
    } catch (_: Exception) { null }

    /** Le manda a la laptop lo que ODÍN respondió (lo muestra y lo dice con su voz). */
    fun responder(texto: String) {
        try { post(ip, "/respuesta", JSONObject().put("token", token).put("texto", texto).put("hablar", true)) } catch (_: Exception) {}
    }

    /** Orden con datos extra (título de un documento, aviso…). Se llama desde un hilo secundario. */
    fun ordenCon(accion: String, valor: String, extra: Map<String, String>): String {
        val j = JSONObject().put("token", token).put("accion", accion).put("valor", valor)
        for ((k, v) in extra) j.put(k, v)
        return try { post(ip, "/orden", j).optString("msg") } catch (_: Exception) {
            if (ubicar()) try { post(ip, "/orden", j).optString("msg") } catch (_: Exception) { "Su laptop no respondió, ${Prefs.trato}." }
            else "No encuentro su laptop en el wifi, ${Prefs.trato}."
        }
    }

    private fun post(direccion: String, ruta: String, cuerpo: JSONObject): JSONObject {
        val c = URL("http://$direccion:$PUERTO_HTTP$ruta").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 3000
            c.readTimeout = 15000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(cuerpo.toString().toByteArray(Charsets.UTF_8)) }
            val codigo = c.responseCode
            val txt = (if (codigo in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (codigo == 403 && ruta == "/orden") throw java.io.IOException("403")
            return JSONObject(txt.ifBlank { "{}" })
        } finally { c.disconnect() }
    }
}
