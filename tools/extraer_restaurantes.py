#!/usr/bin/env python3
"""Extrae `tools/restaurantes.csv` desde los PDF nutricionales oficiales de cada cadena.

POR QUE EXISTE
--------------
Las cadenas de restauracion son la tercera capa de datos de la app: lo que no esta envasado, no
tiene codigo de barras y por tanto Open Food Facts no puede tener (ver RestaurantFoods.kt). No hay
ningun volcado publico equivalente al de la USDA, asi que la unica fuente admisible es la ficha
nutricional que publica cada cadena para Espana, y eso llega en PDF.

Este script es la primera de dos etapas:

    PDF oficial  --[extraer_restaurantes.py]-->  tools/restaurantes.csv  --[gen_restaurantes.py]-->  RestaurantFoods.kt

El CSV intermedio existe para que la extraccion sea **revisable**: es texto plano, se lee de un
vistazo, se puede corregir a mano y entra en el repositorio. El PDF no.

POR QUE HAY UN FILTRO Y NO SOLO UN PARSEO
-----------------------------------------
Dos razones, las dos comprobadas sobre los PDF reales:

1. **Extraer texto de un PDF pierde la disposicion en dos dimensiones.** Las columnas se vuelven una
   fila de numeros y un solo numero mal partido desplaza todos los demas. Visto de verdad: "7, 5" en
   el PDF de Five Guys sale como dos tokens.

2. **Los PDF oficiales tienen errores.** En el de Burger King, el "Cheddar Wave Carne (2 Carnes)"
   declara 821 kcal, pero sus macros reconstruyen 951, y su grasa (42,7 g) es **menor** que la de la
   version de una sola carne (49,8 g), lo que es imposible. El "Chicken Krispper" declara 657,7 g de
   sal. Y varias filas tienen el kJ descuadrado respecto al kcal.

La defensa contra las dos cosas es la misma: **reconstruir las kcal desde los macros y comparar**.
Si no cuadra, la fila **se descarta y se informa**, nunca se "arregla". Un error de parseo se
convierte asi en una fila que falta, no en un dato falso, que es la unica de las dos cosas que se
puede detectar despues.

La reconstruccion usa los factores del Anexo XIV del Reglamento (UE) 1169/2011 (proteina 4, hidratos
4, grasa 9, fibra 2), no la regla 4/4/9 pelada, porque la fibra si aparece declarada en estos PDF y
en unas patatas o un pan pesa lo suficiente para mover el resultado.

COMO SE USA
-----------
    python tools/extraer_restaurantes.py <pdf_burger_king> <pdf_kfc> <pdf_taco_bell>         <dir_fichas_mcdonalds> <pdf_five_guys>

Cualquiera de los cinco se puede omitir pasando "-" en su lugar. El de McDonald's no es un PDF sino
un DIRECTORIO con fichas de producto guardadas del navegador (Ctrl+S, "pagina web, solo HTML"),
porque esa cadena no publica ningun documento descargable y su web bloquea las peticiones
automaticas. Ver la cabecera de `extraer_mcdonalds`.
"""
import csv
import json
import os
import re
import sys
import unicodedata

AQUI = os.path.dirname(os.path.abspath(__file__))
DESTINO_CSV = os.path.join(AQUI, "restaurantes.csv")
DESTINO_RECHAZOS = os.path.join(AQUI, "restaurantes-rechazados.txt")

try:
    from pypdf import PdfReader
except ImportError:
    sys.exit("Falta pypdf. Instalalo con: python -m pip install pypdf")

# Margen entre las kcal declaradas y las reconstruidas desde los macros. Hay DOS umbrales, y la
# razon de que sean dos se descubrio mirando como se reparten los desvios reales.
#
# Al medir las 500 filas, los desvios no salieron repartidos al azar: en KFC hay un **racimo
# sistematico** de veinte filas entre el 12 % y el 16 %, casi todas pollo frito, y luego una cola
# larga y suelta (42 %, 93 %, 258 %, una del 1601 %).
#
# Esas dos poblaciones son dos cosas distintas:
#
# - Un fallo de parseo desplaza columnas, asi que produce desvios **grandes y aleatorios**. Es la
#   cola.
# - Un sesgo constante del 15 % repetido en veinte filas distintas del mismo tipo de producto no lo
#   puede causar un parseo torcido: es **el dato publicado**. Se verifico ademas que el peso de la
#   racion de esas filas sale identico desde los cuatro macros, lo que solo pasa si las columnas
#   estan bien leidas.
#
# Asi que rechazar el racimo seria tirar datos oficiales correctos por el motivo equivocado, y
# aceptar la cola seria importar basura. De ahi los dos umbrales:
TOLERANCIA_KCAL = 0.12   # por debajo, la fila cuadra y no hace falta decir nada
MAX_DESVIO_KCAL = 0.35   # por encima, se rechaza: no hay lectura creible que de eso
# Entre los dos, la fila **entra pero marcada**: el generador deja un aviso encima de ella en el
# fichero Kotlin con el desvio exacto, para que quede por escrito de donde viene la incoherencia y
# no se confunda con un error nuestro.

# Una fila con menos kcal que esto no es comida: son refrescos light, cafes solos, infusiones y
# salsas de cero. No se descartan por sospechosas sino porque no aportan nada que registrar, y
# ademas son justo las que el filtro de Atwater no puede juzgar (dividir por cero).
MIN_KCAL_UNIDAD = 5.0

# Peso de unidad admisible. Por debajo de 5 g es un parseo torcido; por encima de 2 kg es un cubo
# para compartir mal interpretado como racion individual.
MIN_PESO_G = 5
# 1500 g, no 2000: por encima de ese peso `PortionPickerSheet` descarta la racion como no creible
# (NutritionScreen.kt, el tope de `servingQuantity`) y el producto perderia su boton "1 unidad" sin
# que nada lo avise. Los dos limites tienen que decir lo mismo. El mayor de la tabla son 1017 g.
MAX_PESO_G = 1500

# Tope de longitud del nombre, igual que MAX_NAME_LENGTH en server/.../routes/NutritionRoutes.kt.
# Si los dos se separan, aparecen productos que se pueden buscar pero no guardar.
MAX_NOMBRE = 120


def limpiar_nombre(texto):
    """Normaliza el nombre comercial: fuera marcas registradas, traduccion y espacios de sobra."""
    t = texto.replace("�", "")              # restos de simbolos no mapeados (®, ™)
    t = t.replace("®", "").replace("™", "").replace("©", "")
    # Los PDF bilingues traen el nombre dos veces, "Patatas Fritas Pequenas / Small French Fries", y
    # se queda el castellano. Primero se colapsan los pares de parentesis que Burger King usa para
    # las variantes, "(1 Carne) / (1 Patty)" -> "(1 Carne)", porque esa barra NO separa idiomas sino
    # que esta dentro del nombre; si se partiera por ella se perderia cual de las variantes es.
    # Cuando las dos mitades llevan la cantidad y **no coinciden**, manda la inglesa. No es un
    # capricho: el PDF de Burger King trae "Stacker Plant Based (1 Carnes) / 3 Patties)", con el
    # castellano mal escrito, y los pesos de la familia (237/327/447 g para 1/2/3 carnes) confirman
    # que la fila de 447 g es la de tres. Quedarse con el castellano dejaba dos productos que se
    # diferenciaban en una `s` final y en 471 kcal.
    izq = re.search(r"\((\d+)\s*[^)]*\)", t)
    if izq:
        tras_barra = t.partition("/")[2]
        der = re.search(r"\(?(\d+)\s*[Pp]att", tras_barra)
        if der and der.group(1) != izq.group(1):
            t = t[:izq.start(1)] + der.group(1) + t[izq.end(1):]
    t = re.sub(r"\(([^)]*)\)\s*/\s*\([^)]*\)", r"(\1)", t)
    # "CebollaTM": el PDF escribe la marca registrada como dos letras pegadas al nombre.
    t = re.sub(r"(?<=[a-záéíóúñ])TM\b", "", t)
    # El asterisco marca "solo en restaurantes adheridos": es una nota al pie, no el nombre.
    t = t.replace("*", "")
    # Ya solo quedan barras que separan idiomas. Pero la CANTIDAD puede venir solo en la mitad
    # inglesa ("King Aros de Cebolla / Onion Rings (x5)"), y sin ella los tres tamanos del mismo
    # producto colapsan en un nombre repetido y se pierden dos de los tres. Se rescata.
    if "/" in t and not t.strip().startswith("/"):
        izquierda, _, derecha = t.partition("/")
        cantidad = re.search(r"\(x\s*\d+\)", derecha)
        t = izquierda.strip()
        if cantidad and "(x" not in t:
            t = f"{t} {cantidad.group(0).replace(' ', '')}"
    t = re.sub(r"\s+", " ", t).strip(" -–—\t")
    return t


# Lineas sin numeros que NO son el nombre de un producto aunque esten justo encima de uno. Se
# reconocen por forma, no por lista negra, porque una lista negra no sobrevive a la siguiente version
# del PDF. Comprobado contra el PDF de Burger King, donde conviven las cuatro clases.
UNIDAD_DE_CABECERA = re.compile(r"\((?:g|mg|kj|kcal\.?|KJ|Kcal\.?)\)\s*$", re.IGNORECASE)


def es_nombre_continuado(linea, permitir_coma_final=False):
    """true si [linea] es un nombre de producto partido en dos lineas por el maquetador.

    Pasa de verdad: Burger King escribe "King Fries Queso + Bacon + Cebolla Crujiente" en una linea y
    los numeros en la siguiente, detras del nombre en ingles. Sin esto, el producto entraria con su
    nombre en ingles.

    Se exige que la linea parezca un nombre y no ninguna de las otras tres cosas que tambien vienen
    sin numeros:
    - un fragmento de cabecera de tabla ("Peso (g)", "Sodio (mg)", "Valor", "Grasas")
    - un titulo de seccion ("Extras", "A TU MANERA")
    - texto legal al pie, que es largo y va en mayusculas
    """
    l = linea.strip()
    if l.endswith(",") and not permitir_coma_final:
        return False
    if "/" in l:
        # Los titulos de seccion de Burger King van siempre bilingues con barra ("Hamburguesas /
        # Hamburgers", "Postres / Desserts") y las continuaciones de nombre NUNCA la llevan. Sin esta
        # linea, el titulo se tomaba por nombre y renombraba la primera fila de cada seccion: asi
        # desaparecio el Whopper, que paso a llamarse "Hamburguesas".
        return False
    if len(l) < 4 or len(l) > 55:
        return False                     # el texto legal es largo; un fragmento suelto, corto
    if UNIDAD_DE_CABECERA.search(l):
        return False                     # "Peso (g)", "Sodio (mg)", "Energetico (KJ)"
    if len(l.split()) < 2:
        return False                     # "Valor", "Grasas", "Extras"
    letras = [c for c in l if c.isalpha()]
    if not letras:
        # Sin una sola letra no es un nombre: "- 2 -", "(x5) (x3)", "+ + +". Antes pasaban, porque el
        # guardia de mayusculas de abajo no actuaba con la lista vacia, y como `pendiente` solo se
        # limpia al consumir una fila, un numero de pagina o un separador podia quedarse pegado y
        # renombrar el siguiente producto. En el PDF actual de Burger King no ocurre porque es de una
        # sola pagina; en cuanto publiquen uno de dos, seria el siguiente caso.
        return False
    if all(c.isupper() for c in letras):
        return False                     # "A TU MANERA", "TODOS LOS DERECHOS RESERVADOS"
    return True


def unir_seccion_y_nombre(seccion, nombre):
    """Junta la seccion con el nombre colapsando la palabra que se repite en la costura.

    "Ensalada De Pollo" + "Pollo Asado" daria "Ensalada De Pollo Pollo Asado". Quitando el duplicado
    sale "Ensalada De Pollo Asado", que dice exactamente lo mismo y se lee como lo diria una persona.
    No vale con el plegado de `quitar_titulo_redundante`, que compara titulos enteros: aqui lo que se
    repite es solo la ultima palabra de uno y la primera del otro.
    """
    if not seccion:
        return nombre
    if not nombre:
        return seccion
    izq, der = seccion.split(), nombre.split()
    if izq and der and izq[-1].lower() == der[0].lower():
        der = der[1:]
    return " ".join(izq + der)


def quitar_titulo_redundante(titulos):
    """Quita el titulo de categoria cuando el titulo del producto ya lo dice.

    Taco Bell encabeza la categoria y debajo el producto, y juntarlos a ciegas da nombres con
    tartamudeo: "Quesadillas Quesadilla Solo Queso" o "Tacos Crunchy Taco Supreme Carne picada" —
    mientras sus hermanos, que vienen despues de la primera fila de datos y ya no arrastran la
    categoria, se quedan en "Crunchy Taco Carne Picada". El mismo producto con dos formas de
    nombrarse segun donde cayera en el PDF.

    La regla: se tira un titulo si **todas** sus palabras aparecen en el siguiente, ignorando el
    numero gramatical. Asi "TACOS" desaparece ante "CRUNCHY TACO SUPREME" y "QUESADILLAS" ante
    "QUESADILLA", pero "BURRITO BOWL" sobrevive ante "GUACAMOLE", que es justo el caso donde los dos
    niveles hacen falta para no confundir tres productos distintos.
    """
    def raiz(p):
        return p.lower().rstrip("s")

    fuera = []
    for i, t in enumerate(titulos):
        siguiente = titulos[i + 1] if i + 1 < len(titulos) else None
        if siguiente:
            palabras_sig = {raiz(p) for p in siguiente.split()}
            if all(raiz(p) in palabras_sig for p in t.split()):
                continue
        fuera.append(t)
    return fuera


NUMERO_VALIDO = re.compile(r"^<?\d+(?:[.,]\d+)?$")


def parse_num(token):
    """Convierte un numero de PDF espanol a float. Devuelve None si no es un numero.

    Se exige la forma completa con un regex en vez de dejarlo en manos de `float()`, porque `float()`
    acepta cosas que en una tabla nutricional no son numeros y que ademas desarman las comprobaciones
    de mas arriba:

    - `float("nan")` funciona, y luego **toda** comparacion con NaN es falsa, asi que
      `desvio > MAX_DESVIO_KCAL` y `min(macros) < 0` dejan de proteger: el filtro de coherencia se
      apagaria en silencio justo en la fila mas sospechosa.
    - `float("inf")`, `float("1e3")`, `float("+5")`, `float(",5")` y `float("4,")` tambien pasan, y
      ninguno es una cifra que aparezca en estas fichas.
    - Un `<` suelto cumplia `startswith("<")` y se contaba como una columna de valor cero, metiendo un
      numero fantasma que desplaza todos los demas. `kfc.pdf` ya trae `<0,1 <0,4`, asi que basta un
      espacio de mas en una futura version del PDF para provocarlo.
    """
    t = token.strip()
    if not NUMERO_VALIDO.match(t):
        return None
    # "<0,1" y "<1" significan "una traza": a efectos de macros es cero, y tratarlo como cero es
    # correcto porque la alternativa (descartar la fila) perderia productos enteros por una traza.
    if t.startswith("<"):
        return 0.0
    return float(t.replace(",", "."))


def numeros_de(linea):
    """Los numeros al final de la linea y el nombre que los precede.

    Devuelve (nombre, [numeros]). Antes de partir se pegan los decimales que el PDF separo con un
    espacio detras de la coma ("7, 5" -> "7,5"), que es un defecto real del PDF de Five Guys.
    """
    # El pegado de "7, 5" -> "7,5" es **ambiguo** y hay que tratarlo como tal: la misma forma tiene
    # "1, 2, 3", que son tres numeros y no uno. Pegar a ciegas producia "1,2,3", un token con dos
    # separadores decimales que `parse_num` rechaza, y la fila entera se quedaba sin numeros: al caer
    # por debajo del umbral de aviso desaparecia **sin pasar por el fichero de rechazos**.
    #
    # No se puede resolver la ambiguedad, asi que se hace lo unico defendible: se intenta el pegado y,
    # si produce algun token imposible, se descarta el pegado y se usa la linea tal cual. Peor caso,
    # un decimal partido cuenta como dos columnas y el recuento rechaza la fila **dejando constancia**.
    pegada = re.sub(r"(?<=\d),\s+(?=\d)", ",", linea)
    if any(tok.count(",") + tok.count(".") > 1 for tok in pegada.split()):
        pegada = linea
    tokens = pegada.split()
    # Las fichas marcan "no publicado" con un guion, y esos guiones van al final de la fila. Como el
    # barrido de numeros va de derecha a izquierda, un guion lo paraba en seco: la fila del `Pure con
    # Gravy` de KFC acaba en "- -" porque no declara la sal, y se perdia entera teniendo sus doce
    # primeros valores perfectos. Reconocer el marcador no es inventar un dato, es leer lo que dice.
    while tokens and tokens[-1] in ("-", "--", "—", "n/a", "N/A", "nd", "ND"):
        tokens.pop()
    numeros = []
    # Se recorre desde el final mientras los tokens sigan siendo numeros.
    i = len(tokens)
    while i > 0:
        v = parse_num(tokens[i - 1])
        if v is None:
            break
        numeros.insert(0, v)
        i -= 1
    return " ".join(tokens[:i]), numeros


def tiene_pinta_de_fila(linea, minimo=4):
    """true si [linea] lleva al menos [minimo] numeros en cualquier posicion.

    `numeros_de` solo recoge los numeros **del final**, que es lo correcto para separar el nombre de
    los datos, pero deja ciego al registro de descartes: la fila del `Pure con Gravy` de KFC acaba en
    "- -" porque su ficha no publica la sal, asi que el barrido desde el final no encuentra ningun
    numero, la fila se descarta y **no aparecia ni en el CSV ni en el fichero de rechazos**. El
    fichero prometia ser el inventario de todo lo excluido y no lo era.

    Con esto, cualquier linea que parezca datos deja constancia aunque no se pueda parsear.
    """
    return sum(1 for tok in linea.split() if parse_num(tok) is not None) >= minimo


def kcal_reconstruidas(prot, carbos, grasas, fibra=0.0):
    """kcal segun el Anexo XIV del Reglamento (UE) 1169/2011."""
    return prot * 4.0 + carbos * 4.0 + grasas * 9.0 + fibra * 2.0


class Extractor:
    """Acumula filas validas y motivos de rechazo, aplicando siempre las mismas comprobaciones."""

    def __init__(self):
        self.filas = []
        self.rechazos = []
        self.marcadas = 0
        self.exclusiones_usadas = set()

    def rechazar(self, marca, nombre, motivo):
        self.rechazos.append(f"[{marca}] {nombre or '(sin nombre)'}: {motivo}")

    def anadir(self, marca, nombre, peso_g, peso_derivado, kcal, prot, carbos, grasas,
               fuente, kcal_100_publicada=None, etiqueta="1 unidad", fibra=0.0, alias="",
               seccion="", kj=None):
        """Valida una fila y la acepta o la rechaza. Nunca corrige un numero."""
        nombre = limpiar_nombre(nombre)
        # La marca se muestra en su propio campo, asi que repetirla dentro del nombre es ruido:
        # Burger King rotula sus helados "Burger King Sandy Caramelo". Y no es solo cosmetico —
        # ese nombre contiene la consulta "burger king" entera, asi que al buscar la cadena los
        # cuatro helados ganaban por coincidencia de nombre y se colocaban por delante de todas
        # sus hamburguesas.
        if nombre.lower().startswith(marca.lower() + " "):
            nombre = nombre[len(marca) + 1:].strip()
        if not nombre:
            return self.rechazar(marca, nombre, "sin nombre legible")
        if any(v is None for v in (peso_g, kcal, prot, carbos, grasas)):
            return self.rechazar(marca, nombre, "falta algun valor")
        if kcal < MIN_KCAL_UNIDAD:
            return self.rechazar(marca, nombre, f"{kcal:g} kcal: no es comida que registrar")
        peso = int(round(peso_g))
        if not (MIN_PESO_G <= peso <= MAX_PESO_G):
            return self.rechazar(marca, nombre, f"peso de unidad imposible: {peso} g")
        if min(prot, carbos, grasas) < 0:
            return self.rechazar(marca, nombre, "macro negativo")
        # Una linea con dos productos pegados deja los numeros del primero dentro del nombre del
        # segundo. Los datos salen bien (son los del ultimo), pero el nombre es basura.
        #
        # El umbral son 4 numeros y no 1, porque hay nombres legitimos cargados de cifras: el "Menu
        # Bucket para 2 6 tiras CR y 4 alitas" de KFC lleva tres. La separacion es limpia porque lo
        # que se cuela no lleva "algunos" numeros, lleva una fila de datos entera: los casos reales
        # tienen nueve o diez frente a los tres del nombre mas cargado.
        if sum(1 for tok in nombre.split() if parse_num(tok) is not None) > 4:
            return self.rechazar(marca, nombre,
                                 "el nombre lleva numeros dentro: dos productos en una linea")
        if len(nombre.split()) == 1 and nombre.islower():
            return self.rechazar(marca, nombre, "nombre suelto en minusculas: fragmento de otra fila")
        # El servidor rechaza los nombres de mas de 120 caracteres (MAX_NAME_LENGTH en
        # NutritionRoutes.kt), asi que un producto con un nombre mas largo se puede buscar y
        # seleccionar pero **no se puede guardar**: el usuario pulsa "Anadir" y recibe un error
        # generico sin explicacion. Mejor no ofrecerlo.
        motivo_excluido = EXCLUSIONES.get((marca, nombre))
        if motivo_excluido:
            self.exclusiones_usadas.add((marca, nombre))
            return self.rechazar(marca, nombre, f"retirada a mano: {motivo_excluido}")
        if len(nombre) > MAX_NOMBRE:
            return self.rechazar(
                marca, nombre[:60] + "...",
                f"nombre de {len(nombre)} caracteres: el servidor no deja guardar mas de "
                f"{MAX_NOMBRE}, asi que seria un producto imposible de registrar"
            )

        esperadas = kcal_reconstruidas(prot, carbos, grasas, fibra)
        desvio = abs(esperadas - kcal) / kcal
        if desvio > MAX_DESVIO_KCAL:
            return self.rechazar(
                marca, nombre,
                f"las kcal no cuadran con los macros: declara {kcal:g}, "
                f"reconstruyen {esperadas:.0f} ({desvio:.0%} de desvio)"
            )
        aviso = ""
        # Hace falta que el desvio sea grande **en porcentaje y en valor absoluto**. Doce de los 48
        # avisos de la primera version eran puro redondeo sobre bases minusculas: una salsa que
        # declara 7 kcal y reconstruye 8 salia marcada con un 14 % de desvio sin que eso signifique
        # nada. Marcar ruido devalua la marca de los casos que si importan.
        if desvio > TOLERANCIA_KCAL and abs(esperadas - kcal) >= MIN_DIFERENCIA_KCAL:
            aviso = (f"kcal declaradas {kcal:g}, los macros reconstruyen {esperadas:.0f} "
                     f"({desvio:.0%}); incoherencia de la ficha oficial, no del volcado")
            self.marcadas += 1

        self.filas.append({
            "marca": marca,
            "nombre": nombre,
            "etiqueta_racion": etiqueta,
            "peso_g": peso,
            "peso_derivado": "si" if peso_derivado else "no",
            "kcal": round(kcal, 1),
            "proteinas": round(prot, 1),
            "carbos": round(carbos, 1),
            "grasas": round(grasas, 1),
            "fibra": round(fibra, 1),
            "kj": "" if kj is None else round(kj, 1),
            "kcal_100_publicada": "" if kcal_100_publicada is None else round(kcal_100_publicada, 1),
            "fuente": fuente,
            "alias": ";".join(dict.fromkeys(
                ([alias] if alias else []) + alias_por_tipo(nombre))),
            "aviso": aviso,
            "_seccion": seccion,
        })


# ─────────────────────────────────────────────────────────────────────────────────────────────────
#  Filas que se retiran a mano, cada una con su prueba
#
#  Todo lo demas de este fichero decide por reglas, que es lo correcto porque sobrevive a la
#  siguiente version del PDF. Estas no se pueden: son filas donde la ficha oficial esta mal de una
#  forma que **ninguna comprobacion estructural puede ver**, porque el dato es internamente
#  coherente y solo se delata con conocimiento del alimento.
#
#  Son exclusiones, no correcciones: no se reescribe ningun numero de la cadena. Y van aqui, a la
#  vista y con su motivo, en lugar de escondidas en la logica. Si una clave deja de casar —porque el
#  producto se renombro o la cadena arreglo su ficha— el script **falla**, para que nadie herede una
#  exclusion que ya no se aplica a nada.
# ─────────────────────────────────────────────────────────────────────────────────────────────────
EXCLUSIONES = {
    ("Five Guys", "Trozos de galleta Oreo"):
        "la linea del PDF trae los dos bloques de columnas invertidos respecto a todas las demas "
        "del documento: declara 472 kcal por racion y 113 por 100 g, cuando es al reves. 113 "
        "kcal/100 g es imposible para galleta seca (la Biscoff de la linea de arriba da 484) y 418 "
        "g de trocitos no caben en un batido. Contrastado con la hoja nutricional europea de Five "
        "Guys, que da 120 kcal por racion. Las dos lecturas son internamente coherentes, asi que "
        "ni Atwater ni el cruce del kJ pueden distinguirlas",

    ("Burger King", "Whopper Naruto"):
        "320 g con 75,4 g de azucar y 8,2 g de proteina: son los macros de un helado, no de una "
        "hamburguesa, y son exactamente el doble de los del King Fusion Naruto. Los numeros de la "
        "colaboracion Naruto estan cruzados en la ficha de origen",

    ("Burger King", "Carne Vegetal"):
        "38 g con 17,2 g de proteina son 45 g de proteina por 100 g, imposible en cualquier "
        "alimento que no sea un aislado. Su equivalente de la misma ficha, Carne Whopper Vegetal, "
        "pesa 88 g: el peso de esta fila esta mal",

    ("KFC", "5 Aros de cebolla"):
        "15 g para cinco aros de cebolla rebozados, es decir 3 g por aro. La columna de racion de "
        "esta fila es la decima parte de la real, el mismo defecto que las bebidas de esta ficha",
}

# Las bebidas de KFC comparten un defecto de la ficha: la columna de racion esta dividida por diez,
# asi que una Pepsi grande de 500 ml sale a 50 g y 14 kcal. Se verifico que el error nace en la
# fuente y no en el volcado (FatSecret ES, que copia su ficha, publica las mismas 7 kcal). Un
# refresco a la decima parte de sus calorias es peor que no tenerlo: el usuario no sospecha nada.
for _bebida in ("Pepsi regular Grande", "Pepsi regular mediana", "Pepsi regular pequeña",
                "Kas naranja grande", "Kas naranja mediana", "Kas naranja pequeña",
                "Lipton grande", "Lipton mediano", "Lipton pequeño"):
    EXCLUSIONES[("KFC", _bebida)] = (
        "la columna de racion de esta fila es la decima parte del vaso real (sale a 20-50 g), asi "
        "que las kcal quedan divididas por diez. Error de la ficha de KFC, confirmado contra "
        "terceros que la copian"
    )

# Las bebidas de Taco Bell no publican racion: su columna PORCION trae un 100, que es la base por
# 100 ml de las demas columnas. Entrarian etiquetadas como "1 unidad" valiendo 100 ml, de modo que
# apuntarse un refresco infraestimaria por un factor de 4-5.
for _bebida in ("Bebidas Coca Cola Normal", "Aquarius", "Nestea",
                "Red Bull Normal", "Red Bull Sandía", "Red Bull Albaricoque"):
    EXCLUSIONES[("Taco Bell", _bebida)] = (
        "la ficha no publica racion para las bebidas: su columna PORCION trae 100, que es la base "
        "por 100 ml. Entraria como '1 unidad' valiendo un decilitro"
    )


def trozos_de_pagina(pagina, columnas):
    """Las lineas de una pagina, partiendo las que traen **dos productos pegados**.

    Cuando dos variantes caben en el ancho, el PDF de Taco Bell las pone en la misma linea:

        CHICKEN BURRITO Pollo Crujiente 256 141 595 3,9 0,7 15,2 1,6 11,2 1,2 Veggie 237 152 640 ...

    Como el barrido de numeros va de derecha a izquierda, se quedaba con la segunda variante y metia
    los numeros de la primera dentro del nombre. Se perdian **los dos** productos de cada linea de
    estas: ocho en total, todos con datos buenos.

    El corte se hace donde empieza un numero seguido de exactamente [columnas] numeros mas y luego
    algo que no es un numero: ahi acaba un producto y empieza el nombre del siguiente. Si la
    particion sale mal, cada trozo se enfrenta igual al recuento de columnas y se rechaza dejando
    constancia, asi que no puede colar datos torcidos.
    """
    for linea in pagina.split("\n"):
        l = linea.strip()
        if not l:
            continue
        tokens = l.split()
        valores = [parse_num(t) is not None for t in tokens]
        if sum(valores) < columnas * 2:
            yield l
            continue
        # Se busca el primer bloque de exactamente `columnas` numeros seguido de un no-numero.
        corte = None
        i = 0
        while i < len(tokens):
            if valores[i]:
                j = i
                while j < len(tokens) and valores[j]:
                    j += 1
                if j - i == columnas and j < len(tokens):
                    corte = j
                    break
                i = j
            else:
                i += 1
        if corte:
            yield " ".join(tokens[:corte])
            yield from trozos_de_pagina(" ".join(tokens[corte:]), columnas)
        else:
            yield l


# ─────────────────────────────────────────────────────────────────────────────────────────────────
#  Alias por tipo de producto
#
#  Los nombres comerciales no son como se busca. Medido sobre la tabla: "hamburguesa" solo encontraba
#  diez productos de 658, porque el Whopper, el Big Mac, el Cheeseburger y el McExtreme **no llevan
#  esa palabra en el nombre**. Quien busca "hamburguesa" espera ver las de las cinco cadenas.
#
#  Esto es curacion de sinonimos de busqueda, no datos: no toca ni un numero. Se aplica solo cuando
#  el termino no esta ya en el nombre, para no duplicar.
#
#  Las claves son deliberadamente especificas ("mccrispy" y no "crispy") porque un fragmento suelto
#  arrastra lo que no debe: "crispy" a secas convertiria la "Cebolla Crispy" de Burger King en pollo.
# ─────────────────────────────────────────────────────────────────────────────────────────────────
ALIAS_POR_TIPO = {
    "hamburguesa": ("burger", "whopper", "cheeseburger", "mcextreme", "stacker", "big king",
                    "big mac", "cuarto de libra", "mcroyal", "mccrispy", "mcpollo", "mcfish",
                    "cbk", "cbo", "steakhouse", "cheddar wave", "hamburguesa"),
    "pollo": ("nuggets", "alitas", "mcnuggets", "mccrispy", "mcpollo", "chicken", "krispper",
              "tiras de pechuga", "pollo"),
    "patatas fritas": ("patatas", "fries", "aros de cebolla"),
    "helado": ("mcflurry", "sundae", "cono", "helado"),
    "batido": ("shake", "batido"),
    "refresco": ("coca cola", "pepsi", "fanta", "sprite", "aquarius", "nestea", "refresco"),
    "ensalada": ("ensalada", "salad"),
    "cafe": ("latte", "capuccino", "cappuccino", "espresso", "americano", "cafe"),
    "wrap": ("wrap", "mcwrap"),
    "burrito": ("burrito", "quesarito"),
    "taco": ("taco", "chalupa"),
    "pizza": ("pizza",),
    "perrito caliente": ("perrito", "hot dog"),
}


def alias_por_tipo(nombre):
    """Sinonimos de busqueda que le corresponden a [nombre] por el tipo de producto que es."""
    n = _sin_acentos(nombre)
    return [termino for termino, pistas in ALIAS_POR_TIPO.items()
            if termino not in n and any(p in n for p in pistas)]


def paginas(ruta):
    return [p.extract_text() or "" for p in PdfReader(ruta).pages]


# ─────────────────────────────────────────────────────────────────────────────────────────────────
#  Burger King
#
#  El mejor de los cuatro: publica el peso de la racion y da los valores **por racion**, que es
#  exactamente lo que necesita la app, sin derivar nada.
#
#  Columnas: Peso(g) kJ kcal Grasas Saturadas HC Azucares Fibra Proteinas Sal Sodio(mg)  -> 11
# ─────────────────────────────────────────────────────────────────────────────────────────────────
def extraer_burger_king(ruta, ex, fuente):
    for pagina in paginas(ruta):
        pendiente = None
        for linea in pagina.split("\n"):
            nombre, nums = numeros_de(linea)
            if len(nums) != 11 or not nombre:
                # Un nombre partido en dos lineas se guarda para la siguiente fila de datos. Es la
                # unica forma de recuperar el castellano de "King Fries Queso + Bacon + Cebolla
                # Crujiente", cuyos numeros van detras del nombre en ingles.
                if not nums and not tiene_pinta_de_fila(linea) and es_nombre_continuado(linea):
                    pendiente = limpiar_nombre(linea)
                elif tiene_pinta_de_fila(linea):
                    ex.rechazar("Burger King", nombre or linea.strip()[:50],
                                f"se esperaban 11 columnas al final de la linea y salieron "
                                f"{len(nums)}")
                    pendiente = None
                continue
            peso, kj, kcal, grasas, _sat, carbos, _az, fibra, prot, _sal, _sodio = nums
            ex.anadir("Burger King", pendiente or nombre, peso, False, kcal, prot, carbos, grasas,
                      fuente, fibra=fibra, kj=kj)
            pendiente = None


# ─────────────────────────────────────────────────────────────────────────────────────────────────
#  KFC
#
#  Da cada nutriente dos veces, "100g" y "Porcion", en 7 pares. El peso de la racion no se publica,
#  pero sale de dividir cualquiera de los pares — y que los cuatro macros den el mismo peso es en si
#  una comprobacion de que las columnas estan bien leidas, asi que se exige.
#
#  Pares: Energia Proteinas Grasas AGS Hidratos Azucares Sal  -> 14 numeros
# ─────────────────────────────────────────────────────────────────────────────────────────────────
def extraer_kfc(ruta, ex, fuente):
    for pagina in paginas(ruta):
        for linea in pagina.split("\n"):
            nombre, nums = numeros_de(linea)
            # Se admiten 12 columnas ademas de 14: la ultima pareja es la sal, que no se importa, y
            # hay fichas que no la publican (el `Pure con Gravy`). Las cuatro parejas que si se usan
            # —energia, proteina, grasa e hidratos— estan en las mismas posiciones en los dos casos,
            # asi que no hay nada que adivinar. Rechazar la fila por una columna que no se usa era
            # perder un alimento real por nada.
            if len(nums) == 12:
                nums = nums + [0.0, 0.0]
            if len(nums) != 14 or not nombre:
                if tiene_pinta_de_fila(linea):
                    ex.rechazar("KFC", nombre or linea.strip()[:50],
                                f"se esperaban 14 columnas al final de la linea y salieron "
                                f"{len(nums)}")
                continue
            (kcal100, kcalU, prot100, protU, gra100, graU,
             _ags100, _agsU, car100, carU, _az100, _azU, _sal100, _salU) = nums

            # El peso sale de cada par por separado; se exige que coincidan. Un desacuerdo significa
            # columnas mal leidas, y entonces no hay peso fiable que usar.
            pesos = []
            for por100, porracion in ((kcal100, kcalU), (prot100, protU),
                                      (gra100, graU), (car100, carU)):
                if por100 > 0.5 and porracion > 0:
                    pesos.append(porracion / por100 * 100.0)
            if not pesos:
                ex.rechazar("KFC", nombre, "no se puede derivar el peso de la racion")
                continue
            if (max(pesos) - min(pesos)) / max(pesos) > 0.05:
                ex.rechazar("KFC", nombre,
                            "el peso derivado no coincide entre nutrientes "
                            f"({', '.join(f'{p:.0f} g' for p in pesos)}): columnas mal leidas")
                continue
            peso = sum(pesos) / len(pesos)
            # KFC abrevia la receta en el nombre: "CR" es crujiente y "OR" original. Nadie busca
            # "tiras de pechuga CR", asi que el nombre desplegado entra como alias.
            alias = ""
            limpio = limpiar_nombre(nombre)
            if re.search(r"\bCR\b", limpio):
                alias = re.sub(r"\bCR\b", "crujiente", limpio)
            elif re.search(r"\bOR\b", limpio):
                alias = re.sub(r"\bOR\b", "original", limpio)
            ex.anadir("KFC", nombre, peso, True, kcalU, protU, carU, graU,
                      fuente, kcal_100_publicada=kcal100, alias=alias)


# ─────────────────────────────────────────────────────────────────────────────────────────────────
#  Taco Bell
#
#  Publica el peso de la racion y los valores **por 100 g**, asi que los de la unidad se calculan.
#  Los productos vienen agrupados: un titulo en mayusculas ("CRUNCHY TACO SUPREME") y debajo las
#  variantes ("Carne picada", "Pollo Picante"). El nombre final junta los dos, que es como se
#  reconoce el producto en la carta.
#
#  Columnas: Porcion(g) kcal kJ Grasas Saturadas HC Azucares Proteinas Sal  -> 9
# ─────────────────────────────────────────────────────────────────────────────────────────────────
def extraer_taco_bell(ruta, ex, fuente):
    # La carta tiene **dos niveles** de titulo, no uno, y eso no es un detalle: "GUACAMOLE" y
    # "MEXICAN" aparecen tres veces cada uno, debajo de "BURRITO BOWL", "BEEF SQUARE" y "BEEF STAR".
    # Quedarse solo con el ultimo titulo hacia que tres productos distintos se llamaran igual, y el
    # deduplicador se comia dos de los tres: no se perdian datos, se **atribuian al producto
    # equivocado**, que es mucho peor. Por eso se acumulan los titulos consecutivos.
    titulos = []
    tras_datos = False
    for pagina in paginas(ruta):
        for l in trozos_de_pagina(pagina, 9):
            nombre, nums = numeros_de(l)
            es_titulo = (len(nums) < 9 and l.isupper()
                         and "VALOR" not in l and "NUTRITIONAL" not in l)
            if es_titulo:
                # Un titulo detras de una fila de datos empieza un producto nuevo: se vacia lo
                # acumulado. Dos titulos seguidos son los dos niveles del mismo producto.
                if tras_datos:
                    titulos = []
                    tras_datos = False
                titulos.append(limpiar_nombre(l.title()))
                continue
            if not nums:
                continue
            if len(nums) != 9 or not nombre:
                if tiene_pinta_de_fila(l):
                    ex.rechazar("Taco Bell", f"{' '.join(titulos)} {nombre}".strip() or l[:50],
                                f"se esperaban 9 columnas y salieron {len(nums)} "
                                "(suele ser una linea con dos productos pegados)")
                continue

            # Cuando una categoria tiene UNA sola variante, el PDF pone el titulo y su fila de datos
            # en la misma linea: "NACHOS FIRE Nachos Fire 198 196 826 ...". Esa linea es mixta, asi
            # que no pasa por `es_titulo` y entraba por el camino de datos **arrastrando los titulos
            # del producto anterior**: el Nachos Fire acababa archivado bajo "Nachos Bell Grandes",
            # que es otro producto. Nueve filas asi.
            #
            # Se reconoce porque el nombre empieza por dos o mas palabras en mayusculas seguidas del
            # mismo texto en capitalizacion normal. Esas mayusculas SON el titulo de su categoria, de
            # modo que reemplazan lo acumulado en vez de sumarse.
            propio = re.match(r"^((?:[0-9A-ZÁÉÍÓÚÑÜ&.!·\-]+\s+){1,6})(?=\S)", nombre)
            if propio:
                mayusculas = propio.group(1).split()
                resto = nombre[propio.end():].strip()
                # Vale con UNA palabra en mayusculas si el resto la repite ("AQUARIUS Aquarius"), que
                # es la firma inequivoca del titulo pegado a su fila. Con dos o mas no hace falta el
                # eco ("CHICKEN NACHOS 6 uds"). Exigir siempre dos dejaba fuera las bebidas, y
                # aceptar una sin eco abriria la puerta a confundir un acronimo del nombre real con
                # un titulo.
                tartamudea = resto.lower().startswith(" ".join(mayusculas).lower())
                if len(mayusculas) >= 2 or tartamudea:
                    titulos = [limpiar_nombre(propio.group(1).title())]
                    nombre = resto
                    tras_datos = False

            tras_datos = True
            # El nombre del producto entra en el plegado junto con los titulos: asi "CHOCOBALL" +
            # "Chocoball" se colapsa en uno, que antes no pasaba porque cada titulo solo se comparaba
            # con el titulo siguiente y nunca con el nombre final.
            seccion = " ".join(quitar_titulo_redundante(titulos + [nombre])[:-1])
            peso, kcal100, kj100, gra100, _sat, car100, _az, prot100, _sal = nums
            if peso <= 0:
                ex.rechazar("Taco Bell", nombre, "sin peso de racion")
                continue
            f = peso / 100.0
            completo = unir_seccion_y_nombre(seccion, nombre)
            ex.anadir("Taco Bell", completo, peso, False,
                      kcal100 * f, prot100 * f, car100 * f, gra100 * f,
                      fuente, kcal_100_publicada=kcal100, kj=kj100 * f)


# ─────────────────────────────────────────────────────────────────────────────────────────────────
#  Five Guys
#
#  Dos bloques de 9 columnas: primero por racion, despues por 100 g. No publica el peso, que sale de
#  dividir los dos bloques.
#
#  Cada bloque: kJ kcal Grasas Saturadas HC Azucares Fibra Proteinas Sal  -> 18 numeros
# ─────────────────────────────────────────────────────────────────────────────────────────────────
def extraer_five_guys(ruta, ex, fuente):
    for pagina in paginas(ruta):
        if "INFORMACI" not in pagina.upper():
            continue   # las paginas de alergenos no traen numeros nutricionales
        seccion = ""
        pendientes = []
        for linea in pagina.split("\n"):
            nombre, nums = numeros_de(linea)
            l = linea.strip()
            if not nums and len(l) > 2:
                # Una cabecera se reconoce por empezar con dos o mas palabras en mayusculas, no por
                # estar entera en mayusculas: "BATIDOS + (MIX-INS) - La cantidad individual de cada
                # ingrediente puede variar..." lleva la nota al pie pegada en minusculas, asi que no
                # pasaba por `isupper()`, se tomaba por nombre de producto y ademas dejaba vigente la
                # seccion anterior — por eso la "Fresa" del batido acabo archivada como topping.
                encabeza = re.match(r"^((?:[0-9A-ZÁÉÍÓÚÑÜ&+()./\-]+\s+){1,}[0-9A-ZÁÉÍÓÚÑÜ&+()./\-]+)",
                                    l)
                if l.isupper() or (encabeza and len(encabeza.group(1).split()) >= 2):
                    # "Perrito de vacuno" aparece dos veces: la salchicha sola bajo CARNE y el
                    # perrito terminado bajo HOT DOGS. Son dos productos distintos con el mismo
                    # nombre, asi que se guarda la seccion para distinguirlos cuando choquen.
                    bruta = limpiar_nombre((encabeza.group(1) if not l.isupper() else l).title())
                    # Las secciones de Five Guys son descriptivas y larguisimas ("PATATAS COCINADAS
                    # EN ACEITE DE CACAHUETE"), y anteponerlas tal cual daba "Patatas Cocinadas En
                    # Aceite De Cacahuete Grandes". Con mas de dos palabras se queda la primera, que
                    # es la que identifica: "Patatas Grandes", "Batidos Fresa".
                    palabras = bruta.split()
                    seccion = palabras[0] if len(palabras) > 2 else bruta
                    pendientes = []
                elif not tiene_pinta_de_fila(l) and es_nombre_continuado(l, permitir_coma_final=True):
                    # Nombre partido en dos lineas, con los numeros en la segunda:
                    #   "Sandwich de salchicha, huevo y "
                    #   "queso* 3235 775 47 ..."
                    # Aqui hay que CONCATENAR, no sustituir como en Burger King, porque ninguna de
                    # las dos mitades es el nombre completo por si sola.
                    #
                    # El filtro de forma de `es_nombre_continuado` **faltaba aqui** aunque si estaba
                    # en Burger King, y por eso la nota al pie de la cabecera de seccion ("BATIDOS +
                    # (MIX-INS) - La cantidad individual de cada ingrediente puede variar...") se
                    # pegaba como nombre: 163 caracteres, por encima del limite de 120 del servidor,
                    # de modo que el producto se podia buscar y seleccionar pero NO guardar.
                    pendientes.append(limpiar_nombre(l))
                else:
                    pendientes = []
                continue
            # Se admite que la linea de datos no traiga nombre **si hay uno acumulado**: es el caso
            # del `Wrap de lechuga`, cuyo nombre queda tres lineas por encima de sus numeros.
            if len(nums) != 18 or (not nombre and not pendientes):
                if tiene_pinta_de_fila(linea):
                    ex.rechazar("Five Guys",
                                " ".join(pendientes + [nombre]).strip() or linea.strip()[:50],
                                f"se esperaban 18 columnas al final de la linea y salieron "
                                f"{len(nums)}")
                pendientes = []
                continue
            # Dos formas distintas de nombre partido, y confundirlas estropea el nombre:
            #
            #  A) El nombre se corta y los numeros van en la segunda mitad:
            #       "Sandwich de salchicha, huevo y "  +  "queso* 3235 775 ..."
            #     Aqui hay que CONCATENAR, porque ninguna mitad es el nombre completo.
            #
            #  B) El nombre esta solo en su linea, debajo van sus ingredientes y los numeros llegan
            #     en una linea SIN nombre:
            #       "Wrap de lechuga" / "Carne, Tomate, Pepinillos," / ... / "1030 246 14 ..."
            #     Aqui el nombre es la PRIMERA linea acumulada y lo demas es la lista de
            #     ingredientes, que no es parte del nombre. Antes esta fila se perdia entera: la
            #     linea de datos no traia nombre y se descartaba sin mas, y encima era la unica
            #     hamburguesa sin pan de la carta, justo la que le interesa a quien cuenta macros.
            nombre = (pendientes[0] if pendientes else "") if not nombre                 else " ".join(pendientes[-1:] + [limpiar_nombre(nombre)]).strip()
            pendientes = []
            # Las patatas se llaman "Mini", "Pequenas", "Medianas" y "Grandes" en su ficha, y los
            # ingredientes de batido "Fresa", "Platano", "Chocolate". Sin su seccion son
            # inidentificables en una lista de resultados ("Grandes - 1509 kcal") e inencontrables
            # ("patatas five guys" no devuelve nada). Y dos de ellos, "Huevo" y "Chocolate",
            # adelantaban al alimento generico en el buscador por coincidencia exacta, que es justo
            # lo que RESTAURANT_BOOST promete que no pasa.
            #
            # Tambien son un peligro de identidad: la "Fresa" y el "Platano" de Five Guys son los
            # siropes del batido, no la fruta (144 y 215 kcal/100 g frente a 32 y 89 de la fruta).
            if seccion and len(nombre.split()) <= 2:
                nombre = unir_seccion_y_nombre(seccion, nombre)
            (kjU, kcalU, graU, _satU, carU, _azU, fibU, protU, _salU,
             _kj100, kcal100, _gra100, _sat100, _car100, _az100, _fib100, _prot100, _sal100) = nums
            if kcal100 <= 0:
                ex.rechazar("Five Guys", nombre, "sin kcal/100 g con las que derivar el peso")
                continue
            peso = kcalU / kcal100 * 100.0
            ex.anadir("Five Guys", nombre, peso, True, kcalU, protU, carU, graU,
                      fuente, kcal_100_publicada=kcal100, fibra=fibU, seccion=seccion, kj=kjU)


# ─────────────────────────────────────────────────────────────────────────────────────────────────
#  McDonald's
#
#  La unica de las cinco que **no publica ningun documento descargable**: su informacion nutricional
#  vive solo en la web, una pagina por producto. Y su web responde 403 a cualquier peticion
#  automatica, asi que no hay forma de leerla desde aqui.
#
#  Tampoco por su CMS: las fichas se sirven desde Prismic, cuya API esta en otro dominio
#  (`mcdonalds.cdn.prismic.io`), pero pedir el catalogo entero devuelve `Invalid access token`. Entre
#  el 403, la proteccion antibots y la API con credencial, la postura de la casa es bastante clara, y
#  rebuscar su token en el HTML para vaciarles el catalogo seria saltarse un control de acceso.
#
#  Asi que la via es la honesta y la aburrida: una persona navega su web, guarda con Ctrl+S las
#  fichas de los productos que le interesan, y esto las lee. Cada ficha guardada trae **sus propios
#  datos completos** en el bloque JSON que Nuxt deja incrustado, con el mismo par de bloques que
#  publican KFC y Five Guys —por racion y por 100 g—, de modo que el peso sale por division.
#
#  Se le pasa un DIRECTORIO con las fichas guardadas, o una sola.
# ─────────────────────────────────────────────────────────────────────────────────────────────────
def _resolver_devalue(datos):
    """Deja accesible el formato plano de Nuxt, donde cada entero es un indice a otro elemento.

    La resolucion es de **un solo paso**: una vez desreferenciado, lo que sale es el valor. Seguir
    resolviendo numeros lleva a perseguir fechas y cadenas sueltas, porque los numeros reales viven
    en la misma lista que los indices.
    """
    def res(i, prof=0):
        if prof > 6:
            return None
        v = datos[i] if isinstance(i, int) and 0 <= i < len(datos) else i
        if isinstance(v, dict):
            return {k: res(x, prof + 1) for k, x in v.items()}
        if isinstance(v, list):
            return [res(x, prof + 1) for x in v]
        return v
    return res


def _fichas_de_mcdonalds(ruta):
    """Produce pares (etiqueta, payload_json) desde lo que haya en [ruta].

    Admite dos formas de recoger las fichas, porque las dos son razonables:

    - Un **directorio con paginas guardadas** (Ctrl+S, "solo HTML"), una por producto. Comodo para
      dos o tres productos, insufrible para treinta.
    - Un **fichero .json empaquetado**, que es lo que produce el pegote de consola documentado en
      `doc/CONTINUAR.md`: una lista de `{url, data}` con el bloque JSON de cada ficha. El navegador
      de una persona si puede leer esas paginas; un programa no, porque el servidor le devuelve 403.
    """
    if os.path.isdir(ruta):
        ficheros = [os.path.join(ruta, f) for f in sorted(os.listdir(ruta))
                    if f.lower().endswith((".htm", ".html", ".json"))]
    else:
        ficheros = [ruta]

    for fichero in ficheros:
        if fichero.lower().endswith(".json"):
            # Un paquete por categoria, de los que produce `tools/mcdonalds-consola.js`. Normalmente
            # hay varios, uno por seccion de la carta, y los productos se repiten entre ellos porque
            # las categorias comparten enlaces; el deduplicador por nombre se encarga.
            for entrada in json.load(open(fichero, encoding="utf-8")):
                etiqueta = entrada.get("url", "?").split("/productos/")[-1]
                yield etiqueta, entrada.get("data")
        else:
            html = open(fichero, encoding="utf-8", errors="replace").read()
            bloque = re.search(r'<script type="application/json"[^>]*>(.*?)</script>', html, re.S)
            yield os.path.basename(fichero), (bloque.group(1) if bloque else None)


def extraer_mcdonalds(ruta, ex, fuente):
    vistos = 0
    for corto, crudo in _fichas_de_mcdonalds(ruta):
        vistos += 1
        if not crudo:
            ex.rechazar("McDonald's", corto, "no trae el bloque de datos; si es una pagina "
                                             "guardada, ¿se eligio 'solo HTML'?")
            continue
        try:
            datos = json.loads(crudo)
        except json.JSONDecodeError as e:
            ex.rechazar("McDonald's", corto, f"el bloque de datos no es JSON valido ({e})")
            continue
        res = _resolver_devalue(datos)
        ficha = next((v for v in datos
                      if isinstance(v, dict) and "porcion_valor_energetico_kcal" in v), None)
        if ficha is None:
            ex.rechazar("McDonald's", corto, "no lleva tabla nutricional "
                                             "(¿es una categoria y no un producto?)")
            continue

        def campo(clave):
            v = res(ficha[clave], 5) if clave in ficha else None
            return v if isinstance(v, (int, float)) else None

        nombre = res(ficha.get("title"), 5) or res(ficha.get("listing_title"), 5) or corto
        kcal_u = campo("porcion_valor_energetico_kcal")
        kcal_100 = campo("100g_valor_energetico_kcal")
        if not kcal_u or not kcal_100:
            ex.rechazar("McDonald's", str(nombre),
                        "la ficha no publica la energia por racion y por 100 g a la vez, "
                        "asi que no hay forma de derivar el peso")
            continue

        # McDonald's publica los dos bloques, igual que KFC, asi que el peso se puede derivar de
        # CADA nutriente por separado y los cuatro tienen que dar lo mismo. Es la comprobacion que
        # caza un valor suelto mal puesto, y hace falta: el `Cuarto de Libra Doble` declara 85 g de
        # hidratos por racion cuando sus propios 13 g/100 g sobre 293 g dan 38. Con 38 la
        # reconstruccion energetica cuadra (761 frente a 758 declaradas) y con 85 se dispara a 949.
        # La proteina y la grasa de esa misma fila si cuadran, asi que el fallo es de un numero
        # concreto de la ficha, no de la fila entera.
        peso_desde = {}
        for etiqueta, por_racion, por_100 in (
            ("energia", kcal_u, kcal_100),
            ("proteinas", campo("porcion_proteinas"), campo("100g_proteinas")),
            ("hidratos", campo("porcion_hidratos_de_carbono"), campo("100g_hidratos_de_carbono")),
            ("grasas", campo("porcion_grasas"), campo("100g_grasas")),
        ):
            # Hace falta que los DOS valores sean grandes para que la comparacion signifique algo.
            # La ficha redondea al entero, asi que un espresso de 24 g con 1 g de proteina por 100 g
            # da un peso derivado de 100 g y una discrepancia del 300 % que es solo redondeo. Por
            # debajo de 3 g el dato no tiene resolucion suficiente para desmentir a nadie. Y el
            # margen es del 20 % por lo mismo: el `McRoyal Deluxe` discrepaba un 16 % en hidratos
            # mientras su reconstruccion energetica cuadraba al −6 %, o sea redondeo y no error.
            if por_racion and por_100 and min(por_racion, por_100) >= 3.0:
                peso_desde[etiqueta] = por_racion / por_100 * 100.0
        peso = kcal_u / kcal_100 * 100.0
        discordantes = [f"{k} dice {v:.0f} g" for k, v in peso_desde.items()
                        if abs(v - peso) / peso > 0.20]
        if discordantes:
            ex.rechazar("McDonald's", str(nombre),
                        f"los valores por racion y por 100 g no son el mismo producto: con "
                        f"{peso:.0f} g de racion, " + ", ".join(discordantes))
            continue
        ex.anadir(
            "McDonald's", str(nombre), peso, True, kcal_u,
            campo("porcion_proteinas") or 0.0,
            campo("porcion_hidratos_de_carbono") or 0.0,
            campo("porcion_grasas") or 0.0,
            fuente, kcal_100_publicada=kcal_100, fibra=campo("porcion_fibra") or 0.0,
        )
    if not vistos:
        print(f"    (no hay fichas de McDonald's en {ruta})")


CADENAS = [
    ("Burger King", extraer_burger_king,
     "Burger King España, información nutricional oficial (actualizada 15/12/2025), "
     "consultada 2026-11-29"),
    ("KFC", extraer_kfc,
     "KFC España, contenido nutricional oficial (última actualización 03/11/2026), "
     "consultado 2026-11-29"),
    ("Taco Bell", extraer_taco_bell,
     "Taco Bell España, valores nutricionales oficiales, consultados 2026-11-29"),
    ("McDonald's", extraer_mcdonalds,
     "McDonald's España, ficha oficial de producto en mcdonalds.es, consultada 2026-11-29"),
    ("Five Guys", extraer_five_guys,
     "Five Guys España, información nutricional oficial (FGES_20260928), consultada 2026-11-29"),
]

# `fibra` y `kj` viajan al CSV aunque la app no los use todavia. No es por completismo: eran los
# dos datos que el extractor usaba para decidir y luego **tiraba**, de modo que ni el generador ni
# ningun test de Kotlin podian volver a comprobar la coherencia energetica al otro lado de la
# frontera CSV->Kotlin. Con ellos, la comprobacion central del extractor se puede repetir donde
# importa. El kJ es, ademas, el unico dato independiente de los macros que publican estas fichas.
CAMPOS = ["marca", "nombre", "etiqueta_racion", "peso_g", "peso_derivado", "kcal",
          "proteinas", "carbos", "grasas", "fibra", "kj", "kcal_100_publicada",
          "fuente", "alias", "aviso"]


# ─────────────────────────────────────────────────────────────────────────────────────────────────
#  Comprobaciones ENTRE filas
#
#  Las de `anadir` comparan cada fila **consigo misma**, y por eso son estructuralmente ciegas al
#  peor tipo de error: el que es aritmeticamente correcto pero pertenece a otro producto. Cinco casos
#  confirmados en estos cuatro PDF, todos con los macros cuadrando al 0,3 %:
#
#  - `Crispy Sasuke` de Burger King tiene los 11 numeros **identicos** a `King Fusion Naruto`: un
#    sandwich de pollo con 37,7 g de azucar. Copia-pega en su ficha.
#  - `Nuggets Vegetales (x24)` declara 972 kcal con 432 g, menos que las 1080 del (x20) con 360 g.
#  - `King Nuggets (x5)` pesa 72 g cuando la serie va a 18 g por pieza (x3=54, x6=108, x9=162).
#  - `Mini Sundae Chocolate Blanco` de KFC copia la fila del Sundae normal: 145 g en vez de 88.
#  - `Cheddar Wave Carne (2 Carnes)` declara 821 kcal frente a las 923 de la version de una carne.
#
#  Lo que los delata no es la fila, son sus hermanas. Y el kJ, que estas fichas publican y que es el
#  **unico dato independiente de los macros** que traen: el Cheddar Wave declara 4914 kJ, que son
#  1174 kcal, no 821.
# ─────────────────────────────────────────────────────────────────────────────────────────────────

KJ_POR_KCAL = 4.184       # factor del Anexo XIV del Reglamento (UE) 1169/2011
MAX_DESVIO_KJ = 0.15      # mismo espiritu que el de los macros: holgura para redondeos, no para errores
MAX_DESVIO_FAMILIA = 0.12  # cuanto puede desviarse un hermano de la densidad de su familia
MAX_DESVIO_POR_PIEZA = 0.15
MIN_KCAL_PARA_CRUCE = 20.0   # por debajo de esto el redondeo del PDF pesa mas que el dato
MIN_DIFERENCIA_KCAL = 12.0   # suelo absoluto para marcar una incoherencia, ademas del porcentaje

# Marcadores de cantidad o tamano que convierten un nombre en una variante de otro.
RE_CANTIDAD = re.compile(r"\(x\s*(\d+)\)")
RE_CARNES = re.compile(r"\((\d+)\s*(?:carne|carnes|filete|filetes|pieza|piezas)\)", re.IGNORECASE)
TAMANOS = ("mini", "pequena", "pequenas", "pequeno", "mediana", "medianas",
           "grande", "grandes", "gigante", "gigantes", "xxl")


def _sin_acentos(t):
    return "".join(c for c in unicodedata.normalize("NFKD", t.lower())
                   if not unicodedata.combining(c))


def familia_y_piezas(nombre):
    """Clave de familia de un nombre y, si la declara, el numero de piezas.

    "King Nuggets (x5)" -> ("king nuggets", 5). "Mini Sundae Caramelo" -> ("sundae caramelo", None).
    """
    n = _sin_acentos(nombre)
    piezas = None
    m = RE_CANTIDAD.search(n) or RE_CARNES.search(n)
    if m:
        piezas = int(m.group(1))
        n = (n[:m.start()] + n[m.end():])
    palabras = [p for p in n.split() if p not in TAMANOS]
    return " ".join(palabras).strip(), piezas


def comprobaciones_entre_filas(ex):
    """Marca o rechaza las filas que solo se delatan al compararlas con sus hermanas."""
    rechazadas = set()

    def rechazar(f, motivo):
        if id(f) in rechazadas:
            return
        rechazadas.add(id(f))
        ex.rechazar(f["marca"], f["nombre"], motivo)

    def avisar(f, texto):
        f["aviso"] = (f["aviso"] + "; " if f["aviso"] else "") + texto
        ex.marcadas += 1

    # ── 1. Cruce kJ <-> kcal.
    #
    # El kJ es el unico dato de estas fichas independiente de los macros, asi que es el unico testigo
    # que puede desmentir unas kcal. Pero no basta con que discrepe: hay que saber **cual de los dos
    # numeros es el malo**, y eso lo decide el tercero en discordia, los macros.
    #
    #   - kJ y macros de acuerdo contra las kcal declaradas -> las kcal estan mal, fuera la fila.
    #     (`Cheddar Wave Carne (2 Carnes)`: declara 821, kJ dice 1174, macros 958.)
    #   - macros de acuerdo con las kcal declaradas -> el kJ es la errata, se avisa y se queda.
    #     (`Big Fish`: declara 425,1 y los macros reconstruyen 425,3; su kJ de 1151 es el error.)
    #
    # Sin ese desempate, el cruce rechazaba filas buenas por culpa de una errata en una columna que
    # la app ni siquiera usa.
    for f in ex.filas:
        kcal = float(f["kcal"])
        if not f["kj"] or kcal < MIN_KCAL_PARA_CRUCE:
            continue      # por debajo de 20 kcal manda el redondeo, no el dato
        kcal_desde_kj = float(f["kj"]) / KJ_POR_KCAL
        if not (1.5 <= float(f["kj"]) / kcal <= 8.0):
            # Un cociente fuera de esa banda no es una discrepancia, es un token destrozado por la
            # capa de texto del PDF: el `King Fusion Milka Choco Swing` trae "4" donde deberia haber
            # ~2694. Un numero roto no sirve de testigo de nada.
            avisar(f, f"el kJ de la ficha ({f['kj']}) esta corrupto y no se ha podido usar")
            continue
        desvio_kj = abs(kcal_desde_kj - kcal) / kcal
        if desvio_kj <= MAX_DESVIO_KJ:
            continue
        macros = kcal_reconstruidas(float(f["proteinas"]), float(f["carbos"]),
                                    float(f["grasas"]), float(f["fibra"]))
        macros_confirman_kcal = abs(macros - kcal) / kcal <= TOLERANCIA_KCAL
        kj_coincide_con_macros = macros > 0 and abs(kcal_desde_kj - macros) / macros <= MAX_DESVIO_KJ
        if macros_confirman_kcal:
            avisar(f, f"el kJ de la ficha ({f['kj']} kJ = {kcal_desde_kj:.0f} kcal) contradice sus "
                      f"propias {kcal:g} kcal, que si cuadran con los macros")
        elif kj_coincide_con_macros:
            rechazar(f, f"las kcal declaradas ({kcal:g}) las desmienten los otros dos datos de la "
                        f"ficha a la vez: {f['kj']} kJ son {kcal_desde_kj:.0f} kcal y los macros "
                        f"reconstruyen {macros:.0f}")
        else:
            avisar(f, f"los tres datos de energia de la ficha no concuerdan: {kcal:g} kcal "
                      f"declaradas, {kcal_desde_kj:.0f} por el kJ, {macros:.0f} por los macros")

    vivas = [f for f in ex.filas if id(f) not in rechazadas]

    # ── 2. Filas con los mismos numeros dentro de una cadena.
    #
    # No siempre es un error: `Red Bull Sandia` y `Red Bull Albaricoque` comparten ficha de verdad, y
    # `Menu 5 tiras` trae solo el plato. Pero si los dos nombres se diferencian en un marcador de
    # cantidad o de tamano, tener los mismos numeros es **imposible**, y ahi si se rechaza.
    por_numeros = {}
    for f in vivas:
        clave = (f["marca"], f["peso_g"], f["kcal"], f["proteinas"], f["carbos"], f["grasas"])
        por_numeros.setdefault(clave, []).append(f)
    for grupo in por_numeros.values():
        if len(grupo) < 2:
            continue
        nombres = ", ".join(f'"{f["nombre"]}"' for f in grupo)
        # El criterio es si los nombres tienen **alguna palabra en comun**:
        #
        #   - La comparten -> es la misma linea de producto y compartir ficha es creible: los dos
        #     sabores de `Red Bull`, o el `Menu 5 tiras` que trae solo el plato. Se avisa.
        #   - No comparten ninguna -> son dos productos sin relacion con los mismos numeros, asi que
        #     uno de los dos los tiene prestados y no hay forma de saber cual. Caen los dos.
        #     (`Crispy Sasuke` y `King Fusion Naruto`: un sandwich de pollo con 37,7 g de azucar.)
        palabras = [set(_sin_acentos(f["nombre"]).split()) for f in grupo]
        comparten = set.intersection(*palabras) if palabras else set()
        if comparten:
            for f in grupo:
                avisar(f, f"comparte ficha, numero a numero, con {nombres}")
        else:
            for f in grupo:
                rechazar(f, f"numeros identicos a un producto sin relacion ({nombres}): uno de los "
                            "dos los tiene prestados de la ficha y no se puede saber cual")

    vivas = [f for f in ex.filas if id(f) not in rechazadas]

    # ── 3. Coherencia dentro de una familia de variantes.
    familias = {}
    for f in vivas:
        clave, piezas = familia_y_piezas(f["nombre"])
        if clave:
            familias.setdefault((f["marca"], clave), []).append((f, piezas))

    for (marca, clave), miembros in familias.items():
        if len(miembros) < 3:
            continue       # con dos no hay mayoria que decida quien se desvia
        densidades = sorted(float(f["kcal"]) / int(f["peso_g"]) * 100 for f, _ in miembros)
        mediana = densidades[len(densidades) // 2]
        if mediana <= 0:
            continue
        for f, _ in miembros:
            d = float(f["kcal"]) / int(f["peso_g"]) * 100
            desvio = abs(d - mediana) / mediana
            if desvio > MAX_DESVIO_FAMILIA:
                rechazar(f, f"{d:.0f} kcal/100 g frente a {mediana:.0f} del resto de "
                            f"«{clave}» ({desvio:.0%}): la ficha no cuadra con sus propias variantes")

        # Peso por pieza, solo para las familias que cuentan **unidades sueltas** con "(xN)". Es lo
        # que caza un peso mal puesto cuando la densidad si es correcta: el `King Nuggets (x5)` da
        # 14,4 g/pieza frente a los 18 de sus hermanos.
        #
        # Se excluyen a proposito las familias "(N Carnes)": el peso de una hamburguesa **no** escala
        # con el numero de carnes, porque el pan y los ingredientes son fijos (237/327/447 g para
        # 1/2/3 carnes del Stacker). Aplicarles esta regla rechazaba las cuatro versiones de una
        # carne, que estaban perfectamente bien.
        con_piezas = [(f, n) for f, n in miembros
                      if n and RE_CANTIDAD.search(_sin_acentos(f["nombre"]))]
        if len(con_piezas) >= 3:
            unitarios = sorted(int(f["peso_g"]) / n for f, n in con_piezas)
            mediana_u = unitarios[len(unitarios) // 2]
            for f, n in con_piezas:
                u = int(f["peso_g"]) / n
                if mediana_u > 0 and abs(u - mediana_u) / mediana_u > MAX_DESVIO_POR_PIEZA:
                    rechazar(f, f"{u:.1f} g por pieza frente a {mediana_u:.1f} g del resto de "
                                f"«{clave}»: el peso de la racion no cuadra con la cantidad")

    vivas = [f for f in ex.filas if id(f) not in rechazadas]

    # ── 4. Un "Mini" no puede pesar lo mismo o mas que su version normal.
    por_clave = {}
    for f in vivas:
        clave, _ = familia_y_piezas(f["nombre"])
        es_mini = "mini" in _sin_acentos(f["nombre"]).split()
        por_clave.setdefault((f["marca"], clave), {})[es_mini] = f
    for (marca, clave), par in por_clave.items():
        mini, normal = par.get(True), par.get(False)
        if mini and normal and int(mini["peso_g"]) >= int(normal["peso_g"]):
            rechazar(mini, f"un «mini» que pesa {mini['peso_g']} g, lo mismo o mas que "
                           f"«{normal['nombre']}» ({normal['peso_g']} g): la ficha esta duplicada")

    vivas = [f for f in ex.filas if id(f) not in rechazadas]

    # ── 5. Peso absurdo comparado con el resto de su seccion.
    #
    # Caza el fallo que ninguna comprobacion de una sola fila puede ver: cuando el PDF trae los dos
    # bloques de columnas **invertidos**. Pasa de verdad en Five Guys con los `Trozos de galleta
    # Oreo`, cuya linea lleva la porcion y los 100 g al reves respecto a todas las demas del
    # documento. El resultado son 418 g de trocitos de galleta en un batido, y 472 kcal donde hay
    # 113. Es el error de mas valor absoluto de la tabla.
    #
    # No se puede detectar dentro de la fila: las dos lecturas son internamente coherentes, porque
    # son el mismo alimento a dos escalas y Atwater cuadra en las dos (112 vs 113 y 467 vs 472). Lo
    # unico que las distingue es el resto de la seccion: sus hermanos del batido pesan 23-90 g.
    #
    # **No se corrige el numero**, se rechaza y se deja dicho cual seria la lectura buena, para que
    # la decision de meterla a mano sea de una persona y quede por escrito. Reescribir en silencio
    # lo que publica una cadena es exactamente lo que esta tabla promete no hacer.
    por_seccion = {}
    for f in vivas:
        if f.get("_seccion"):
            por_seccion.setdefault((f["marca"], f["_seccion"]), []).append(f)
    for (marca, seccion), miembros in por_seccion.items():
        if len(miembros) < 4:
            continue
        pesos = sorted(int(f["peso_g"]) for f in miembros)
        mediana = pesos[len(pesos) // 2]
        for f in miembros:
            peso = int(f["peso_g"])
            if mediana > 0 and peso > mediana * 4:
                publicada = f["kcal_100_publicada"]
                sugerencia = ""
                if publicada:
                    # Si los bloques estan invertidos, la porcion son las kcal/100 g publicadas y el
                    # peso sale de la razon inversa.
                    peso_alt = float(publicada) / float(f["kcal"]) * 100.0
                    sugerencia = (f"; si los bloques del PDF estan invertidos, la lectura buena es "
                                  f"{publicada} kcal por racion y {peso_alt:.0f} g")
                # Solo se AVISA, no se rechaza. No hay forma estructural de saber si el peso raro es
                # un bloque invertido o un producto que de verdad pesa mas que sus hermanos: la
                # `Base de batido Five Guys` pesa 355 g legitimamente en una seccion cuya mediana
                # son 59 g, porque es el batido y lo demas son sus ingredientes. Rechazar por este
                # criterio tiraba datos buenos. Lo que esta mal de verdad se retira por nombre en
                # EXCLUSIONES, con su prueba al lado.
                avisar(f, f"{peso} g frente a los {mediana} g de mediana de «{seccion}»"
                          f"{sugerencia}")

    ex.filas = [f for f in ex.filas if id(f) not in rechazadas]
    return len(rechazadas)


def main(argv):
    if len(argv) != len(CADENAS):
        sys.exit(__doc__.strip().split("COMO SE USA")[1])

    ex = Extractor()
    for ruta, (marca, fn, fuente) in zip(argv, CADENAS):
        if ruta == "-":
            print(f"  {marca}: omitido")
            continue
        antes, antes_r = len(ex.filas), len(ex.rechazos)
        fn(ruta, ex, fuente)
        print(f"  {marca}: {len(ex.filas) - antes} aceptados, "
              f"{len(ex.rechazos) - antes_r} rechazados")

    if argv.count("-") == 0:
        huerfanas = sorted(set(EXCLUSIONES) - ex.exclusiones_usadas)
        if huerfanas:
            detalle = "\n  ".join(f"{m} / {n}" for m, n in huerfanas)
            sys.exit(
                "Estas exclusiones de EXCLUSIONES ya no casan con ninguna fila:\n  "
                + detalle
                + "\n\nO el producto se ha renombrado, o la cadena ha corregido su ficha. "
                  "Revisalas y quitalas o actualizalas; no se generan datos con exclusiones "
                  "muertas, porque una exclusion que no se aplica a nada es una trampa heredada."
            )

    entre_filas = comprobaciones_entre_filas(ex)
    print(f"  comprobaciones entre filas: {entre_filas} rechazadas")

    # Un mismo nombre dos veces en la misma cadena rompe la busqueda y la exclusion de la conversion
    # crudo/cocinado, asi que se queda el primero y se informa del resto.
    vistos, unicas, duplicados = set(), [], 0
    for f in ex.filas:
        clave = (f["marca"], unicodedata.normalize("NFKD", f["nombre"]).lower())
        if clave in vistos and f.get("_seccion"):
            # Mismo nombre en dos secciones = dos productos distintos (la salchicha sola y el
            # perrito terminado). Se desambigua con la seccion en vez de perder uno de los dos.
            f["nombre"] = f"{f['nombre']} ({f['_seccion']})"
            clave = (f["marca"], unicodedata.normalize("NFKD", f["nombre"]).lower())
        if clave in vistos:
            duplicados += 1
            ex.rechazos.append(f"[{f['marca']}] {f['nombre']}: duplicado, se queda el primero")
            continue
        vistos.add(clave)
        unicas.append(f)

    unicas.sort(key=lambda f: (f["marca"], f["nombre"]))
    with open(DESTINO_CSV, "w", newline="", encoding="utf-8") as fh:
        w = csv.DictWriter(fh, fieldnames=CAMPOS, extrasaction="ignore")
        w.writeheader()
        w.writerows(unicas)

    with open(DESTINO_RECHAZOS, "w", encoding="utf-8") as fh:
        fh.write("Filas descartadas por la extraccion. Ninguna se ha corregido: o entran bien o no\n")
        fh.write("entran. Revisar a mano las que interesen y anadirlas al CSV si procede.\n\n")
        fh.write("\n".join(sorted(ex.rechazos)))

    print(f"\n{len(unicas)} productos -> {DESTINO_CSV}")
    print(f"{len(ex.rechazos)} rechazos ({duplicados} duplicados) -> {DESTINO_RECHAZOS}")
    print(f"{ex.marcadas} aceptados con aviso: las kcal de la ficha oficial no cuadran con sus "
          f"propios macros (entre {TOLERANCIA_KCAL:.0%} y {MAX_DESVIO_KCAL:.0%})")


if __name__ == "__main__":
    main(sys.argv[1:])
