#!/usr/bin/env python3
"""Genera shared/.../nutrition/RestaurantMenu.kt desde `tools/restaurantes.csv`.

Segunda y ultima etapa de la cadena:

    PDF oficial  --[extraer_restaurantes.py]-->  restaurantes.csv  --[este script]-->  RestaurantMenu.kt

QUE HACE Y QUE NO
-----------------
- **No toca ningun numero.** Transcribe el CSV. Si una fila esta mal, se corrige en el CSV (o en el
  extractor) y se regenera; nunca aqui.
- Vuelve a aplicar las comprobaciones de rango, aunque el extractor ya las hiciera, porque el CSV se
  puede editar a mano y una correccion con el dedo torcido no debe llegar a compilar.
- Arrastra el aviso de las filas cuyas kcal no cuadran con sus propios macros y lo deja como
  comentario **encima de la entrada**, donde quien lea el fichero lo va a ver. El motivo esta en
  `extraer_restaurantes.py`: esas filas vienen asi de la ficha oficial.
- Ordena por marca y nombre, para que un cambio en el CSV produzca un diff legible y no una
  reordenacion entera.
"""
import csv
import os
import sys
import unicodedata

AQUI = os.path.dirname(os.path.abspath(__file__))
ORIGEN = os.path.join(AQUI, "restaurantes.csv")
DESTINO = os.path.join(
    AQUI, "..", "shared", "src", "commonMain", "kotlin", "com", "gymsmart", "gymsmart",
    "nutrition", "RestaurantMenu.kt",
)

MIN_PESO_G, MAX_PESO_G = 5, 1500
MAX_KCAL_POR_100 = 902.0     # grasa pura; nada comestible pasa de ahi (mismo techo que FoodService)
# Igual que MAX_NAME_LENGTH en server/.../routes/NutritionRoutes.kt. Un producto con el nombre mas
# largo se puede buscar y seleccionar pero NO se puede guardar, y el usuario solo ve un error
# generico al pulsar "Anadir". Si los dos limites se separan, vuelve el mismo fallo.
MAX_NOMBRE = 120
# Margen de la reconstruccion energetica, el mismo que usa el extractor. Se repite aqui porque el
# CSV se puede editar a mano y esta es la ultima puerta antes de compilar.
TOLERANCIA_KCAL, MIN_DIFERENCIA_KCAL = 0.35, 12.0


def clave_nombre(nombre):
    """Clave de identidad de un nombre: sin acentos, sin mayusculas y sin espacios de sobra.

    Tiene que coincidir con la del extractor y con la de `normalizeFoodName` en Kotlin. Habia tres
    variantes distintas de esta misma clave repartidas por las tres capas, asi que cada una
    protegia un invariante ligeramente distinto del que creia.
    """
    sin = "".join(c for c in unicodedata.normalize("NFKD", nombre.lower())
                  if not unicodedata.combining(c))
    return " ".join(sin.split())


def kotlin_str(s):
    """Escapa una cadena para Kotlin. El `$` es lo que de verdad importa: sin escapar, Kotlin lo
    interpreta como interpolacion y el fichero no compila."""
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"').replace("$", "\\$") + '"'


def lista_kotlin(valores):
    return "listOf(" + ", ".join(kotlin_str(v) for v in valores) + ")"


def num(v):
    """Formatea un double para Kotlin sin notacion cientifica ni ceros de sobra.

    Se conserva **siempre** un decimal: en Kotlin "238" es un Int y no vale donde se espera un
    Double, asi que recortar el ".0" del todo hace que el fichero generado no compile.
    """
    t = f"{float(v):.2f}".rstrip("0")
    return t + "0" if t.endswith(".") else t


def main():
    with open(ORIGEN, newline="", encoding="utf-8") as fh:
        filas = list(csv.DictReader(fh))
    if not filas:
        sys.exit(f"{ORIGEN} esta vacio: ejecuta antes extraer_restaurantes.py")

    errores = []
    vistos = set()
    for i, f in enumerate(filas, 2):   # 2 = primera fila de datos contando la cabecera
        sitio = f"{ORIGEN}:{i} ({f.get('marca')} / {f.get('nombre')})"
        try:
            peso = int(f["peso_g"])
            kcal, prot, car, gra = (float(f[k]) for k in ("kcal", "proteinas", "carbos", "grasas"))
        except (ValueError, KeyError, TypeError) as e:
            errores.append(f"{sitio}: no se puede leer un numero ({e})")
            continue
        if not f["nombre"].strip() or not f["marca"].strip():
            errores.append(f"{sitio}: falta marca o nombre")
        if not f["fuente"].strip():
            # La promesa de la tabla es que cada fila se puede auditar. Sin fuente no se puede, asi
            # que una fila sin fuente no entra: se para la generacion entera.
            errores.append(f"{sitio}: sin fuente, y la fuente es obligatoria")
        if len(f["nombre"]) > MAX_NOMBRE:
            errores.append(f"{sitio}: nombre de {len(f['nombre'])} caracteres; el servidor no deja "
                           f"guardar mas de {MAX_NOMBRE}, seria un producto irregistrable")
        if not (MIN_PESO_G <= peso <= MAX_PESO_G):
            errores.append(f"{sitio}: peso de unidad imposible ({peso} g)")
        elif not (0 < kcal / peso * 100 <= MAX_KCAL_POR_100):
            errores.append(f"{sitio}: {kcal / peso * 100:.0f} kcal/100 g esta fuera de lo posible")
        if min(prot, car, gra) < 0:
            errores.append(f"{sitio}: macro negativo")
        try:
            fib = float(f.get("fibra") or 0.0)
        except ValueError:
            fib = 0.0
        reconstruidas = prot * 4.0 + car * 4.0 + gra * 9.0 + fib * 2.0
        if kcal > 0 and abs(reconstruidas - kcal) >= MIN_DIFERENCIA_KCAL                 and abs(reconstruidas - kcal) / kcal > TOLERANCIA_KCAL:
            errores.append(f"{sitio}: {kcal:g} kcal pero los macros reconstruyen "
                           f"{reconstruidas:.0f}; por encima del margen admitido")
        if prot + car + gra > peso * 1.02:
            errores.append(f"{sitio}: los macros suman mas que el peso de la racion")
        clave = (f["marca"], clave_nombre(f["nombre"]))
        if clave in vistos:
            # Dos filas con el mismo nombre rompen la busqueda y la exclusion de la conversion
            # crudo/cocinado, que identifica el producto por su nombre.
            errores.append(f"{sitio}: nombre repetido dentro de la misma marca")
        vistos.add(clave)

    if errores:
        print(f"{len(errores)} problemas; no se ha generado nada:", file=sys.stderr)
        for e in errores[:40]:
            print("  " + e, file=sys.stderr)
        sys.exit(1)

    filas.sort(key=lambda f: (f["marca"], f["nombre"]))
    marcas = sorted({f["marca"] for f in filas})
    con_aviso = sum(1 for f in filas if f.get("aviso"))
    derivados = sum(1 for f in filas if f["peso_derivado"] == "si")

    with open(DESTINO, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(cabecera(len(filas), marcas, derivados, con_aviso))
        marca_actual = None
        for f in filas:
            if f["marca"] != marca_actual:
                marca_actual = f["marca"]
                fh.write(f"\n    // ── {marca_actual} "
                         f"{'─' * max(0, 86 - len(marca_actual))}\n")
            fh.write(entrada(f))
        fh.write(")\n")

    print(f"{len(filas)} productos de {len(marcas)} cadenas -> {DESTINO}")
    print(f"  {derivados} con peso de unidad derivado, {con_aviso} con aviso de incoherencia")


def cabecera(total, marcas, derivados, con_aviso):
    lista = ", ".join(marcas)
    return f'''package com.gymsmart.gymsmart.nutrition

// ─────────────────────────────────────────────────────────────────────────────────────────────────
//  FICHERO GENERADO — NO EDITAR A MANO.
//
//  Para anadir o cambiar un producto se edita `tools/restaurantes.csv` y se regenera:
//      python tools/gen_restaurantes.py
//
//  Y para volver a leer los PDF oficiales desde cero:
//      python tools/extraer_restaurantes.py <bk.pdf> <kfc.pdf> <tacobell.pdf> <fiveguys.pdf>
//
//  Cualquier cambio hecho aqui directamente se pierde en la siguiente regeneracion.
// ─────────────────────────────────────────────────────────────────────────────────────────────────

/**
 * Los {total} productos de cadenas de restauracion, por unidad servida.
 *
 * Cadenas: {lista}.
 *
 * El modelo, la busqueda y el porque de que esta capa exista estan en `RestaurantFoods.kt`.
 *
 * **{derivados} de los {total}** llevan el peso de la unidad calculado y no publicado (ver
 * `RestaurantFood.unitGramsIsDerived`). **{con_aviso}** llevan un aviso encima porque las kcal que
 * declara la ficha oficial no cuadran con sus propios macros; el aviso dice el desvio exacto y no se
 * ha corregido ningun numero, porque corregir el dato de la fuente seria inventarlo.
 *
 * Ningun producto de aqui pasa por la conversion crudo/cocinado: ya vienen terminados, y
 * `isExcludedFromCooking` los excluye consultando esta tabla.
 */
val RESTAURANT_FOODS: List<RestaurantFood> = listOf('''


def entrada(f):
    partes = [
        f'        name = {kotlin_str(f["nombre"])}',
        f'        brand = {kotlin_str(f["marca"])}',
        f'        unitGrams = {int(f["peso_g"])}',
        f'        kcalPerUnit = {num(f["kcal"])}',
        f'        proteinsPerUnit = {num(f["proteinas"])}',
        f'        carbsPerUnit = {num(f["carbos"])}',
        f'        fatPerUnit = {num(f["grasas"])}',
        f'        fiberPerUnit = {num(f.get("fibra") or 0)}',
        f'        source = {kotlin_str(f["fuente"])}',
    ]
    if f["peso_derivado"] == "si":
        partes.insert(3, "        unitGramsIsDerived = true")
    if f.get("etiqueta_racion") and f["etiqueta_racion"] != "1 unidad":
        partes.append(f'        unitLabel = {kotlin_str(f["etiqueta_racion"])}')
    if f.get("kcal_100_publicada"):
        partes.append(f'        publishedKcalPer100 = {num(f["kcal_100_publicada"])}')
    alias = [a.strip() for a in (f.get("alias") or "").split(";") if a.strip()]
    if alias:
        partes.append(f"        aliases = {lista_kotlin(alias)}")

    aviso = f"    // ⚠ {f['aviso']}\n" if f.get("aviso") else ""
    return aviso + "    RestaurantFood(\n" + ",\n".join(partes) + "\n    ),\n"


if __name__ == "__main__":
    main()
