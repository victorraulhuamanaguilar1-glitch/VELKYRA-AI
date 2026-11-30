package com.velkyra.yarvis

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/**
 * Servicio en segundo plano que escucha la palabra «Yarvis» SIN internet (Vosk).
 * Nada de lo que escucha sale del celular.
 */
class ServicioEscucha : Service() {

    companion object {
        private const val ID_NOTIF = 7
        private const val ACC_PAUSA = "com.velkyra.yarvis.PAUSA"
        private const val ACC_REANUDA = "com.velkyra.yarvis.REANUDA"
        private const val ACC_HABLAR = "com.velkyra.yarvis.HABLAR"

        @Volatile
        var instancia: ServicioEscucha? = null
            private set

        val activo get() = instancia != null
        val escuchandoPalabra get() = instancia?.captura != null

        /** Similitud de la última voz que dijo la palabra (para la prueba en ajustes). */
        @Volatile var ultimaSimilitud = -1f

        /** Palabras parecidas o comunes que sirven de «señuelo» para que no se active por error. */
        private val SENUELOS = listOf(
            "javier", "jardines", "jardín", "garbanzo", "travis", "marvin", "darwin", "jarabe", "jarra", "jamás", "harás",
            "jabón", "harvard", "hola", "gracias", "bueno", "claro", "ahora", "vamos", "mira", "casa", "agua", "mamá", "papá",
            "oído", "odio", "olvidé", "dime", "dinero", "orden", "oriente"
        )

        private fun usaPalabraPorDefecto(): Boolean {
            val p = Frase.normalizar(Prefs.palabraActivacion)
            return p.contains("yarvis") || p.contains("jarvis")
        }

        /** ¿El texto contiene la palabra de activación tal cual (sin entrenamiento)? */
        fun esPalabraBase(texto: String): Boolean {
            if (usaPalabraPorDefecto()) return esJarvis(texto)
            val p = Frase.normalizar(Prefs.palabraActivacion).removePrefix("oye ").trim()
            if (p.isBlank()) return false
            return Regex("(^|\\s)" + Regex.escape(p) + "($|\\s)").containsMatchIn(Frase.normalizar(texto))
        }

        /**
         * Gramática del reconocedor sin internet: busca la palabra del usuario tal como la aprendió
         * en el entrenamiento (y «jarvis», que es como entiende «Yarvis» por defecto).
         */
        fun gramatica(): String = gramatica(Prefs.muestras())

        /** Gramática sin muestras: solo «jarvis» y señuelos (la que mejor evita falsas activaciones). */
        fun gramaticaPorDefecto(): String = gramatica(emptyList(), true)

        private fun gramatica(muestras: List<String>, forzarJarvis: Boolean = false): String {
            val frases = LinkedHashSet<String>()
            frases.addAll(muestras.map { it.lowercase() })
            // La palabra base: «jarvis» (así entiende «Yarvis») o la palabra elegida tal cual (ej. «odín»)
            val base = if (usaPalabraPorDefecto()) "jarvis" else Prefs.palabraActivacion.lowercase().removePrefix("oye ").trim()
            frases.add(base)
            val usadas = frases.flatMap { it.split(" ") }.toSet()
            frases.addAll(SENUELOS.filter { it !in usadas && Frase.normalizar(it) !in usadas })
            frases.add("[unk]")
            return org.json.JSONArray(frases.toList()).toString()
        }

        /** Variantes de cómo el reconocedor puede escribir «Yarvis». */
        private val palabraJunta = Regex("(y|ll|j|h|g|i|sh)ar(v|b)i(s|z|ss|ces)")
        private val palabrasSueltas = setOf(
            "yarvis", "jarvis", "yarbis", "jarbis", "llarvis", "llarbis", "harvis", "harbis", "garvis", "yavis",
            "yabis", "javis", "jabis", "yarvi", "jarvi", "yarvic", "jervis", "yervis"
        )

        /** Lo último que entendió el reconocedor sin internet (para la prueba en Ajustes). */
        @Volatile
        var alOir: ((String) -> Unit)? = null

        fun esJarvis(texto: String): Boolean = Regex("(^|\\s)jarvis($|\\s)").containsMatchIn(Frase.normalizar(texto))

        fun contienePalabra(texto: String): Boolean {
            val n = Frase.normalizar(texto)
            if (n.isBlank()) return false
            // Lo aprendido en el entrenamiento solo cuenta al INICIO de la frase (como se dice una palabra de activación)
            for (m in Prefs.muestras().map { Frase.normalizar(it) }.filter { it.isNotBlank() }) {
                if (Regex("^(oye |hey |ey )?" + Regex.escape(m) + "($|\\s)").containsMatchIn(n)) return true
            }
            if (esPalabraBase(texto)) return true
            if (!usaPalabraPorDefecto()) return false
            if (n.split(" ").any { it in palabrasSueltas }) return true
            val extras = try { Prefs.palabrasExtra } catch (_: Exception) { "" }
            for (e in extras.split(",").map { Frase.normalizar(it) }.filter { it.length >= 3 }) {
                if (Regex("\\b" + Regex.escape(e) + "\\b").containsMatchIn(n)) return true
            }
            return palabraJunta.containsMatchIn(n.replace(" ", ""))
        }

        fun iniciar(ctx: Context): Boolean {
            if (!ctx.tiene(Manifest.permission.RECORD_AUDIO)) return false
            return try {
                ctx.startForegroundService(Intent(ctx, ServicioEscucha::class.java))
                true
            } catch (e: Exception) {
                false
            }
        }

        fun detenerServicio(ctx: Context) {
            ctx.stopService(Intent(ctx, ServicioEscucha::class.java))
        }

        /** Aplica los cambios de ajustes (activar/desactivar, modo de pantalla). */
        fun actualizar(ctx: Context) {
            if (Prefs.escuchaActiva) {
                if (instancia == null) iniciar(ctx) else instancia?.revisar()
            } else {
                instancia?.revisar()
            }
        }

        /** Vuelve a crear el reconocedor (por ejemplo, después de entrenar una palabra nueva). */
        fun reiniciar() { instancia?.let { it.detenerParaReinicio(); it.revisar() } }

        fun pausar() { instancia?.pausaTemporal(true) }
        fun reanudar() { instancia?.pausaTemporal(false) }
    }

    private val principal = Handler(Looper.getMainLooper())
    private var modelo: Model? = null
    private var reconocedor: Recognizer? = null
    var captura: Captura? = null
        private set
    private var ultimoAvisoRechazo = 0L
    private var pausado = false
    private var pantallaEncendida = true
    private var cargando = false
    private var ultimaActivacion = 0L
    private var reanudadoEn = 0L

    private val receptorPantalla = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == Intent.ACTION_USER_PRESENT) { try { Programados.alDesbloquear(c) } catch (_: Exception) {}; return }
            pantallaEncendida = i.action != Intent.ACTION_SCREEN_OFF
            revisar()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instancia = this
        pantallaEncendida = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        if (!enPrimerPlano()) {
            stopSelf()
            return
        }
        registerReceiver(receptorPantalla, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        })
        cargarModelo()
        principal.postDelayed(vigia, 4000)
        PcEventos.iniciar(applicationContext) // canal con la laptop (si está conectada)
    }

    /**
     * Cada pocos segundos: si el micrófono se cayó (otra app lo tomó, el sistema lo cerró), lo vuelve a abrir.
     */
    private val vigia: Runnable = object : Runnable {
        override fun run() {
            try {
                val c = captura
                // Solo reabre el micrófono si se cayó; nunca reinicia uno que está funcionando
                if (c == null && !pausado && modelo != null && (Prefs.escuchaActiva || Grabadora.activa)) revisar()
            } catch (_: Exception) {}
            principal.postDelayed(this, 3000)
        }
    }

    private fun enPrimerPlano(): Boolean = try {
        startForeground(ID_NOTIF, notificacion(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        true
    } catch (e: Exception) {
        instancia = null
        Avisos.pedirActivacion(this)
        false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACC_PAUSA -> { Prefs.escuchaActiva = false; revisar() }
            ACC_REANUDA -> { Prefs.escuchaActiva = true; revisar() }
            ACC_HABLAR -> Yarvis.activar(false)
        }
        return START_STICKY
    }

    private fun cargarModelo() {
        if (modelo != null || cargando) return
        cargando = true
        actualizarNotificacion()
        MotorVoz.obtener(this) { m ->
            cargando = false
            modelo = m
            revisar()
        }
    }

    fun detenerParaReinicio() = detenerEscucha()

    fun revisar() {
        // Mientras graba una reunión, el micrófono sigue abierto aunque la pantalla esté apagada
        val debe = modelo != null && !pausado && (Grabadora.activa || (Prefs.escuchaActiva &&
            (Prefs.modoEscucha == "siempre" || pantallaEncendida))) &&
            tiene(Manifest.permission.RECORD_AUDIO)
        if (debe) iniciarEscucha() else detenerEscucha()
        actualizarNotificacion()
    }

    fun pausaTemporal(p: Boolean) {
        pausado = p
        if (!p) reanudadoEn = SystemClock.elapsedRealtime()
        revisar()
    }

    private fun iniciarEscucha() {
        if (captura != null) return
        val m = modelo ?: return
        try {
            val rec = Recognizer(m, 16000f, gramatica())
            try { rec.setWords(true) } catch (_: Throwable) {}
            reconocedor = rec
            val aplausos = if (Prefs.aplausos) DetectorAplausos {
                if (!pantallaEncendida && !Medios.sonando() && !Localizador.sonando) principal.post { Localizador.sonar(this) }
            } else null
            val alAudio = { b: ShortArray, n: Int ->
                if (Grabadora.activa) Grabadora.escribir(b, n)
                if (aplausos != null && !pantallaEncendida) aplausos.procesar(b, n)
            }
            captura = Captura(rec, false, alAudio = alAudio, alMorir = { principal.post { detenerEscucha(); principal.postDelayed({ revisar() }, 1500) } }) { json, c -> revisarTexto(json, c) }
        } catch (e: Exception) {
            detenerEscucha()
            principal.postDelayed({ revisar() }, 3000)
        }
    }

    private fun detenerEscucha() {
        captura?.let { try { it.detener() } catch (_: Exception) {} }
        captura = null
        reconocedor?.let { try { it.close() } catch (_: Exception) {} }
        reconocedor = null
    }

    /** Se llama desde el hilo de captura con cada resultado del reconocedor. */
    private fun revisarTexto(json: String?, c: Captura) {
        if (json.isNullOrBlank()) return
        var confianzaOk = true
        val texto = try {
            val o = JSONObject(json)
            val palabras = o.optJSONArray("result")
            if (palabras != null) {
                // Resultado final: solo cuentan las palabras reconocidas con suficiente confianza
                val seguras = (0 until palabras.length()).map { palabras.getJSONObject(it) }
                    .filter { it.optDouble("conf", 1.0) >= 0.35 }.joinToString(" ") { it.optString("word") }
                confianzaOk = seguras.isNotBlank()
                if (confianzaOk) seguras else ""
            } else o.optString("partial").ifBlank { o.optString("text") }
        } catch (_: Exception) { "" }
        if (texto.isBlank() || texto == "[unk]") return
        alOir?.invoke(texto.replace("[unk]", "…"))
        val ahora = SystemClock.elapsedRealtime()
        if (ahora - ultimaActivacion < 2500 || ahora - reanudadoEn < 700) return
        if (!confianzaOk || !contienePalabra(texto)) return
        ultimaActivacion = ahora

        // ¿Quién lo dijo?
        var permitido = true
        var invitado: String? = null
        val verificar = Prefs.verificarVoz && VozDueno.hayDueno() && !VozDueno.modoInvitado
        if (verificar || VozDueno.invitados().isNotEmpty()) {
            val h = VozDueno.huella(this, c.ultimos(1600))
            if (h != null) {
                val (perfil, sim) = VozDueno.identificar(h)
                ultimaSimilitud = sim
                // Con música o video de fondo la huella sale menos parecida: se exige un poco menos
                val umbral = if (Medios.sonando()) Prefs.umbralVoz * 0.8f else Prefs.umbralVoz
                val reconocido = perfil != null && sim >= umbral
                if (reconocido && perfil?.dueno == false) invitado = perfil.nombre
                if (verificar && !reconocido) permitido = false
            }
            // Si no se pudo calcular la huella, se atiende igual (para no dejar al dueño sin asistente)
        }

        if (!permitido) {
            if (Prefs.avisarVozDesconocida && ahora - ultimoAvisoRechazo > 30_000) {
                ultimoAvisoRechazo = ahora
                principal.post { Yarvis.anunciar("Disculpe, no reconozco su voz. Solo atiendo a mi dueño y a las personas que él autoriza.", guardar = false) }
            }
            return
        }
        c.activa = false
        principal.post {
            pausado = true // para que el vigía no reabra el micrófono mientras atiendo
            detenerEscucha()
            Yarvis.activar(true, invitado)
        }
    }

    // --- Notificación fija ----------------------------------------------------
    private fun notificacion(): Notification {
        val abrir = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val hablar = PendingIntent.getService(
            this, 3, Intent(this, ServicioEscucha::class.java).setAction(ACC_HABLAR),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val activa = Prefs.escuchaActiva
        val alternar = PendingIntent.getService(
            this, 4, Intent(this, ServicioEscucha::class.java).setAction(if (activa) ACC_PAUSA else ACC_REANUDA),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val texto = when {
            cargando -> "Preparando el reconocimiento de voz…"
            Grabadora.activa -> "🔴 Grabando la reunión. Diga «${Prefs.palabraActivacion}, termina la grabación» para hacer el acta."
            Antirrobo.armado -> "🛡️ Modo antirrobo activado."
            Modos.actual != Modos.NORMAL && captura != null -> "${Modos.nombre().replaceFirstChar { it.uppercase() }} · Diga «${Prefs.palabraActivacion}» para activarme."
            !activa -> "Escucha en pausa. Toque «Reanudar» para activarla."
            modelo == null -> "No se pudo cargar el modelo de voz."
            captura != null -> "Diga «${Prefs.palabraActivacion}» para activarme." + if (Prefs.verificarVoz && VozDueno.hayDueno()) " Solo atiendo su voz." else ""
            Prefs.modoEscucha == "pantalla" && !pantallaEncendida -> "En espera hasta que encienda la pantalla."
            else -> "Atendiendo su solicitud…"
        }
        return Notification.Builder(this, Avisos.CANAL_ESCUCHA)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("ODÍN en línea")
            .setContentText(texto)
            .setContentIntent(abrir)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, "Hablar ahora", hablar).build())
            .addAction(Notification.Action.Builder(null, if (activa) "Pausar" else "Reanudar", alternar).build())
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun actualizarNotificacion() {
        if (instancia !== this) return
        try {
            getSystemService(android.app.NotificationManager::class.java).notify(ID_NOTIF, notificacion())
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        principal.removeCallbacks(vigia)
        detenerEscucha()
        try { unregisterReceiver(receptorPantalla) } catch (_: Exception) {}
        modelo = null
        if (instancia === this) instancia = null
        super.onDestroy()
    }
}

/** Modelo de voz sin internet, cargado una sola vez y compartido por el servicio y el entrenamiento. */
object MotorVoz {
    @Volatile
    var modelo: Model? = null
        private set
    var error: String? = null
        private set
    private var cargando = false
    private val esperando = mutableListOf<(Model?) -> Unit>()
    private val principal = Handler(Looper.getMainLooper())

    /** Debe llamarse desde el hilo principal. */
    fun obtener(ctx: Context, listo: (Model?) -> Unit) {
        modelo?.let { listo(it); return }
        esperando.add(listo)
        if (cargando) return
        cargando = true
        val app = ctx.applicationContext
        Thread {
            var err: String? = null
            val m = try {
                LibVosk.setLogLevel(LogLevel.WARNINGS)
                val ruta = ModeloVoz.preparar(app)
                if (ruta == null) { err = "No se encontró el modelo de voz dentro de la app."; null } else Model(ruta)
            } catch (e: Throwable) {
                err = "No se pudo cargar el modelo de voz: ${e.javaClass.simpleName}"
                null
            }
            principal.post {
                modelo = m
                error = err
                cargando = false
                val copia = esperando.toList()
                esperando.clear()
                copia.forEach { it(m) }
            }
        }.start()
    }
}

/** Copia el modelo de voz en español desde la app al almacenamiento interno (solo la primera vez). */
object ModeloVoz {
    private const val CARPETA = "modelo-es"

    fun preparar(ctx: Context): String? {
        val am = ctx.assets
        val version = try { am.open("$CARPETA/VERSION").bufferedReader().use { it.readText().trim() } } catch (_: Exception) { return null }
        val destino = File(ctx.filesDir, CARPETA)
        val marca = File(destino, "VERSION")
        if (marca.exists() && marca.readText().trim() == version) return destino.absolutePath
        destino.deleteRecursively()
        copiar(ctx, CARPETA, destino)
        return if (marca.exists()) destino.absolutePath else null
    }

    private fun copiar(ctx: Context, ruta: String, destino: File) {
        val hijos = ctx.assets.list(ruta)
        if (hijos.isNullOrEmpty()) {
            destino.parentFile?.mkdirs()
            try {
                ctx.assets.open(ruta).use { e -> destino.outputStream().use { s -> e.copyTo(s) } }
            } catch (_: Exception) {
                destino.mkdirs()
            }
            return
        }
        destino.mkdirs()
        for (h in hijos) copiar(ctx, "$ruta/$h", File(destino, h))
    }
}

class ReceptorArranque : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!Prefs.configurado) return
        Recordatorios.reprogramarTodos(ctx)
        try { Programados.reprogramarTodos(ctx); Lugares.reprogramarTodos(ctx); Cumpleanos.programar(ctx) } catch (_: Exception) {}
        if (Prefs.escuchaActiva && !ServicioEscucha.iniciar(ctx)) Avisos.pedirActivacion(ctx)
    }
}
