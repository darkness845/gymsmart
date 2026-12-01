package com.gymsmart.gymsmart.model

import kotlinx.serialization.Serializable

/**
 * [basis] es la base sobre la que se pesó el alimento ("raw", "cooked" o null) y [yieldId] el alimento
 * del catálogo de factores que se usó para convertir (Tarea G).
 *
 * Los valores por 100 g **ya están convertidos** a esa base, así que el cálculo del total no cambia:
 * los gramos de [grams] son los que el usuario pesó de verdad, en la base que eligió. Los dos campos
 * sirven para poder decírselo ("150 g en cocido"), para reabrir la edición donde la dejó y para
 * **deshacer** la conversión si el alimento se reutiliza desde el historial. [yieldId] es necesario
 * además de [basis] porque el usuario puede haber elegido el alimento de referencia a mano, y entonces
 * su nombre no basta para volver a encontrarlo en el catálogo.
 *
 * Los dos son null en las comidas registradas antes de esta función y en los alimentos sin conversión.
 *
 * [yieldFactor] es **el factor numérico que se usó de verdad** al convertir, y existe porque deshacer
 * la conversión a partir de [yieldId] no es cerrado sobre los datos guardados: depende de que
 * `COOKING_YIELDS` siga conteniendo ese id con exactamente el mismo valor. Eso abría dos agujeros
 * reales (doc/13 §2.4, I-3):
 *
 * - **Si se corrige un factor** —y la auditoría propone corregir varios—, los alimentos reutilizados
 *   desde el historial se reconstruirían con el factor nuevo, así que el valor "crudo" recuperado no
 *   sería el que se registró.
 * - **Si un id desaparece o se renombra**, `cookingYieldById` devuelve null, se cae al nombre, y si el
 *   nombre tampoco casa el `?: 1.0` devuelve los valores cocidos haciéndolos pasar por crudos. Al
 *   volver a marcar "cocido" se aplicaría el factor dos veces.
 *
 * Con el factor guardado, deshacer es aritmética pura e independiente del catálogo. [yieldId] y
 * [basis] se quedan para la etiqueta de la interfaz.
 *
 * Es null en todo lo registrado antes de que existiera esta columna; en ese caso se cae al catálogo,
 * que es lo que había.
 */
@Serializable
data class MealEntry(
    val id: String = "",
    val name: String,
    val grams: Double,
    val kcalPer100: Double,
    val proteinsPer100: Double,
    val carbsPer100: Double,
    val fatPer100: Double,
    val basis: String? = null,
    val yieldId: String? = null,
    val yieldFactor: Double? = null,
    /**
     * Los cuatro valores por 100 g **en la base de origen** (cruda o en seco), antes de convertir.
     *
     * Con ellos, reutilizar un alimento del historial es leer en vez de deshacer una multiplicación.
     * Importa desde que cada macro tiene su propio factor de conversión: deshacer los cuatro con el
     * factor de la energía dejaría la proteína de un muslo de pollo un 15 % por debajo de su valor
     * crudo, y volver a marcar "cocido" compondría el error.
     *
     * Null en lo registrado antes de estas columnas y en lo que no se convirtió.
     */
    val sourceKcalPer100: Double? = null,
    val sourceProteinsPer100: Double? = null,
    val sourceCarbsPer100: Double? = null,
    val sourceFatPer100: Double? = null,
    /**
     * Orden a mano dentro del día: arrastrar para reordenar dentro de una comida, o para moverla a
     * otro tipo de comida. Null en lo registrado antes de que existiera, que se sigue viendo por
     * `created_at` como siempre.
     */
    val position: Double? = null
) {
    val kcal:     Double get() = kcalPer100     / 100.0 * grams
    val proteins: Double get() = proteinsPer100 / 100.0 * grams
    val carbs:    Double get() = carbsPer100    / 100.0 * grams
    val fat:      Double get() = fatPer100      / 100.0 * grams
}

@Serializable
data class MealEntryWithTarget(
    val entry: MealEntry,
    val mealType: String
)

@Serializable
data class MealEntryRequest(
    val name: String,
    val grams: Double,
    val kcalPer100: Double,
    val proteinsPer100: Double,
    val carbsPer100: Double,
    val fatPer100: Double,
    val mealType: String,
    val date: String,
    val basis: String? = null,
    val yieldId: String? = null,
    /** El factor realmente aplicado. Ver [MealEntry.yieldFactor]. */
    val yieldFactor: Double? = null,
    /** Los valores en la base de origen. Ver [MealEntry.sourceKcalPer100]. */
    val sourceKcalPer100: Double? = null,
    val sourceProteinsPer100: Double? = null,
    val sourceCarbsPer100: Double? = null,
    val sourceFatPer100: Double? = null,
    /** Ver [nuevoClientId]. Hace idempotente el guardado para que un reintento no duplique la fila. */
    val clientId: String? = null,
    /** Ver [MealEntry.position]. Null significa "no tocar el orden" en una edición que no es un arrastre. */
    val position: Double? = null
)

/**
 * Identificador de un **intento de guardado**, generado por el cliente y repetido en los reintentos.
 *
 * Es lo que impide un doble conteo invisible. `saveMealRemote` no puede distinguir "el servidor
 * rechazó" de "no me llegó la respuesta": las dos cosas son un `null`. Así que si el INSERT entraba y
 * el móvil perdía la conexión antes del 201, el usuario veía "no se pudo guardar", volvía a pulsar, y
 * quedaban **dos filas en la base y una sola en pantalla**. Desde ese momento el
 * `SUM(grams * kcal_per_100 / 100)` que alimenta el autoajuste de kcal valía el doble de lo que el
 * usuario tenía delante. En un móvil, perder la conexión a mitad de una petición es lo normal.
 *
 * El servidor lo guarda en `client_id` con un índice único por usuario y hace `INSERT OR IGNORE`, así
 * que el segundo intento devuelve el id de la fila que ya existía en vez de crear otra.
 *
 * No es un UUID: no hay API de UUID en `commonMain` sin APIs experimentales, y no hace falta. Basta
 * que sea distinto entre intentos distintos, y el reloj más 64 bits de azar lo garantizan de sobra
 * para una app de uso personal.
 */
fun nuevoClientId(): String =
    "c-${kotlin.time.Clock.System.now().toEpochMilliseconds()}-${kotlin.random.Random.nextLong()}"

@Serializable
data class FavoriteBody(
    val name: String,
    val kcalPer100: Double,
    val proteinsPer100: Double,
    val carbsPer100: Double,
    val fatPer100: Double
)

/**
 * Lo que se manda al crear un alimento propio: la salida de emergencia para lo que ninguna de las
 * tres capas de datos tiene (Open Food Facts, los genéricos, las cadenas de restauración).
 *
 * @param barcode el código escaneado, si fue así como se llegó a esta pantalla. Con él, la próxima
 *   vez que se escanee el mismo producto se reconoce solo.
 */
@Serializable
data class CustomFoodBody(
    val name: String,
    val kcalPer100: Double,
    val proteinsPer100: Double,
    val carbsPer100: Double,
    val fatPer100: Double,
    val barcode: String? = null
)
