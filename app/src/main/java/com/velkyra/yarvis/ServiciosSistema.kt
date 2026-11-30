package com.velkyra.yarvis

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** Lee en voz alta los mensajes que llegan (WhatsApp, Telegram, SMS…). */
class ServicioNotificaciones : NotificationListenerService() {

    data class Notif(
        val clave: String, val app: String, val titulo: String, val texto: String, val hora: Long,
        val paquete: String = "", val respuesta: Notification.Action? = null
    )

    companion object {
        @Volatile
        private var conectado: ServicioNotificaciones? = null
        private val lista = ArrayDeque<Notif>()
        private val ultimas = HashMap<String, Long>()

        val activo get() = conectado != null

        private val CATEGORIAS_IGNORADAS = setOf(
            Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_PROGRESS, Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_STATUS, Notification.CATEGORY_SYSTEM
        )
        private val APPS_SIN_LECTURA = setOf(
            "com.google.android.youtube", "com.google.android.apps.youtube.music", "app.revanced.android.youtube",
            "app.rvx.android.youtube", "com.vanced.android.youtube", "com.google.android.apps.youtube.mango",
            "com.spotify.music", "deezer.android.app", "org.schabi.newpipe"
        )

        fun recientes(): List<Notif> = synchronized(lista) { lista.toList() }

        /** Mensajes que se pueden responder directamente (sin abrir la app). */
        private val respondibles = ArrayDeque<Notif>()

        fun ultimoRemitente(): String? = synchronized(respondibles) { respondibles.lastOrNull()?.titulo }

        /**
         * Responde el último mensaje de [quien] (o el último que llegó, si es null) usando la acción
         * «Responder» de la notificación. Devuelve el nombre del contacto, o null si no encontró ninguno.
         */
        fun responder(ctx: Context, quien: String?, texto: String): String? {
            val n = synchronized(respondibles) {
                if (quien.isNullOrBlank()) respondibles.lastOrNull()
                else {
                    val q = Frase.normalizar(quien)
                    respondibles.lastOrNull { Frase.normalizar(it.titulo).let { t -> t.contains(q) || q.contains(t) } }
                }
            } ?: return null
            val accion = n.respuesta ?: return null
            val entradas = accion.remoteInputs ?: return null
            val datos = android.os.Bundle()
            for (ri in entradas) datos.putCharSequence(ri.resultKey, texto)
            val intent = android.content.Intent()
            android.app.RemoteInput.addResultsToIntent(entradas, intent, datos)
            return try {
                accion.actionIntent.send(ctx, 0, intent)
                n.titulo
            } catch (_: Exception) {
                null
            }
        }
        fun marcarLeidas() = synchronized(lista) { lista.clear() }

        fun permisoConcedido(ctx: Context): Boolean {
            val activos = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners").orEmpty()
            val c = ComponentName(ctx, ServicioNotificaciones::class.java)
            return activos.contains(c.flattenToString()) || activos.contains(c.flattenToShortString())
        }

        /**
         * El permiso está dado pero el sistema no conectó el lector (pasa en Xiaomi/MIUI y otras marcas
         * después de instalar una actualización o cuando cierran la app). Lo vuelve a conectar.
         */
        fun reconectar(ctx: Context) {
            if (activo || !permisoConcedido(ctx)) return
            val c = ComponentName(ctx, ServicioNotificaciones::class.java)
            try { NotificationListenerService.requestRebind(c) } catch (_: Exception) {}
        }

        /** ¿Puedo trabajar con sus notificaciones? Si tiene el permiso, lo da por bueno y reconecta si hace falta. */
        fun listo(ctx: Context): Boolean {
            if (activo) return true
            if (!permisoConcedido(ctx)) return false
            reconectar(ctx)
            return true
        }
    }

    override fun onListenerConnected() {
        conectado = this
        // Recupera los mensajes que ya estaban en la barra (sin anunciarlos), para poder responderlos
        try { activeNotifications?.forEach { try { procesar(it, silencioso = true) } catch (_: Exception) {} } } catch (_: Exception) {}
    }
    override fun onListenerDisconnected() { if (conectado === this) conectado = null }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try {
            procesar(sbn)
        } catch (_: Exception) {
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        try { Llamadas.quitada(sbn.key) } catch (_: Exception) {}
    }

    private fun procesar(sbn: StatusBarNotification, silencioso: Boolean = false) {
        if (sbn.packageName == packageName) return
        // Llamadas entrantes (teléfono, WhatsApp…): «Le llama Juan. ¿Contesto?»
        if (!silencioso && sbn.notification.category == Notification.CATEGORY_CALL) {
            try { Llamadas.revisar(this, sbn, nombreApp(sbn.packageName)) } catch (_: Exception) {}
            return
        }
        if (sbn.isOngoing) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val ex = n.extras
        val titulo = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val texto = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        if (titulo.isBlank() || texto.isBlank()) return
        // Nunca leer las notificaciones de reproducción (YouTube, Spotify, música…): solo mensajes y avisos reales
        if (ex.containsKey(Notification.EXTRA_MEDIA_SESSION) || n.category in CATEGORIAS_IGNORADAS ||
            sbn.packageName in APPS_SIN_LECTURA) return

        val app = nombreApp(sbn.packageName)
        if (titulo.equals(app, true) && Regex("(mensajes? nuevos?|new messages?|buscando|checking)", RegexOption.IGNORE_CASE).containsMatchIn(texto)) return

        // Evitar repetir la misma notificación (WhatsApp la actualiza varias veces)
        val firma = "${sbn.packageName}|$titulo|$texto"
        val ahora = System.currentTimeMillis()
        synchronized(ultimas) {
            val previa = ultimas[firma]
            if (previa != null && ahora - previa < 120_000) return
            ultimas[firma] = ahora
            if (ultimas.size > 200) ultimas.entries.removeIf { ahora - it.value > 600_000 }
        }

        val esMensaje = sbn.packageName in Prefs.APPS_MENSAJERIA || n.category == Notification.CATEGORY_MESSAGE
        if (!esMensaje && !Prefs.leerTodasLasApps) return

        val tituloLimpio = titulo.replace(Regex("\\s*\\(\\d+ mensajes?\\)"), "")
        // Acción «Responder» (la que permite contestar desde la notificación)
        val responder = (n.actions?.toList().orEmpty() + Notification.WearableExtender(n).actions)
            .firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
        val item = Notif(sbn.key, app, tituloLimpio, texto, ahora, sbn.packageName, responder)
        synchronized(lista) {
            lista.addLast(item)
            while (lista.size > 30) lista.removeFirst()
        }
        if (responder != null) synchronized(respondibles) {
            respondibles.removeAll { it.titulo == tituloLimpio && it.paquete == sbn.packageName }
            respondibles.addLast(item)
            while (respondibles.size > 30) respondibles.removeFirst()
        }

        if (esMensaje) try { Bandeja.agregar(app, tituloLimpio, texto.take(600)) } catch (_: Exception) {}
        if (esMensaje && !silencioso) PcEventos.aviso("Mensaje de $tituloLimpio ($app)", texto.take(240))
        if (silencioso) return
        // Chat asistido: ODÍN propone una respuesta y pregunta antes de enviarla
        if (esMensaje && responder != null && ChatAsistido.coincide(tituloLimpio)) {
            ChatAsistido.mensajeRecibido(tituloLimpio, app, texto.take(400))
            return
        }
        if (!Modos.puedeAnunciar) return
        val manejo = Modos.actual == Modos.MANEJO
        if ((!Prefs.leerMensajes && !manejo) || !puedeHablar(manejo)) return
        val frase = if (esMensaje) "${Prefs.trato.replaceFirstChar { it.uppercase() }}, mensaje de $tituloLimpio por $app: ${texto.take(220)}"
        else "Notificación de $app: $tituloLimpio. ${texto.take(160)}"
        if (manejo && esMensaje && responder != null) {
            // Modo manejo: lo lee y ofrece responder con la voz
            val r = Yarvis.cerebro.preguntarAlUsuario("$frase. ¿Le respondo?") { f -> Yarvis.cerebro.respuestaManejo(tituloLimpio, f) }
            Yarvis.decirYEscuchar(r)
        } else Yarvis.anunciar(frase)
    }

    private fun puedeHablar(manejo: Boolean = false): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL) return false
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_RINGTONE) return false
        if (am.ringerMode == AudioManager.RINGER_MODE_SILENT && !manejo) return false
        return true
    }

    private fun nombreApp(pkg: String): String = when (pkg) {
        "com.whatsapp" -> "WhatsApp"
        "com.whatsapp.w4b" -> "WhatsApp Business"
        "com.facebook.orca", "com.facebook.mlite" -> "Messenger"
        "org.telegram.messenger" -> "Telegram"
        "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms" -> "mensaje de texto"
        else -> try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }
    }
}

/** Accesibilidad: envía mensajes de WhatsApp solo, bloquea la pantalla, capturas, inicio, atrás. */
class ServicioAccesibilidad : AccessibilityService() {

    companion object {
        @Volatile
        private var instancia: ServicioAccesibilidad? = null
        @Volatile
        private var enviarHasta = 0L
        @Volatile
        private var llamarHasta = 0L
        @Volatile
        private var reproducirHasta = 0L

        val activo get() = instancia != null

        fun prepararEnvio() { enviarHasta = System.currentTimeMillis() + 20_000 }
        fun prepararLlamadaWhatsapp() { llamarHasta = System.currentTimeMillis() + 20_000 }
        fun prepararReproduccion() { reproducirHasta = System.currentTimeMillis() + 12_000 }

        // Publicación: pegar el texto y tocar «Publicar» en la app elegida
        @Volatile private var publicarHasta = 0L
        @Volatile private var publicarPaquete = ""
        @Volatile private var publicarTexto = ""
        @Volatile private var publicarEstado = false   // WhatsApp: primero tocar «Mi estado»
        @Volatile private var textoPuesto = false
        @Volatile private var estadoTocado = false
        @Volatile private var autoPublicar = true

        fun prepararPublicacion(paquete: String, texto: String, estadoWhatsapp: Boolean, tocarPublicar: Boolean) {
            publicarPaquete = paquete
            publicarTexto = texto
            publicarEstado = estadoWhatsapp
            autoPublicar = tocarPublicar
            textoPuesto = false
            estadoTocado = false
            publicarHasta = System.currentTimeMillis() + 30_000
        }

        fun accion(a: Int): Boolean = instancia?.performGlobalAction(a) ?: false

        /** Todo el texto visible de la app que está en pantalla (sin ODÍN). Null si no hay accesibilidad. */
        fun textoPantalla(): String? = try { instancia?.leerPantalla() } catch (_: Exception) { null }

        /** Captura de pantalla en JPEG (Android 11+), para que la IA vea imágenes y videos. */
        fun capturaPantalla(cb: (ByteArray?) -> Unit) {
            val s = instancia ?: return cb(null)
            try { s.capturar(cb) } catch (_: Exception) { cb(null) }
        }

        fun permisoConcedido(ctx: Context): Boolean {
            val activos = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return activos.contains(ComponentName(ctx, ServicioAccesibilidad::class.java).flattenToString()) ||
                activos.contains(ctx.packageName + "/.ServicioAccesibilidad")
        }
    }

    override fun onServiceConnected() { instancia = this }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        val ahora = System.currentTimeMillis()
        if (ahora > enviarHasta && ahora > llamarHasta && ahora > reproducirHasta && ahora > publicarHasta) return
        val pkg = e?.packageName?.toString() ?: return
        val raiz = rootInActiveWindow ?: return
        if (ahora < publicarHasta && pkg == publicarPaquete) {
            publicar(raiz)
            return
        }
        if (pkg.startsWith("com.whatsapp")) {
            if (ahora < enviarHasta) {
                val boton = raiz.findAccessibilityNodeInfosByViewId("$pkg:id/send").firstOrNull { it.isEnabled }
                    ?: buscarPorDescripcion(raiz, listOf("enviar", "send"))
                if (boton != null && boton.performAction(AccessibilityNodeInfo.ACTION_CLICK)) enviarHasta = 0
            }
            if (ahora < llamarHasta) {
                val boton = buscarPorDescripcion(raiz, listOf("llamada", "llamar", "llamada de voz", "voice call", "call"), parcial = true)
                if (boton != null && boton.performAction(AccessibilityNodeInfo.ACTION_CLICK)) llamarHasta = 0
            }
        }
        if (ahora < reproducirHasta && (pkg.contains("youtube") || pkg.contains("facebook"))) {
            val boton = buscarPorDescripcion(raiz, listOf("reproducir", "play video", "play"), parcial = false)
            if (boton != null && boton.performAction(AccessibilityNodeInfo.ACTION_CLICK)) reproducirHasta = 0
        }
    }

    private fun buscarPorDescripcion(n: AccessibilityNodeInfo, textos: List<String>, profundidad: Int = 0, parcial: Boolean = false): AccessibilityNodeInfo? {
        if (profundidad > 30) return null
        val d = n.contentDescription?.toString()?.lowercase().orEmpty()
        if (n.isClickable && n.isEnabled && textos.any { if (parcial) d.startsWith(it) else d == it }) return n
        for (i in 0 until n.childCount) {
            val h = n.getChild(i) ?: continue
            buscarPorDescripcion(h, textos, profundidad + 1, parcial)?.let { return it }
        }
        return null
    }

    private fun publicar(raiz: AccessibilityNodeInfo) {
        // 1) WhatsApp: elegir «Mi estado» en la lista de destinatarios
        if (publicarEstado && !estadoTocado) {
            val estado = buscarPorTexto(raiz, listOf("mi estado", "my status", "estado"))
            if (estado != null && clicEnElOPadre(estado)) estadoTocado = true
            return
        }
        // 2) Escribir el texto en el cuadro de la publicación
        if (!textoPuesto) {
            val campo = buscarEditable(raiz)
            if (campo != null) {
                val args = android.os.Bundle()
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, publicarTexto)
                if (campo.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) textoPuesto = true
            }
            if (!textoPuesto && publicarEstado) textoPuesto = true // en estados el texto ya viene en el mensaje compartido
            return
        }
        // 3) Tocar «Publicar» / «Postear» / «Enviar»
        if (!autoPublicar) { publicarHasta = 0; return }
        val boton = buscarPorTexto(raiz, listOf("publicar", "postear", "post", "compartir", "share", "enviar", "send", "siguiente", "next"), exacto = true)
            ?: buscarPorDescripcion(raiz, listOf("enviar", "send", "publicar", "post"), parcial = true)
        if (boton != null && clicEnElOPadre(boton)) {
            val t = (boton.text ?: boton.contentDescription)?.toString()?.lowercase().orEmpty()
            // «Siguiente» lleva a otra pantalla donde está «Publicar»: se sigue intentando
            if (!t.startsWith("siguiente") && !t.startsWith("next")) publicarHasta = 0
        }
    }

    private fun clicEnElOPadre(n: AccessibilityNodeInfo): Boolean {
        var x: AccessibilityNodeInfo? = n
        var i = 0
        while (x != null && i < 5) {
            if (x.isClickable && x.isEnabled) return x.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            x = x.parent
            i++
        }
        return false
    }

    private fun buscarEditable(n: AccessibilityNodeInfo, profundidad: Int = 0): AccessibilityNodeInfo? {
        if (profundidad > 30) return null
        if (n.isEditable && n.isEnabled) return n
        for (i in 0 until n.childCount) {
            val h = n.getChild(i) ?: continue
            buscarEditable(h, profundidad + 1)?.let { return it }
        }
        return null
    }

    private fun buscarPorTexto(n: AccessibilityNodeInfo, textos: List<String>, profundidad: Int = 0, exacto: Boolean = false): AccessibilityNodeInfo? {
        if (profundidad > 30) return null
        val t = (n.text ?: n.contentDescription)?.toString()?.trim()?.lowercase().orEmpty()
        if (t.isNotEmpty() && textos.any { if (exacto) t == it else t.startsWith(it) }) return n
        for (i in 0 until n.childCount) {
            val h = n.getChild(i) ?: continue
            buscarPorTexto(h, textos, profundidad + 1, exacto)?.let { return it }
        }
        return null
    }

    private fun leerPantalla(): String? {
        val propias = setOf(packageName, "com.android.systemui")
        val raices = try {
            windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { it.root }.filter { it.packageName?.toString() !in propias }
        } catch (_: Exception) { emptyList() }
        val raiz = raices.firstOrNull() ?: rootInActiveWindow?.takeIf { it.packageName?.toString() !in propias } ?: return null
        val vistos = LinkedHashSet<String>()
        fun recorrer(n: AccessibilityNodeInfo?, prof: Int) {
            if (n == null || prof > 60 || vistos.sumOf { it.length } > 9000) return
            if (!n.isVisibleToUser) return
            val t = n.text?.toString()?.trim().orEmpty()
            val d = n.contentDescription?.toString()?.trim().orEmpty()
            when {
                t.isNotEmpty() -> vistos.add(t)
                d.length > 3 && !n.isClickable -> vistos.add(d)
            }
            for (i in 0 until n.childCount) recorrer(n.getChild(i), prof + 1)
        }
        recorrer(raiz, 0)
        return vistos.joinToString("\n").trim().ifBlank { null }
    }

    private fun capturar(cb: (ByteArray?) -> Unit) {
        takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(r: ScreenshotResult) {
                val bytes = try {
                    val hb = r.hardwareBuffer
                    val bm = android.graphics.Bitmap.wrapHardwareBuffer(hb, r.colorSpace)?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    hb.close()
                    if (bm == null) null else {
                        val f = minOf(1f, 1280f / maxOf(bm.width, bm.height))
                        val esc = if (f < 1f) android.graphics.Bitmap.createScaledBitmap(bm, (bm.width * f).toInt(), (bm.height * f).toInt(), true) else bm
                        val out = java.io.ByteArrayOutputStream()
                        esc.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
                        out.toByteArray()
                    }
                } catch (_: Exception) { null }
                cb(bytes)
            }
            override fun onFailure(codigo: Int) = cb(null)
        })
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instancia === this) instancia = null
        super.onDestroy()
    }
}
