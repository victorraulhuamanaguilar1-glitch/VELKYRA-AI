package com.velkyra.yarvis

import android.content.Context
import android.content.SharedPreferences

/** Todas las preferencias de YARVIS en un solo lugar. */
object Prefs {

    const val MODELO_IA = "gemini-flash-latest"
    const val CORREO_SOPORTE = "velkyra3@gmail.com"

    val APPS_MENSAJERIA = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "com.facebook.orca",
        "com.facebook.mlite", "com.google.android.apps.messaging", "com.samsung.android.messaging",
        "com.android.mms", "com.instagram.android", "com.microsoft.teams", "com.discord",
        "com.google.android.gm", "jp.naver.line.android", "com.viber.voip", "com.snapchat.android"
    )

    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("yarvis", Context.MODE_PRIVATE)
    }

    private fun s(k: String, d: String) = sp.getString(k, d) ?: d
    private fun ps(k: String, v: String) = sp.edit().putString(k, v).apply()
    private fun b(k: String, d: Boolean) = sp.getBoolean(k, d)
    private fun pb(k: String, v: Boolean) = sp.edit().putBoolean(k, v).apply()
    private fun f(k: String, d: Float) = sp.getFloat(k, d)
    private fun pf(k: String, v: Float) = sp.edit().putFloat(k, v).apply()

    var configurado: Boolean
        get() = b("configurado", false)
        set(v) = pb("configurado", v)

    /** Nombre real del usuario. */
    var nombre: String
        get() = s("nombre", "")
        set(v) = ps("nombre", v.trim())

    /** Cómo quiere que YARVIS se dirija a él: "señor", "jefe", su nombre… */
    var trato: String
        get() = s("trato", "").ifBlank { nombre.ifBlank { "señor" } }
        set(v) = ps("trato", v.trim())

    var tratoGuardado: String
        get() = s("trato", "")
        set(v) = ps("trato", v.trim())

    var voz: String
        get() = s("voz", "")
        set(v) = ps("voz", v)

    var tono: Float
        get() = f("tono", 0.82f)
        set(v) = pf("tono", v)

    var velocidad: Float
        get() = f("velocidad", 0.97f)
        set(v) = pf("velocidad", v)

    /** Voz premium de Gemini elegida ("" = apagada). */
    var vozPremium: String
        get() = s("voz_premium", "")
        set(v) = ps("voz_premium", v)

    /** "todo" = premium para todas las respuestas; "largas" = solo cuentos y respuestas largas. */
    var premiumModo: String
        get() = s("premium_modo", "todo")
        set(v) = ps("premium_modo", v)

    /** Voz neuronal de narrador elegida (ya no se usa). */
    var vozNeural: String
        get() = s("voz_neural", "es_MX-ald")
        set(v) = ps("voz_neural", v)

    /** Usar la voz neuronal propia (si es false, se usan las voces de Google del celular). */
    var usarVozNeural: Boolean
        get() = b("usar_voz_neural", false)
        set(v) = pb("usar_voz_neural", v)

    var tonoNeural: Float
        get() = f("tono_neural", 0.96f)
        set(v) = pf("tono_neural", v)

    /** El usuario es el creador de YARVIS (así responde «usted me creó»). */
    var soyCreador: Boolean
        get() = b("soy_creador", false)
        set(v) = pb("soy_creador", v)

    /** Modo confianza: tutea, habla relajado y directo. */
    var modoConfianza: Boolean
        get() = b("modo_confianza", false)
        set(v) = pb("modo_confianza", v)

    /** Solo obedecer a las voces registradas (dueño e invitados permanentes). */
    var verificarVoz: Boolean
        get() = b("verificar_voz", false)
        set(v) = pb("verificar_voz", v)

    /** Qué tan parecida debe ser la voz (0.2 flexible … 0.45 estricto). */
    var umbralVoz: Float
        get() = f("umbral_voz", 0.30f)
        set(v) = pf("umbral_voz", v)

    /** Hasta cuándo atiende a cualquier persona (modo invitado). */
    var invitadoHasta: Long
        get() = sp.getLong("invitado_hasta", 0L)
        set(v) = sp.edit().putLong("invitado_hasta", v).apply()

    var avisarVozDesconocida: Boolean
        get() = b("avisar_voz_desconocida", true)
        set(v) = pb("avisar_voz_desconocida", v)

    /** Perfiles de voz registrados (JSON). */
    var perfilesVoz: String
        get() = s("perfiles_voz", "[]")
        set(v) = ps("perfiles_voz", v)

    /** Chat asistido: con quién (nombre tal como aparece en la notificación) y hasta cuándo. */
    var chatCon: String
        get() = s("chat_con", "")
        set(v) = ps("chat_con", v)

    var chatHasta: Long
        get() = sp.getLong("chat_hasta", 0L)
        set(v) = sp.edit().putLong("chat_hasta", v).apply()

    /** Segundos que espera en silencio antes de cerrar la conversación. */
    var esperaConversacion: Int
        get() = sp.getInt("espera_conversacion", 30)
        set(v) = sp.edit().putInt("espera_conversacion", v).apply()

    var responderAlActivar: Boolean
        get() = b("responder_activar", true)
        set(v) = pb("responder_activar", v)

    /** Después de responder, sigue escuchando hasta que el usuario diga «eso es todo». */
    var conversacionContinua: Boolean
        get() = b("conversacion_continua", true)
        set(v) = pb("conversacion_continua", v)

    var escuchaActiva: Boolean
        get() = b("escucha_activa", true)
        set(v) = pb("escucha_activa", v)

    /** "siempre" (incluso bloqueado) o "pantalla" (solo con la pantalla encendida). */
    var modoEscucha: String
        get() = s("modo_escucha", "siempre")
        set(v) = ps("modo_escucha", v)

    var claveIAPropia: String
        get() = s("clave_ia", "")
        set(v) = ps("clave_ia", v.trim())

    val claveIA: String
        get() = claveIAPropia.ifBlank { BuildConfig.GEMINI_KEY }

    var claveGroqPropia: String
        get() = s("clave_groq", "")
        set(v) = ps("clave_groq", v.trim())

    val claveGroq: String
        get() = claveGroqPropia.ifBlank { BuildConfig.GROQ_KEY }

    var claveCerebrasPropia: String
        get() = s("clave_cerebras", "")
        set(v) = ps("clave_cerebras", v.trim())

    val claveCerebras: String
        get() = claveCerebrasPropia.ifBlank { BuildConfig.CEREBRAS_KEY }

    val claveIncluida: Boolean
        get() = BuildConfig.GEMINI_KEY.isNotBlank() || BuildConfig.GROQ_KEY.isNotBlank() || BuildConfig.CEREBRAS_KEY.isNotBlank()

    var modeloIA: String
        get() = s("modelo_ia", MODELO_IA).ifBlank { MODELO_IA }
        set(v) = ps("modelo_ia", v.trim())

    var leerMensajes: Boolean
        get() = b("leer_mensajes", true)
        set(v) = pb("leer_mensajes", v)

    var leerTodasLasApps: Boolean
        get() = b("leer_todas", false)
        set(v) = pb("leer_todas", v)

    var whatsappAutomatico: Boolean
        get() = b("wa_auto", true)
        set(v) = pb("wa_auto", v)

    /** La palabra con la que el usuario llama a YARVIS. */
    var palabraActivacion: String
        get() = s("palabra_activacion", "Odín").ifBlank { "Odín" }
        set(v) = ps("palabra_activacion", v.trim())

    /** Cómo escucha el reconocedor sin internet la palabra del usuario (aprendido en el entrenamiento). JSON. */
    var muestrasPalabra: String
        get() = s("muestras_palabra", "[]")
        set(v) = ps("muestras_palabra", v)

    fun muestras(): List<String> = try {
        val a = org.json.JSONArray(muestrasPalabra)
        (0 until a.length()).map { a.getString(it) }.filter { it.isNotBlank() }
    } catch (_: Exception) { emptyList() }

    /** Palabras extra que también activan a YARVIS (separadas por coma). */
    var palabrasExtra: String
        get() = s("palabras_extra", "")
        set(v) = ps("palabras_extra", v)

    /** Encontrar el celular con dos aplausos (solo con la pantalla apagada). */
    var aplausos: Boolean
        get() = b("aplausos", false)
        set(v) = pb("aplausos", v)

    /** Gmail: correo y contraseña de aplicación de Google. */
    var correoUsuario: String
        get() = s("correo_usuario", "")
        set(v) = ps("correo_usuario", v.trim())

    var correoClave: String
        get() = s("correo_clave", "")
        set(v) = ps("correo_clave", v.trim())

    /** Mostrar en la laptop (VELKYRA PC Link) los mensajes y llamadas que llegan al celular. */
    var avisosEnPc: Boolean
        get() = b("avisos_pc", true)
        set(v) = pb("avisos_pc", v)

    var ciudad: String
        get() = s("ciudad", "")
        set(v) = ps("ciudad", v.trim())

    var notas: String
        get() = s("notas", "")
        set(v) = ps("notas", v)

    var recordatorios: String
        get() = s("recordatorios", "[]")
        set(v) = ps("recordatorios", v)

    var contadorIds: Int
        get() = sp.getInt("contador_ids", 1000)
        set(v) = sp.edit().putInt("contador_ids", v).apply()
}
