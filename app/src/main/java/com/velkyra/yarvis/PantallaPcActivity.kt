package com.velkyra.yarvis

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Ver y manejar la pantalla de la laptop desde el celular.
 * Toque = clic · Doble toque = doble clic · Mantener = clic derecho · Dos dedos = rueda · Pellizcar = zoom.
 */
class PantallaPcActivity : Activity() {

    private val principal = Handler(Looper.getMainLooper())
    private val envios = Executors.newSingleThreadExecutor()
    @Volatile private var activa = false
    private lateinit var vista: VistaRemota
    private lateinit var estado: TextView
    private var arrastrar = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val raiz = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        vista = VistaRemota(this)
        raiz.addView(vista, FrameLayout.LayoutParams(-1, -1))
        estado = TextView(this).apply {
            setTextColor(Ui.CIAN_CLARO); textSize = 12f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = Ui.panel(this@PantallaPcActivity, 12f, Ui.conAlfa(Color.BLACK, 170))
            text = "Conectando con ${PcLink.nombre}…"
        }
        raiz.addView(estado, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(8), dp(8), 0, 0) })

        val barra = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(6), dp(4), dp(6), dp(4)) }
        fun boton(t: String, alTocar: (TextView) -> Unit) = TextView(this).apply {
            text = t; setTextColor(Ui.TEXTO); textSize = 14f
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = Ui.panel(this@PantallaPcActivity, 18f, Ui.conAlfa(Color.parseColor("#0C1A33"), 225), Ui.conAlfa(Ui.CIAN, 90), 1f)
            setOnClickListener { alTocar(this) }
        }.also { barra.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) }) }
        boton("⌨ Escribir") { teclado() }
        boton("↵ Enter") { tecla("enter") }
        boton("⌫") { tecla("backspace") }
        boton("Esc") { tecla("esc") }
        boton("⇄ Ventanas") { tecla("alt+tab") }
        boton("⊞ Inicio") { tecla("win") }
        boton("Copiar") { tecla("ctrl+c") }
        boton("Pegar") { tecla("ctrl+v") }
        boton("Deshacer") { tecla("ctrl+z") }
        boton("Guardar") { tecla("ctrl+s") }
        boton("Escritorio") { tecla("win+d") }
        boton("✋ Arrastrar: no") { b -> arrastrar = !arrastrar; b.text = if (arrastrar) "✋ Arrastrar: sí" else "✋ Arrastrar: no" }
        boton("✕ Salir") { finish() }
        val desliza = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(barra) }
        raiz.addView(desliza, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = dp(6) })
        setContentView(raiz)
        pantallaCompleta()
    }

    private fun pantallaCompleta() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onResume() {
        super.onResume()
        activa = true
        Thread { bucle() }.start()
    }

    override fun onPause() {
        activa = false
        super.onPause()
    }

    override fun onDestroy() {
        envios.shutdown()
        super.onDestroy()
    }

    /** Trae imágenes de la pantalla de la laptop una tras otra (unas 4 a 8 por segundo en el wifi). */
    private fun bucle() {
        var fallos = 0
        var cuadros = 0
        var desde = System.currentTimeMillis()
        if (!PcLink.ubicar()) principal.post { estado.text = "No encuentro la laptop en el wifi. ¿Está abierto VELKYRA PC Link?" }
        while (activa) {
            val ancho = if (vista.zoom > 1.6f) 1920 else 1280
            val b = PcLink.pantalla(ancho, if (vista.zoom > 1.6f) 60 else 50)
            if (b == null) {
                fallos++
                principal.post { estado.text = "Reconectando con ${PcLink.nombre}…" }
                if (fallos % 4 == 0) PcLink.ubicar()
                Thread.sleep(1200)
                continue
            }
            fallos = 0
            val bm = try { BitmapFactory.decodeByteArray(b, 0, b.size) } catch (_: Exception) { null } ?: continue
            cuadros++
            val ahora = System.currentTimeMillis()
            if (ahora - desde > 2000) {
                val fps = cuadros * 1000 / (ahora - desde)
                cuadros = 0; desde = ahora
                principal.post { estado.text = "${PcLink.nombre} · $fps imágenes/s · Toque = clic, mantener = clic derecho, 2 dedos = rueda" }
            }
            principal.post { vista.poner(bm) }
            Thread.sleep(60)
        }
    }

    private fun enviar(j: JSONObject) = envios.execute { PcLink.control(j) }
    private fun tecla(t: String) = enviar(JSONObject().put("tipo", "tecla").put("tecla", t))

    private fun teclado() {
        val campo = EditText(this).apply {
            hint = "Escriba aquí (se escribe donde esté el cursor de la laptop)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Escribir en la laptop")
            .setView(campo)
            .setPositiveButton("Escribir") { _, _ -> enviar(JSONObject().put("tipo", "texto").put("texto", campo.text.toString())) }
            .setNeutralButton("Escribir + Enter") { _, _ ->
                enviar(JSONObject().put("tipo", "texto").put("texto", campo.text.toString()))
                tecla("enter")
            }
            .setNegativeButton("Cancelar", null)
            .show()
        campo.requestFocus()
    }

    /** La imagen de la pantalla, con zoom y desplazamiento, que convierte los toques en acciones del mouse. */
    inner class VistaRemota(ctx: Context) : View(ctx) {
        private var bm: Bitmap? = null
        private val m = Matrix()
        private val inversa = Matrix()
        var zoom = 1f
            private set
        private var dx = 0f
        private var dy = 0f
        private val pintura = Paint(Paint.FILTER_BITMAP_FLAG)
        private var acumRueda = 0f
        private var inicioArrastre: FloatArray? = null

        fun poner(b: Bitmap) {
            val viejo = bm
            bm = b
            invalidate()
            if (viejo != null && viejo != b) viejo.recycle()
        }

        private fun matriz(b: Bitmap) {
            val base = minOf(width / b.width.toFloat(), height / b.height.toFloat())
            val esc = base * zoom
            val ox = (width - b.width * esc) / 2f
            val oy = (height - b.height * esc) / 2f
            // Limita el desplazamiento a los bordes de la imagen
            val maxX = maxOf(0f, (b.width * esc - width) / 2f)
            val maxY = maxOf(0f, (b.height * esc - height) / 2f)
            dx = dx.coerceIn(-maxX, maxX); dy = dy.coerceIn(-maxY, maxY)
            m.reset()
            m.postScale(esc, esc)
            m.postTranslate(ox + dx, oy + dy)
            m.invert(inversa)
        }

        override fun onDraw(c: Canvas) {
            val b = bm ?: return
            if (b.isRecycled) return
            matriz(b)
            c.drawBitmap(b, m, pintura)
        }

        /** Punto tocado → coordenadas de la laptop entre 0 y 1. */
        private fun aLaptop(x: Float, y: Float): Pair<Double, Double>? {
            val b = bm ?: return null
            val p = floatArrayOf(x, y)
            inversa.mapPoints(p)
            if (p[0] < 0 || p[1] < 0 || p[0] > b.width || p[1] > b.height) return null
            return (p[0] / b.width).toDouble() to (p[1] / b.height).toDouble()
        }

        private fun mouse(tipo: String, x: Float, y: Float) {
            val (nx, ny) = aLaptop(x, y) ?: return
            enviar(JSONObject().put("tipo", tipo).put("x", nx).put("y", ny))
        }

        private val escala = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val antes = zoom
                zoom = (zoom * d.scaleFactor).coerceIn(1f, 5f)
                val f = zoom / antes
                // Zoom alrededor de los dedos
                dx = (dx - (d.focusX - width / 2f)) * f + (d.focusX - width / 2f)
                dy = (dy - (d.focusY - height / 2f)) * f + (d.focusY - height / 2f)
                invalidate()
                return true
            }
        })

        private val gestos = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { mouse("clic", e.x, e.y); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { mouse("doble", e.x, e.y); return true }
            override fun onLongPress(e: MotionEvent) {
                if (arrastrar) return
                performHapticFeedback(HAPTIC_FEEDBACK_ENABLED)
                mouse("derecho", e.x, e.y)
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distX: Float, distY: Float): Boolean {
                if (e2.pointerCount >= 2 && !escala.isInProgress) {
                    // Dos dedos: rueda del mouse
                    acumRueda += distY
                    val pasos = (acumRueda / 70f).toInt()
                    if (pasos != 0) {
                        acumRueda -= pasos * 70f
                        val (nx, ny) = aLaptop(e2.getX(0), e2.getY(0)) ?: (0.5 to 0.5)
                        enviar(JSONObject().put("tipo", "rueda").put("x", nx).put("y", ny).put("cantidad", -pasos))
                    }
                    return true
                }
                if (!arrastrar && zoom > 1f) { dx -= distX; dy -= distY; invalidate() }
                return true
            }
        })

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (arrastrar && e.pointerCount == 1) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> inicioArrastre = floatArrayOf(e.x, e.y)
                    MotionEvent.ACTION_UP -> {
                        val ini = inicioArrastre
                        inicioArrastre = null
                        if (ini != null && Math.hypot((e.x - ini[0]).toDouble(), (e.y - ini[1]).toDouble()) > 20) {
                            val a = aLaptop(ini[0], ini[1]); val b = aLaptop(e.x, e.y)
                            if (a != null && b != null) enviar(JSONObject().put("tipo", "arrastrar").put("x", a.first).put("y", a.second).put("x2", b.first).put("y2", b.second))
                            return true
                        }
                    }
                }
            }
            escala.onTouchEvent(e)
            gestos.onTouchEvent(e)
            return true
        }
    }
}
