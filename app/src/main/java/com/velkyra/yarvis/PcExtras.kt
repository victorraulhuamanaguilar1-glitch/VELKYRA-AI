package com.velkyra.yarvis

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import java.io.File

/** «Compartir → Enviar a mi laptop»: fotos, videos, documentos… quedan en Descargas › Del celular de la laptop. */
class EnviarPcActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = mutableListOf<Uri>()
        @Suppress("DEPRECATION")
        when (intent.action) {
            Intent.ACTION_SEND -> (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
        }
        val texto = intent.getStringExtra(Intent.EXTRA_TEXT)
        if (!PcLink.conectada) {
            Toast.makeText(this, "Primero conecte su laptop: Ajustes › Mi laptop", Toast.LENGTH_LONG).show()
            finish(); return
        }
        if (uris.isEmpty() && texto.isNullOrBlank()) { finish(); return }
        Toast.makeText(this, "Enviando a ${PcLink.nombre}…", Toast.LENGTH_SHORT).show()
        val app = applicationContext
        Thread {
            val ok = PcArchivos.enviar(app, uris, texto)
            android.os.Handler(mainLooper).post { Toast.makeText(app, ok, Toast.LENGTH_LONG).show() }
        }.start()
        finish()
    }
}

/** Archivos entre el celular y la laptop. */
object PcArchivos {

    fun nombreDe(ctx: Context, u: Uri): Pair<String, Long> {
        var n = "archivo"; var t = -1L
        try {
            ctx.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) { n = it.getString(0) ?: n; t = if (it.isNull(1)) -1 else it.getLong(1) }
            }
        } catch (_: Exception) {}
        return n to t
    }

    /** Envía archivos (y/o un texto) a la laptop. Devuelve el mensaje para el usuario. Se llama desde un hilo secundario. */
    fun enviar(ctx: Context, uris: List<Uri>, texto: String? = null): String {
        if (!PcLink.ubicar()) return "No encuentro su laptop en el wifi. ¿Está abierto VELKYRA PC Link?"
        var bien = 0
        for (u in uris) {
            val (n, t) = nombreDe(ctx, u)
            val r = try { ctx.contentResolver.openInputStream(u)?.use { PcLink.subir(n, it, t) } } catch (_: Exception) { null }
            if (r != null) bien++
        }
        if (!texto.isNullOrBlank()) {
            val b = texto.toByteArray()
            if (PcLink.subir("Texto del celular ${System.currentTimeMillis() / 1000}.txt", b.inputStream(), b.size.toLong()) != null) bien++
        }
        val total = uris.size + if (texto.isNullOrBlank()) 0 else 1
        return when {
            bien == total -> if (total == 1) "Enviado a ${PcLink.nombre} (Descargas › Del celular)." else "$total archivos enviados a ${PcLink.nombre}."
            bien == 0 -> "No pude enviar a la laptop."
            else -> "Envié $bien de $total archivos."
        }
    }

    /** Lo último que hay en el celular: foto, captura, video o descarga. */
    fun ultimo(ctx: Context, tipo: String): Uri? {
        val (col, filtro) = when (tipo) {
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to null
            "captura" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE '%Screenshot%'"
            "descarga" -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to null
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to null
            else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE '%Screenshot%'"
        }
        return try {
            ctx.contentResolver.query(col, arrayOf(MediaStore.MediaColumns._ID), filtro, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use {
                if (it.moveToFirst()) ContentUris.withAppendedId(col, it.getLong(0)) else null
            }
        } catch (_: Exception) { null }
    }

    /** Guarda en Descargas › ODIN lo que mandó la laptop y avisa con una notificación para abrirlo. */
    fun recibir(ctx: Context, id: String, nombre: String): Uri? {
        val tmp = File(ctx.cacheDir, "pc_" + System.currentTimeMillis())
        if (!PcLink.descargar(id, tmp)) { tmp.delete(); return null }
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(nombre.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        val uri = try {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, nombre)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ODIN")
            }
            ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)?.also { u ->
                ctx.contentResolver.openOutputStream(u)?.use { o -> tmp.inputStream().use { it.copyTo(o) } }
            }
        } catch (_: Exception) { null }
        tmp.delete()
        if (uri != null && ctx.tiene(android.Manifest.permission.POST_NOTIFICATIONS)) {
            val pi = PendingIntent.getActivity(ctx, nombre.hashCode(),
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = Notification.Builder(ctx, Avisos.CANAL_SISTEMA)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("💻 Archivo de la laptop")
                .setContentText("$nombre — toque para abrirlo (Descargas › ODIN)")
                .setContentIntent(pi).setAutoCancel(true).build()
            ctx.getSystemService(NotificationManager::class.java).notify(7000 + (nombre.hashCode() and 0xFFF), n)
        }
        return uri
    }
}

/**
 * Canal con la laptop: espera lo que pase allá (algo que el usuario le dijo a ODÍN en la laptop, un archivo
 * enviado al celular) y lo atiende. También manda a la laptop los avisos de mensajes y llamadas.
 */
object PcEventos {

    @Volatile private var corriendo = false
    @Volatile var enLinea = false
        private set

    private fun enWifi(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val c = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    fun iniciar(ctx: Context) {
        if (corriendo) return
        corriendo = true
        Thread({
            var espera = 5000L
            while (corriendo) {
                try {
                    if (!PcLink.conectada || !enWifi(ctx)) { enLinea = false; Thread.sleep(30_000); continue }
                    val ev = PcLink.esperar()
                    if (ev == null) {
                        enLinea = false
                        PcLink.ubicar()
                        Thread.sleep(espera)
                        espera = minOf(espera * 2, 60_000)
                        continue
                    }
                    enLinea = true
                    espera = 5000
                    atender(ctx, ev)
                } catch (_: InterruptedException) {
                    return@Thread
                } catch (_: Exception) {
                    Thread.sleep(5000)
                }
            }
        }, "odin-laptop").start()
    }

    fun detener() { corriendo = false }

    private fun atender(ctx: Context, ev: org.json.JSONObject) {
        when (ev.optString("tipo")) {
            "texto" -> procesarDesdePc(ev.optString("texto"))
            "audio" -> {
                val f = File(ctx.cacheDir, "voz_pc_${System.currentTimeMillis()}.wav")
                if (!PcLink.descargar(ev.optString("id"), f)) return
                val texto = try { CerebroIA.transcribirAudio(f, "audio/wav") } catch (_: Exception) { "" } finally { f.delete() }
                if (texto.isBlank()) PcLink.responder("No le entendí. Hable un poco más cerca del micrófono de la laptop.")
                else procesarDesdePc(texto.trim().trimEnd('.'))
            }
            "archivo" -> {
                val nombre = ev.optString("nombre", "archivo")
                val u = PcArchivos.recibir(ctx, ev.optString("id"), nombre)
                PcLink.responder(if (u != null) "Recibí «$nombre» en el celular (Descargas, carpeta ODIN)." else "No pude recibir «$nombre».")
            }
            "sin_permiso" -> { enLinea = false; Thread.sleep(60_000) }
        }
    }

    /** Algo que el usuario le dijo a ODÍN en la laptop: lo entiende aquí y responde allá (con voz de la laptop). */
    private fun procesarDesdePc(texto: String) {
        if (texto.isBlank()) return
        val listo = java.util.concurrent.CountDownLatch(1)
        var respuesta = ""
        Yarvis.cerebro.procesar(texto) { r ->
            respuesta = r.texto
            r.despues?.let { d -> android.os.Handler(android.os.Looper.getMainLooper()).post { d() } }
            listo.countDown()
        }
        listo.await(90, java.util.concurrent.TimeUnit.SECONDS)
        PcLink.responder(respuesta.ifBlank { "Listo." })
    }

    /** Aviso de un mensaje o una llamada en la pantalla de la laptop. */
    fun aviso(titulo: String, texto: String) {
        if (!enLinea || !Prefs.avisosEnPc) return
        Thread { try { PcLink.ordenCon("aviso", texto, mapOf("titulo" to titulo)) } catch (_: Exception) {} }.start()
    }
}
