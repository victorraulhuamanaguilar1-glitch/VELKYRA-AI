# -*- coding: utf-8 -*-
"""
VELKYRA PC Link 2 — ODÍN (el asistente de voz del celular) controla esta laptop, dentro del wifi de la casa:
  · Ver y manejar la pantalla desde el celular (clic, escribir, rueda, atajos).
  · Pasar archivos: del celular a la laptop y de la laptop al celular (también con clic derecho › Enviar a › Celular).
  · Oficina por voz: dictar, crear documentos de Word, abrir recientes, imprimir, guardar…
  · Hablar con ODÍN desde la laptop (botón o Ctrl+Alt+O) y recibir aquí los avisos del celular.
Desarrollado por VELKYRA.
"""
import base64
import ctypes
import glob
import io
import json
import os
import queue
import random
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import uuid
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ES_WINDOWS = os.name == "nt"
PUERTO_UDP = 47800
PUERTO_HTTP = 47801
VERSION = "2.0"
CARPETA = os.path.join(os.environ.get("APPDATA", os.path.expanduser("~")), "VELKYRA")
CONFIG = os.path.join(CARPETA, "pc_link.json")
NOMBRE_PC = socket.gethostname()
DESCARGAS = os.path.join(os.path.expanduser("~"), "Downloads")
RECIBIDOS = os.path.join(DESCARGAS, "Del celular")

if ES_WINDOWS:
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)  # coordenadas reales de la pantalla
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass

# ================================================================ configuración

def cargar():
    try:
        with open(CONFIG, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}

def guardar(c):
    os.makedirs(CARPETA, exist_ok=True)
    with open(CONFIG, "w", encoding="utf-8") as f:
        json.dump(c, f)

conf = cargar()
if "pin" not in conf:
    conf["pin"] = "%06d" % random.randint(0, 999999)
    conf["tokens"] = []
conf.setdefault("leer_avisos", True)
conf.setdefault("mostrar_avisos", True)
guardar(conf)

registro = []
def log(t):
    registro.append(time.strftime("%H:%M  ") + t)
    del registro[:-60]

# Eventos para el celular (lo que se dice o se envía desde la laptop). El celular los recoge con /esperar.
eventos = queue.Queue()
pendientes_archivo = {}   # id -> ruta para que el celular la descargue
pendientes_audio = {}     # id -> ruta del wav grabado
ultimo_contacto = [0.0]   # última vez que el celular se comunicó

def celular_en_linea():
    return time.time() - ultimo_contacto[0] < 70

# ================================================================ teclado y mouse (Windows)

user32 = ctypes.windll.user32 if ES_WINDOWS else None

VK = {
    "ctrl": 0x11, "control": 0x11, "alt": 0x12, "shift": 0x10, "mayus": 0x10, "win": 0x5B, "windows": 0x5B,
    "enter": 0x0D, "intro": 0x0D, "esc": 0x1B, "escape": 0x1B, "tab": 0x09, "borrar": 0x08, "backspace": 0x08,
    "suprimir": 0x2E, "supr": 0x2E, "delete": 0x2E, "espacio": 0x20, "arriba": 0x26, "abajo": 0x28, "izquierda": 0x25,
    "derecha": 0x27, "inicio": 0x24, "fin": 0x23, "repag": 0x21, "avpag": 0x22, "imprpant": 0x2C,
    "vol_arriba": 0xAF, "vol_abajo": 0xAE, "silencio": 0xAD, "play": 0xB3, "siguiente": 0xB0, "anterior": 0xB1, "detener": 0xB2,
}
for i in range(1, 13):
    VK["f%d" % i] = 0x6F + i

def vk_de(nombre):
    n = nombre.lower().strip()
    if n in VK:
        return VK[n]
    if len(n) == 1:
        return ord(n.upper())
    return None

def tecla(vk, veces=1):
    for _ in range(veces):
        user32.keybd_event(vk, 0, 0, 0)
        user32.keybd_event(vk, 0, 2, 0)
        time.sleep(0.01)

def combinacion(texto):
    """«ctrl+s», «alt+tab», «win+d», «enter»…"""
    partes = [p for p in re.split(r"[+ ]+", texto.lower()) if p]
    vks = [vk_de(p) for p in partes]
    if not vks or None in vks:
        return False
    for v in vks:
        user32.keybd_event(v, 0, 0, 0)
        time.sleep(0.02)
    for v in reversed(vks):
        user32.keybd_event(v, 0, 2, 0)
        time.sleep(0.02)
    return True

class _KI(ctypes.Structure):
    _fields_ = [("wVk", ctypes.c_ushort), ("wScan", ctypes.c_ushort), ("dwFlags", ctypes.c_ulong),
                ("time", ctypes.c_ulong), ("dwExtraInfo", ctypes.POINTER(ctypes.c_ulong))]

class _UNION(ctypes.Union):
    _fields_ = [("ki", _KI), ("relleno", ctypes.c_byte * 32)]

class _INPUT(ctypes.Structure):
    _fields_ = [("type", ctypes.c_ulong), ("u", _UNION)]

def escribir(texto):
    """Escribe cualquier texto (con tildes y ñ) donde esté el cursor."""
    for ch in texto:
        if ch == "\n":
            tecla(0x0D)
            continue
        for flags in (0x0004, 0x0004 | 0x0002):  # KEYEVENTF_UNICODE, + KEYUP
            i = _INPUT(type=1)
            i.u.ki = _KI(0, ord(ch), flags, 0, None)
            user32.SendInput(1, ctypes.byref(i), ctypes.sizeof(_INPUT))
        time.sleep(0.004)

def tam_pantalla():
    return user32.GetSystemMetrics(0), user32.GetSystemMetrics(1)

def mouse(tipo, x=None, y=None, x2=None, y2=None, cantidad=0):
    w, h = tam_pantalla()
    def a_px(nx, ny):
        return int(max(0, min(1, nx)) * (w - 1)), int(max(0, min(1, ny)) * (h - 1))
    if x is not None:
        px, py = a_px(x, y)
        user32.SetCursorPos(px, py)
        time.sleep(0.03)
    if tipo == "clic":
        user32.mouse_event(0x02, 0, 0, 0, 0); user32.mouse_event(0x04, 0, 0, 0, 0)
    elif tipo == "doble":
        for _ in range(2):
            user32.mouse_event(0x02, 0, 0, 0, 0); user32.mouse_event(0x04, 0, 0, 0, 0); time.sleep(0.06)
    elif tipo == "derecho":
        user32.mouse_event(0x08, 0, 0, 0, 0); user32.mouse_event(0x10, 0, 0, 0, 0)
    elif tipo == "rueda":
        user32.mouse_event(0x0800, 0, 0, int(cantidad) * 120, 0)
    elif tipo == "arrastrar" and x2 is not None:
        user32.mouse_event(0x02, 0, 0, 0, 0)
        px2, py2 = a_px(x2, y2)
        px, py = a_px(x, y)
        for k in range(1, 11):
            user32.SetCursorPos(px + (px2 - px) * k // 10, py + (py2 - py) * k // 10)
            time.sleep(0.015)
        user32.mouse_event(0x04, 0, 0, 0, 0)

class _PUNTO(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]

def captura_jpeg(ancho=1280, calidad=55):
    from PIL import ImageGrab, ImageDraw
    im = ImageGrab.grab()
    # Dibuja el puntero del mouse (la captura no lo incluye)
    p = _PUNTO()
    user32.GetCursorPos(ctypes.byref(p))
    d = ImageDraw.Draw(im)
    d.polygon([(p.x, p.y), (p.x, p.y + 22), (p.x + 6, p.y + 17), (p.x + 15, p.y + 17)], fill=(255, 255, 255), outline=(0, 0, 0))
    if im.width > ancho:
        im = im.resize((ancho, int(im.height * ancho / im.width)))
    b = io.BytesIO()
    im.convert("RGB").save(b, "JPEG", quality=int(calidad))
    return b.getvalue()

def cmd(lista):
    subprocess.Popen(lista, shell=False, creationflags=0x08000000 if ES_WINDOWS else 0)

# ================================================================ voz de la laptop

hablando = threading.Lock()

def hablar(texto):
    """Lee un texto con la voz de Windows (en español si está instalada)."""
    if not ES_WINDOWS or not texto:
        return
    def tarea():
        with hablando:
            limpio = texto.replace("'", "''")[:1500]
            ps = ("Add-Type -AssemblyName System.Speech; $s = New-Object System.Speech.Synthesis.SpeechSynthesizer; "
                  "$v = $s.GetInstalledVoices() | Where-Object { $_.VoiceInfo.Culture.Name -like 'es*' } | Select-Object -First 1; "
                  "if ($v) { $s.SelectVoice($v.VoiceInfo.Name) }; $s.Rate = 1; $s.Speak('%s')" % limpio)
            subprocess.run(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps], creationflags=0x08000000)
    threading.Thread(target=tarea, daemon=True).start()

# ================================================================ aplicaciones y archivos

APPS = {
    "word": "winword", "excel": "excel", "powerpoint": "powerpnt", "power point": "powerpnt", "outlook": "outlook",
    "chrome": "chrome", "google chrome": "chrome", "navegador": "msedge", "edge": "msedge", "firefox": "firefox",
    "bloc de notas": "notepad", "notas": "notepad", "calculadora": "calc", "paint": "mspaint",
    "explorador": "explorer", "archivos": "explorer", "mis archivos": "explorer", "mis documentos": "explorer",
    "configuracion": "ms-settings:", "ajustes": "ms-settings:", "spotify": "spotify:", "vlc": "vlc",
    "cmd": "cmd", "terminal": "wt", "simbolo del sistema": "cmd", "administrador de tareas": "taskmgr",
    "whatsapp": "whatsapp:", "camara": "microsoft.windows.camera:", "correo": "outlookmail:",
    "youtube": "https://www.youtube.com", "facebook": "https://www.facebook.com", "gmail": "https://mail.google.com",
    "descargas": DESCARGAS, "escritorio": os.path.join(os.path.expanduser("~"), "Desktop"),
    "documentos": os.path.join(os.path.expanduser("~"), "Documents"), "imagenes": os.path.join(os.path.expanduser("~"), "Pictures"),
}
PROCESOS = {
    "word": "WINWORD.EXE", "excel": "EXCEL.EXE", "powerpoint": "POWERPNT.EXE", "chrome": "chrome.exe", "google chrome": "chrome.exe",
    "edge": "msedge.exe", "navegador": "msedge.exe", "firefox": "firefox.exe", "bloc de notas": "notepad.exe", "notas": "notepad.exe",
    "calculadora": "CalculatorApp.exe", "paint": "mspaint.exe", "spotify": "Spotify.exe", "vlc": "vlc.exe", "whatsapp": "WhatsApp.exe",
    "outlook": "OUTLOOK.EXE", "explorador": "explorer.exe",
}

def normal(s):
    s = s.lower().strip()
    for a, b in zip("áéíóúüñ", "aeiouun"):
        s = s.replace(a, b)
    return re.sub(r"^(el|la|los|las|mi|mis)\s+", "", s)

def accesos():
    rutas = [os.path.join(os.environ.get("ProgramData", ""), r"Microsoft\Windows\Start Menu\Programs"),
             os.path.join(os.environ.get("APPDATA", ""), r"Microsoft\Windows\Start Menu\Programs"),
             os.path.join(os.path.expanduser("~"), "Desktop"), os.path.join(os.environ.get("PUBLIC", ""), "Desktop")]
    l = []
    for r in rutas:
        l += glob.glob(os.path.join(r, "**", "*.lnk"), recursive=True)
    return l

def abrir(nombre):
    n = normal(nombre)
    if n in APPS:
        destino = APPS[n]
        if destino.startswith("http"):
            webbrowser.open(destino)
        elif ":" in destino or os.path.isdir(destino):
            os.startfile(destino)
        else:
            cmd(["cmd", "/c", "start", "", destino])
        return "Abrí %s en la laptop." % nombre
    mejor = None
    for lnk in accesos():
        base = normal(os.path.splitext(os.path.basename(lnk))[0])
        if base == n:
            mejor = lnk
            break
        if n in base and (mejor is None or len(base) < len(normal(os.path.basename(mejor)))):
            mejor = lnk
    if mejor:
        os.startfile(mejor)
        return "Abrí %s en la laptop." % os.path.splitext(os.path.basename(mejor))[0]
    # ¿Es un archivo?
    encontrados = buscar_archivos(nombre, 1)
    if encontrados:
        os.startfile(encontrados[0])
        return "Abrí el archivo %s." % os.path.basename(encontrados[0])
    return "No encontré «%s» en la laptop." % nombre

def cerrar(nombre):
    n = normal(nombre)
    proc = PROCESOS.get(n) or (re.sub(r"\s+", "", n) + ".exe")
    r = subprocess.run(["taskkill", "/im", proc], capture_output=True, creationflags=0x08000000)
    if r.returncode != 0:
        r = subprocess.run(["taskkill", "/im", proc, "/f"], capture_output=True, creationflags=0x08000000)
    return ("Cerré %s." % nombre) if r.returncode == 0 else ("%s no estaba abierto." % nombre.capitalize())

def youtube(q):
    try:
        req = urllib.request.Request("https://www.youtube.com/results?search_query=" + urllib.parse.quote(q),
                                     headers={"User-Agent": "Mozilla/5.0", "Accept-Language": "es-PE,es;q=0.9"})
        html = urllib.request.urlopen(req, timeout=10).read().decode("utf-8", "ignore")
        m = re.search(r'"videoId":"([\w-]{11})"', html)
        if m:
            webbrowser.open("https://www.youtube.com/watch?v=%s&autoplay=1" % m.group(1))
            return "Reproduciendo %s en la laptop." % q
    except Exception:
        pass
    webbrowser.open("https://www.youtube.com/results?search_query=" + urllib.parse.quote(q))
    return "Busqué %s en YouTube en la laptop." % q

CARPETAS_USUARIO = [os.path.join(os.path.expanduser("~"), c) for c in ("Desktop", "Documents", "Downloads", "Pictures", "Videos", "Music", "OneDrive")]
EXT_IGNORAR = {".lnk", ".ini", ".tmp", ".dll", ".sys", ".log"}

def recientes(n=10):
    """Archivos usados hace poco (los de la lista «Recientes» de Windows)."""
    carpeta = os.path.join(os.environ.get("APPDATA", ""), r"Microsoft\Windows\Recent")
    l = []
    for lnk in sorted(glob.glob(os.path.join(carpeta, "*.lnk")), key=os.path.getmtime, reverse=True):
        destino = destino_lnk(lnk)
        if destino and os.path.isfile(destino) and destino not in l:
            l.append(destino)
        if len(l) >= n:
            break
    if not l:  # respaldo: lo modificado últimamente en las carpetas del usuario
        todos = []
        for c in CARPETAS_USUARIO:
            for r, _, fs in os.walk(c):
                for f in fs:
                    if os.path.splitext(f)[1].lower() not in EXT_IGNORAR:
                        todos.append(os.path.join(r, f))
                if r.count(os.sep) - c.count(os.sep) > 2:
                    break
        l = sorted(todos, key=lambda p: os.path.getmtime(p), reverse=True)[:n]
    return l

def destino_lnk(lnk):
    try:
        ps = "(New-Object -ComObject WScript.Shell).CreateShortcut('%s').TargetPath" % lnk.replace("'", "''")
        r = subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, text=True, timeout=5, creationflags=0x08000000)
        return r.stdout.strip()
    except Exception:
        return None

def buscar_archivos(nombre, maximo=5):
    """Busca archivos por nombre en Escritorio, Documentos, Descargas, Imágenes, Videos y Música."""
    q = normal(nombre)
    palabras = [p for p in re.split(r"\s+", q) if len(p) > 1]
    if not palabras:
        return []
    hallados = []
    for c in CARPETAS_USUARIO:
        if not os.path.isdir(c):
            continue
        for r, ds, fs in os.walk(c):
            ds[:] = [d for d in ds if not d.startswith(".") and d.lower() not in ("node_modules", "appdata", "$recycle.bin")]
            for f in fs:
                base = normal(os.path.splitext(f)[0])
                if all(p in base for p in palabras) and os.path.splitext(f)[1].lower() not in EXT_IGNORAR:
                    hallados.append(os.path.join(r, f))
            if len(hallados) > 200:
                break
    hallados.sort(key=lambda p: (normal(os.path.splitext(os.path.basename(p))[0]) != q, -os.path.getmtime(p)))
    return hallados[:maximo]

def documento_word(titulo, texto):
    """Crea un documento de Word con el texto (títulos con #, viñetas con -) y lo abre."""
    from docx import Document
    from docx.shared import Pt
    d = Document()
    estilo = d.styles["Normal"]
    estilo.font.name = "Arial"
    estilo.font.size = Pt(11)
    for linea in texto.splitlines():
        l = linea.rstrip()
        if not l.strip():
            continue
        l2 = re.sub(r"\*\*(.+?)\*\*", r"\1", l)
        if l2.startswith("### "):
            d.add_heading(l2[4:].strip(), level=3)
        elif l2.startswith("## "):
            d.add_heading(l2[3:].strip(), level=2)
        elif l2.startswith("# "):
            d.add_heading(l2[2:].strip(), level=1)
        elif re.match(r"^\s*[-•*]\s+", l2):
            d.add_paragraph(re.sub(r"^\s*[-•*]\s+", "", l2), style="List Bullet")
        elif re.match(r"^\s*\d+[.)]\s+", l2):
            d.add_paragraph(re.sub(r"^\s*\d+[.)]\s+", "", l2), style="List Number")
        else:
            d.add_paragraph(l2)
    carpeta = os.path.join(os.path.expanduser("~"), "Documents", "ODIN")
    os.makedirs(carpeta, exist_ok=True)
    nombre = re.sub(r'[\\/:*?"<>|]', "", titulo).strip()[:60] or "Documento"
    ruta = os.path.join(carpeta, "%s %s.docx" % (nombre, time.strftime("%Y-%m-%d %H%M")))
    d.save(ruta)
    os.startfile(ruta)
    return ruta

class Bateria(ctypes.Structure):
    _fields_ = [("ACLineStatus", ctypes.c_byte), ("BatteryFlag", ctypes.c_byte), ("BatteryLifePercent", ctypes.c_byte),
                ("SystemStatusFlag", ctypes.c_byte), ("BatteryLifeTime", ctypes.c_ulong), ("BatteryFullLifeTime", ctypes.c_ulong)]

def bateria():
    b = Bateria()
    ctypes.windll.kernel32.GetSystemPowerStatus(ctypes.byref(b))
    pct = b.BatteryLifePercent & 0xFF
    if pct == 255:
        return "La laptop está conectada a la corriente."
    return "La laptop tiene %d%% de batería%s." % (pct, ", y está cargando" if b.ACLineStatus == 1 else "")

def nombre_lindo(ruta):
    return os.path.splitext(os.path.basename(ruta))[0]

# ================================================================ órdenes

def ejecutar(accion, valor, extra=None):
    v = (valor or "").strip()
    extra = extra or {}
    if accion == "estado":
        return "La laptop %s está encendida y lista." % NOMBRE_PC
    if accion == "apagar":
        cmd(["shutdown", "/s", "/t", "30"]); return "La laptop se apagará en 30 segundos. Diga «cancela el apagado» si cambia de opinión."
    if accion == "reiniciar":
        cmd(["shutdown", "/r", "/t", "30"]); return "La laptop se reiniciará en 30 segundos."
    if accion == "cancelar":
        cmd(["shutdown", "/a"]); return "Cancelé el apagado de la laptop."
    if accion == "suspender":
        threading.Timer(2, lambda: cmd(["rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"])).start(); return "Suspendiendo la laptop."
    if accion == "bloquear":
        user32.LockWorkStation(); return "Bloqueé la laptop."
    if accion == "volumen":
        if v == "subir": tecla(VK["vol_arriba"], 5); return "Subí el volumen de la laptop."
        if v == "bajar": tecla(VK["vol_abajo"], 5); return "Bajé el volumen de la laptop."
        if v == "silenciar": tecla(VK["silencio"]); return "Silencié la laptop."
        if v.isdigit():
            tecla(VK["vol_abajo"], 50); tecla(VK["vol_arriba"], max(0, min(100, int(v))) // 2)
            return "Volumen de la laptop al %s por ciento." % v
    if accion == "media":
        tecla(VK.get(v, VK["play"])); return {"play": "Listo.", "siguiente": "Siguiente.", "anterior": "Anterior.", "detener": "Detenido."}.get(v, "Listo.")
    if accion == "abrir":
        return abrir(v)
    if accion == "cerrar":
        return cerrar(v)
    if accion == "youtube":
        return youtube(v)
    if accion == "buscar":
        webbrowser.open("https://www.google.com/search?q=" + urllib.parse.quote(v)); return "Busqué %s en la laptop." % v
    if accion == "web":
        webbrowser.open(v if v.startswith("http") else "https://" + v); return "Abrí la página en la laptop."
    if accion == "bateria":
        return bateria()
    if accion in ("escribir", "dictar"):
        escribir(v); return "Escrito." if accion == "dictar" else "Escribí el texto en la laptop."
    if accion == "tecla":
        return "Listo." if combinacion(v) else "No conozco la tecla %s." % v
    if accion == "hablar":
        hablar(v); return "Lo dije en la laptop."
    if accion == "aviso":
        aviso_en_pantalla(extra.get("titulo") or "ODÍN", v)
        return "ok"
    if accion == "documento":
        ruta = documento_word(extra.get("titulo") or "Documento", v)
        return "Creé el documento «%s» en Documentos, carpeta ODIN, y lo abrí en Word." % nombre_lindo(ruta)
    if accion == "recientes":
        l = recientes(int(v) if v.isdigit() else 5)
        if not l:
            return "No encontré documentos recientes en la laptop."
        return "Sus archivos recientes en la laptop: " + "; ".join(nombre_lindo(p) for p in l) + "."
    if accion == "abrir_reciente":
        l = recientes(10)
        if not l:
            return "No encontré documentos recientes."
        q = normal(v)
        elegido = l[0] if not q or q in ("ultimo", "ultimo documento", "ultimo archivo") else next((p for p in l if q in normal(nombre_lindo(p))), None)
        if not elegido:
            hallados = buscar_archivos(v, 1)
            elegido = hallados[0] if hallados else None
        if not elegido:
            return "No encontré «%s» en la laptop." % v
        os.startfile(elegido)
        return "Abrí «%s» en la laptop." % nombre_lindo(elegido)
    if accion == "imprimir":
        if not v or normal(v) in ("esto", "el documento", "documento", "lo abierto", "pantalla"):
            combinacion("ctrl+p")
            return "Abrí la ventana de impresión en la laptop. Revise y toque Imprimir."
        hallados = buscar_archivos(v, 1) if normal(v) not in ("ultimo", "ultimo documento") else recientes(1)
        if not hallados:
            return "No encontré «%s» para imprimir." % v
        try:
            os.startfile(hallados[0], "print")
            return "Mandé a imprimir «%s» en la impresora predeterminada." % nombre_lindo(hallados[0])
        except Exception:
            return "Windows no pudo imprimir ese tipo de archivo directamente."
    if accion == "buscar_archivo":
        l = buscar_archivos(v, 5)
        return json.dumps([{"id": registrar_archivo(p), "nombre": os.path.basename(p), "tam": os.path.getsize(p)} for p in l])
    return "No sé hacer eso en la laptop todavía."

def registrar_archivo(ruta):
    i = uuid.uuid4().hex[:12]
    pendientes_archivo[i] = ruta
    return i

# ================================================================ eventos hacia el celular

def enviar_al_celular(rutas):
    for r in rutas:
        if os.path.isfile(r):
            i = registrar_archivo(r)
            eventos.put({"tipo": "archivo", "id": i, "nombre": os.path.basename(r), "tam": os.path.getsize(r)})
            log("Enviando al celular: %s" % os.path.basename(r))
    if not celular_en_linea():
        log("El celular no está conectado ahora; se enviará cuando ODÍN se conecte.")

def decir_a_odin(texto):
    if texto.strip():
        eventos.put({"tipo": "texto", "texto": texto.strip()})
        chat("Usted", texto.strip())

# ================================================================ red

class Manejador(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def responder(self, codigo, datos, tipo="application/json; charset=utf-8"):
        b = datos if isinstance(datos, (bytes, bytearray)) else json.dumps(datos).encode("utf-8")
        self.send_response(codigo)
        self.send_header("Content-Type", tipo)
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def parametros(self):
        return dict(urllib.parse.parse_qsl(urllib.parse.urlparse(self.path).query))

    def autorizado(self, token):
        ok = token in conf.get("tokens", [])
        if ok:
            ultimo_contacto[0] = time.time()
        return ok

    def do_GET(self):
        ruta = urllib.parse.urlparse(self.path).path
        p = self.parametros()
        if ruta == "/estado":
            return self.responder(200, {"app": "VELKYRA_PC", "nombre": NOMBRE_PC, "version": VERSION})
        if not self.autorizado(p.get("token")):
            return self.responder(403, {"ok": False, "msg": "No autorizado"})
        if ruta == "/pantalla":
            try:
                return self.responder(200, captura_jpeg(int(p.get("ancho", "1280")), int(p.get("calidad", "55"))), "image/jpeg")
            except Exception as e:
                return self.responder(500, {"ok": False, "msg": str(e)})
        if ruta == "/esperar":
            # El celular espera aquí hasta 25 s a que pase algo (archivo, algo que el usuario le dijo a ODÍN en la laptop…)
            try:
                ev = eventos.get(timeout=25)
                return self.responder(200, ev)
            except queue.Empty:
                return self.responder(200, {"tipo": "nada"})
        if ruta == "/descargar":
            r = pendientes_archivo.get(p.get("id", "")) or pendientes_audio.get(p.get("id", ""))
            if not r or not os.path.isfile(r):
                return self.responder(404, {"ok": False})
            with open(r, "rb") as f:
                datos = f.read()
            log("El celular descargó %s" % os.path.basename(r))
            return self.responder(200, datos, "application/octet-stream")
        self.responder(404, {})

    def do_POST(self):
        ruta = urllib.parse.urlparse(self.path).path
        p = self.parametros()
        n = int(self.headers.get("Content-Length", "0"))
        if ruta == "/subir":
            if not self.autorizado(p.get("token")):
                return self.responder(403, {"ok": False})
            nombre = os.path.basename(p.get("nombre", "archivo")) or "archivo"
            os.makedirs(RECIBIDOS, exist_ok=True)
            destino = os.path.join(RECIBIDOS, nombre)
            base, ext = os.path.splitext(destino)
            k = 1
            while os.path.exists(destino):
                destino = "%s (%d)%s" % (base, k, ext); k += 1
            with open(destino, "wb") as f:
                restante = n
                while restante > 0:
                    trozo = self.rfile.read(min(1 << 20, restante))
                    if not trozo:
                        break
                    f.write(trozo); restante -= len(trozo)
            log("Recibido del celular: %s" % os.path.basename(destino))
            aviso_en_pantalla("Archivo del celular", os.path.basename(destino), abrir=destino)
            return self.responder(200, {"ok": True, "msg": "Guardado en Descargas › Del celular.", "ruta": destino})
        try:
            d = json.loads(self.rfile.read(n).decode("utf-8") or "{}")
        except Exception:
            return self.responder(400, {"ok": False})
        if ruta == "/local_enviar":
            # «Enviar a › Celular (ODÍN)» desde el explorador de Windows (solo desde esta misma laptop)
            if self.client_address[0] != "127.0.0.1":
                return self.responder(403, {"ok": False})
            enviar_al_celular(d.get("rutas", []))
            return self.responder(200, {"ok": True})
        if ruta == "/emparejar":
            if str(d.get("pin", "")).strip() == conf["pin"]:
                t = secrets.token_hex(16)
                conf.setdefault("tokens", []).append(t)
                guardar(conf)
                ultimo_contacto[0] = time.time()
                log("Celular conectado: %s" % d.get("telefono", "ODÍN"))
                return self.responder(200, {"ok": True, "token": t, "nombre": NOMBRE_PC, "version": VERSION})
            log("Intento de conexión con código incorrecto")
            return self.responder(403, {"ok": False, "msg": "Código incorrecto"})
        if not self.autorizado(d.get("token")):
            return self.responder(403, {"ok": False, "msg": "No autorizado. Vuelva a conectar el celular."})
        if ruta == "/control":
            try:
                if d.get("tipo") == "texto":
                    escribir(d.get("texto", ""))
                elif d.get("tipo") == "tecla":
                    combinacion(d.get("tecla", ""))
                else:
                    mouse(d.get("tipo", "clic"), d.get("x"), d.get("y"), d.get("x2"), d.get("y2"), d.get("cantidad", 0))
                return self.responder(200, {"ok": True})
            except Exception as e:
                return self.responder(500, {"ok": False, "msg": str(e)})
        if ruta == "/respuesta":
            # Lo que ODÍN respondió a algo que se le dijo desde la laptop
            texto = d.get("texto", "")
            chat("ODÍN", texto)
            if d.get("hablar", True):
                hablar(texto)
            return self.responder(200, {"ok": True})
        if ruta == "/orden":
            accion, valor = d.get("accion", ""), d.get("valor", "")
            try:
                msg = ejecutar(accion, valor, d)
            except Exception as e:
                msg = "No pude hacerlo en la laptop: %s" % e
            if accion not in ("aviso", "dictar", "buscar_archivo"):
                log("%s %s → %s" % (accion, valor[:40], msg[:80]))
            return self.responder(200, {"ok": True, "msg": msg})
        self.responder(404, {})

def servidor_http():
    ThreadingHTTPServer(("0.0.0.0", PUERTO_HTTP), Manejador).serve_forever()

def servidor_udp():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("0.0.0.0", PUERTO_UDP))
    while True:
        try:
            datos, origen = s.recvfrom(256)
            if datos.startswith(b"VELKYRA_PC?"):
                s.sendto(("VELKYRA_PC|%s|%d" % (NOMBRE_PC, PUERTO_HTTP)).encode("utf-8"), origen)
        except Exception:
            time.sleep(1)

def ip_local():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "sin red"

# ================================================================ grabar la voz (para hablarle a ODÍN desde la laptop)

class Grabadora:
    """Graba el micrófono de la laptop con la API de Windows (sin programas extra)."""
    def __init__(self):
        self.activa = False
        self.ruta = None

    def mci(self, orden):
        buf = ctypes.create_unicode_buffer(256)
        ctypes.windll.winmm.mciSendStringW(orden, buf, 255, 0)
        return buf.value

    def iniciar(self):
        if self.activa:
            return
        self.ruta = os.path.join(tempfile.gettempdir(), "odin_voz_%d.wav" % int(time.time()))
        self.mci("close odin")
        self.mci("open new type waveaudio alias odin")
        self.mci("set odin bitspersample 16 samplespersec 16000 channels 1")
        self.mci("record odin")
        self.activa = True

    def detener(self):
        if not self.activa:
            return None
        self.activa = False
        self.mci("stop odin")
        self.mci('save odin "%s"' % self.ruta)
        self.mci("close odin")
        return self.ruta if os.path.isfile(self.ruta) and os.path.getsize(self.ruta) > 8000 else None

grabadora = Grabadora()

def alternar_voz():
    """Primer toque: empieza a escuchar. Segundo toque (o 12 s): manda lo dicho a ODÍN."""
    if not grabadora.activa:
        grabadora.iniciar()
        estado_voz("🔴 Escuchando… (toque de nuevo o Ctrl+Alt+O para enviar)")
        def limite(ruta_antes=grabadora.ruta):
            time.sleep(12)
            if grabadora.activa and grabadora.ruta == ruta_antes:
                alternar_voz()
        threading.Thread(target=limite, daemon=True).start()
    else:
        ruta = grabadora.detener()
        if not ruta:
            estado_voz("No se escuchó nada. Revise el micrófono.")
            return
        i = uuid.uuid4().hex[:12]
        pendientes_audio[i] = ruta
        eventos.put({"tipo": "audio", "id": i})
        estado_voz("Enviado a ODÍN…" if celular_en_linea() else "El celular no está conectado: lo envío cuando ODÍN se conecte.")

def atajo_global():
    """Ctrl+Alt+O en cualquier momento: hablarle a ODÍN."""
    if not ES_WINDOWS:
        return
    MOD_ALT, MOD_CONTROL, WM_HOTKEY = 0x1, 0x2, 0x312
    if not user32.RegisterHotKey(None, 7, MOD_CONTROL | MOD_ALT, ord("O")):
        log("No pude registrar el atajo Ctrl+Alt+O (otra app lo usa).")
        return
    import ctypes.wintypes as wt
    msg = wt.MSG()
    while user32.GetMessageW(ctypes.byref(msg), None, 0, 0) != 0:
        if msg.message == WM_HOTKEY:
            tk_root.after(0, alternar_voz)

# ================================================================ «Enviar a › Celular (ODÍN)»

def instalar_enviar_a():
    try:
        carpeta = os.path.join(os.environ["APPDATA"], r"Microsoft\Windows\SendTo")
        acceso = os.path.join(carpeta, "Celular (ODÍN).lnk")
        if os.path.exists(acceso):
            return
        ps = ("$s=(New-Object -ComObject WScript.Shell).CreateShortcut('%s');$s.TargetPath='%s';$s.Arguments='--enviar';$s.Save()"
              % (acceso.replace("'", "''"), sys.executable.replace("'", "''")))
        subprocess.run(["powershell", "-NoProfile", "-Command", ps], creationflags=0x08000000, timeout=15)
        log("Listo: clic derecho en un archivo › Enviar a › Celular (ODÍN).")
    except Exception:
        pass

# ================================================================ inicio con Windows

def inicio_windows(activar):
    import winreg
    k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Run", 0, winreg.KEY_SET_VALUE | winreg.KEY_QUERY_VALUE)
    if activar:
        winreg.SetValueEx(k, "VELKYRA PC Link", 0, winreg.REG_SZ, '"%s" --oculto' % sys.executable)
    else:
        try:
            winreg.DeleteValue(k, "VELKYRA PC Link")
        except FileNotFoundError:
            pass
    winreg.CloseKey(k)

def inicio_activado():
    try:
        import winreg
        k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Run")
        winreg.QueryValueEx(k, "VELKYRA PC Link")
        return True
    except Exception:
        return False

# ================================================================ ventana

AZUL, PANEL, CIAN, TEXTO, SUAVE = "#050B18", "#0C1A33", "#22D3FF", "#E8F7FF", "#7FA6C2"
tk_root = None
_chat = []
_estado_voz = [""]

def chat(quien, texto):
    _chat.append((quien, texto))
    del _chat[:-40]

def estado_voz(t):
    _estado_voz[0] = t

def aviso_en_pantalla(titulo, texto, abrir=None):
    """Ventanita en la esquina con el aviso del celular (y lo lee en voz alta si está activado)."""
    if tk_root is None:
        return
    if conf.get("leer_avisos") and not abrir:
        hablar("%s. %s" % (titulo, texto))
    if not conf.get("mostrar_avisos"):
        return
    def mostrar():
        import tkinter as tk
        v = tk.Toplevel(tk_root)
        v.overrideredirect(True)
        v.attributes("-topmost", True)
        v.configure(bg=CIAN)
        marco = tk.Frame(v, bg=PANEL, padx=14, pady=10)
        marco.pack(padx=1, pady=1)
        tk.Label(marco, text="ODÍN · " + titulo, font=("Segoe UI", 10, "bold"), fg=CIAN, bg=PANEL, anchor="w").pack(fill="x")
        tk.Label(marco, text=texto[:300], font=("Segoe UI", 10), fg=TEXTO, bg=PANEL, wraplength=320, justify="left", anchor="w").pack(fill="x")
        v.update_idletasks()
        w, h = v.winfo_width(), v.winfo_height()
        v.geometry("+%d+%d" % (v.winfo_screenwidth() - w - 18, v.winfo_screenheight() - h - 70))
        def clic(_):
            if abrir:
                try:
                    os.startfile(os.path.dirname(abrir))
                except Exception:
                    pass
            v.destroy()
        for wdg in (v, marco) + tuple(marco.winfo_children()):
            wdg.bind("<Button-1>", clic)
        v.after(9000, v.destroy)
    tk_root.after(0, mostrar)

def ventana():
    import tkinter as tk
    from tkinter import filedialog
    global tk_root
    r = tk_root
    r.title("VELKYRA PC Link")
    r.configure(bg=AZUL)
    r.geometry("460x720")
    r.minsize(420, 600)
    tk.Label(r, text="VELKYRA PC Link", font=("Segoe UI", 20, "bold"), fg=CIAN, bg=AZUL).pack(pady=(16, 0))
    tk.Label(r, text="ODÍN controla esta laptop desde su celular", font=("Segoe UI", 10), fg=SUAVE, bg=AZUL).pack()

    # --- Conexión
    caja1 = tk.Frame(r, bg=PANEL, padx=12, pady=8); caja1.pack(fill="x", padx=14, pady=(12, 6))
    tk.Label(caja1, text="Código para conectar el celular", font=("Segoe UI", 10), fg=TEXTO, bg=PANEL).pack()
    pin = tk.Label(caja1, text=" ".join(conf["pin"]), font=("Consolas", 26, "bold"), fg=CIAN, bg=PANEL); pin.pack()
    info = tk.Label(caja1, text="", font=("Segoe UI", 9), fg=SUAVE, bg=PANEL); info.pack()

    # --- Hablar con ODÍN
    caja2 = tk.Frame(r, bg=PANEL, padx=12, pady=8); caja2.pack(fill="both", expand=True, padx=14, pady=6)
    tk.Label(caja2, text="Hablar con ODÍN desde la laptop", font=("Segoe UI", 11, "bold"), fg=TEXTO, bg=PANEL).pack(anchor="w")
    boton_voz = tk.Button(caja2, text="🎤  Hablar  (Ctrl+Alt+O)", command=alternar_voz, bg=CIAN, fg=AZUL, font=("Segoe UI", 11, "bold"), relief="flat", pady=6)
    boton_voz.pack(fill="x", pady=(6, 2))
    lbl_voz = tk.Label(caja2, text="", font=("Segoe UI", 9), fg=SUAVE, bg=PANEL); lbl_voz.pack(anchor="w")
    fila = tk.Frame(caja2, bg=PANEL); fila.pack(fill="x", pady=4)
    entrada = tk.Entry(fila, bg="#08142A", fg=TEXTO, insertbackground=TEXTO, relief="flat", font=("Segoe UI", 11))
    entrada.pack(side="left", fill="x", expand=True, ipady=5)
    def enviar_texto(_=None):
        decir_a_odin(entrada.get()); entrada.delete(0, "end")
    entrada.bind("<Return>", enviar_texto)
    tk.Button(fila, text="Enviar", command=enviar_texto, bg="#16305A", fg=TEXTO, relief="flat", padx=10).pack(side="left", padx=(6, 0))
    conversacion = tk.Text(caja2, height=10, bg="#08142A", fg=TEXTO, relief="flat", font=("Segoe UI", 10), wrap="word")
    conversacion.pack(fill="both", expand=True, pady=(4, 0))
    conversacion.tag_config("odin", foreground=CIAN)

    # --- Archivos y opciones
    caja3 = tk.Frame(r, bg=PANEL, padx=12, pady=8); caja3.pack(fill="x", padx=14, pady=6)
    def elegir():
        rutas = filedialog.askopenfilenames(title="Enviar al celular")
        if rutas:
            enviar_al_celular(list(rutas))
    tk.Button(caja3, text="📤  Enviar archivos al celular…", command=elegir, bg="#16305A", fg=TEXTO, relief="flat", pady=4).pack(fill="x")
    tk.Button(caja3, text="📂  Abrir lo recibido del celular", command=lambda: (os.makedirs(RECIBIDOS, exist_ok=True), os.startfile(RECIBIDOS)),
              bg="#16305A", fg=TEXTO, relief="flat", pady=4).pack(fill="x", pady=(4, 0))
    opciones = tk.Frame(caja3, bg=PANEL); opciones.pack(fill="x", pady=(6, 0))
    def casilla(texto, clave=None, valor=False, al_cambiar=None):
        var = tk.BooleanVar(value=conf.get(clave, valor) if clave else valor)
        def cambio():
            if clave:
                conf[clave] = var.get(); guardar(conf)
            if al_cambiar:
                al_cambiar(var.get())
        tk.Checkbutton(opciones, text=texto, variable=var, command=cambio, bg=PANEL, fg=TEXTO, selectcolor=AZUL,
                       activebackground=PANEL, activeforeground=TEXTO, anchor="w").pack(fill="x")
    casilla("Mostrar aquí los avisos del celular (mensajes, llamadas)", "mostrar_avisos", True)
    casilla("Leer los avisos en voz alta", "leer_avisos", True)
    def cambiar_inicio(v):
        try:
            inicio_windows(v)
        except Exception as e:
            log("No pude cambiar el inicio: %s" % e)
    casilla("Iniciar con Windows", valor=inicio_activado(), al_cambiar=cambiar_inicio)
    def nuevo():
        conf["pin"] = "%06d" % random.randint(0, 999999)
        conf["tokens"] = []
        guardar(conf)
        pin.config(text=" ".join(conf["pin"]))
        log("Nuevo código. Los celulares conectados deberán volver a conectarse.")
    tk.Button(caja3, text="Nuevo código (desconecta los celulares)", command=nuevo, bg=PANEL, fg=SUAVE, relief="flat").pack(anchor="w")

    registro_txt = tk.Label(r, text="", font=("Consolas", 8), fg="#3E5F7A", bg=AZUL, justify="left", anchor="w")
    registro_txt.pack(fill="x", padx=16)
    tk.Label(r, text="Desarrollado por VELKYRA", font=("Segoe UI", 8), fg="#3E5F7A", bg=AZUL).pack(pady=(0, 8))

    visto = [0]
    def refrescar():
        estado = "🟢 Celular conectado" if celular_en_linea() else "⚪ Esperando al celular"
        info.config(text="%s   ·   %s   ·   IP %s" % (estado, NOMBRE_PC, ip_local()))
        lbl_voz.config(text=_estado_voz[0])
        boton_voz.config(text="⏹  Enviar a ODÍN" if grabadora.activa else "🎤  Hablar  (Ctrl+Alt+O)",
                         bg="#FF4D6D" if grabadora.activa else CIAN)
        if len(_chat) != visto[0]:
            visto[0] = len(_chat)
            conversacion.delete("1.0", "end")
            for quien, t in _chat[-20:]:
                conversacion.insert("end", "%s: " % quien, "odin" if quien == "ODÍN" else None)
                conversacion.insert("end", t + "\n\n")
            conversacion.see("end")
        registro_txt.config(text="\n".join(registro[-3:]))
        r.after(700, refrescar)
    refrescar()
    r.protocol("WM_DELETE_WINDOW", r.iconify)  # cerrar solo minimiza: sigue funcionando
    if "--oculto" in sys.argv:
        r.iconify()
    r.mainloop()

# ================================================================ inicio

def ya_abierto():
    try:
        socket.create_connection(("127.0.0.1", PUERTO_HTTP), timeout=0.5).close()
        return True
    except OSError:
        return False

if __name__ == "__main__":
    rutas_enviar = [a for a in sys.argv[1:] if not a.startswith("--")]
    if "--enviar" in sys.argv:
        # Lanzado desde «Enviar a › Celular (ODÍN)»
        if ya_abierto():
            req = urllib.request.Request("http://127.0.0.1:%d/local_enviar" % PUERTO_HTTP,
                                         data=json.dumps({"rutas": rutas_enviar}).encode("utf-8"), headers={"Content-Type": "application/json"})
            try:
                urllib.request.urlopen(req, timeout=5).read()
            except Exception:
                pass
            sys.exit(0)
    elif ya_abierto():
        ctypes.windll.user32.MessageBoxW(0, "VELKYRA PC Link ya está funcionando (revise la barra de tareas).", "VELKYRA PC Link", 0x40)
        sys.exit(0)
    import tkinter as tk
    tk_root = tk.Tk()
    threading.Thread(target=servidor_http, daemon=True).start()
    threading.Thread(target=servidor_udp, daemon=True).start()
    threading.Thread(target=atajo_global, daemon=True).start()
    threading.Thread(target=instalar_enviar_a, daemon=True).start()
    if rutas_enviar:
        enviar_al_celular(rutas_enviar)
    log("Listo. Esperando a ODÍN en la red wifi.")
    ventana()
