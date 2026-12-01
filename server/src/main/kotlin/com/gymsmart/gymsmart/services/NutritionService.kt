package com.gymsmart.gymsmart.services

import com.gymsmart.gymsmart.model.FoodCollections
import com.gymsmart.gymsmart.model.MealEntryRequest
import kotlinx.serialization.json.Json
import java.util.UUID

class NutritionService(private val turso: TursoService) {

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun initTable() {
        turso.execute("""
            CREATE TABLE IF NOT EXISTS meals (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL,
                name TEXT NOT NULL,
                grams REAL NOT NULL,
                kcal_per_100 REAL NOT NULL,
                proteins_per_100 REAL NOT NULL,
                carbs_per_100 REAL NOT NULL,
                fat_per_100 REAL NOT NULL,
                meal_type TEXT NOT NULL,
                date TEXT,
                created_at INTEGER NOT NULL,
                basis TEXT,
                yield_id TEXT,
                FOREIGN KEY(user_id) REFERENCES users(id)
            )
        """.trimIndent())

        // Base de pesaje de la comida ("raw"/"cooked") y alimento del catálogo con el que se convirtió
        // (Tarea G). Vacío o NULL es lo que tendrán todas las comidas registradas antes de esta
        // función, y significa "no se preguntó": se muestran sin etiqueta, como siempre. Mismo ALTER
        // idempotente que en ProfileService — SQLite no soporta "ADD COLUMN IF NOT EXISTS", así que a
        // partir del segundo arranque el error por columna duplicada se ignora a propósito.
        runCatching { turso.execute("ALTER TABLE meals ADD COLUMN basis TEXT") }
        runCatching { turso.execute("ALTER TABLE meals ADD COLUMN yield_id TEXT") }

        // Idempotencia de POST /nutrition/add: el cliente manda un client_id por intento de guardado
        // y lo repite al reintentar, así que un reintento tras un fallo de red no crea una segunda
        // fila. El índice es UNIQUE por (user_id, client_id) y no sobre client_id a secas, para que
        // dos usuarios puedan generar el mismo identificador sin estorbarse.
        //
        // En SQLite los NULL son distintos entre sí dentro de un índice UNIQUE, así que todas las
        // comidas antiguas (client_id NULL) conviven sin violar la restricción. Mismo ALTER
        // idempotente que arriba: a partir del segundo arranque el error por columna duplicada se
        // ignora a propósito.
        // El factor de rendimiento realmente aplicado, para que deshacer la conversión no dependa de
        // que el catálogo siga igual (doc/13 §2.4, I-3). NULL en todo lo anterior, y ahí se sigue
        // cayendo al catálogo, que es el comportamiento que había.
        runCatching { turso.execute("ALTER TABLE meals ADD COLUMN yield_factor REAL") }

        // Los valores por 100 g en la base de origen, para que reutilizar un alimento del historial
        // sea leer en vez de deshacer una multiplicación. Ver MealEntryRequest.sourceKcalPer100.
        runCatching { turso.execute("ALTER TABLE meals ADD COLUMN src_kcal_per_100 REAL") }
        runCatching { turso.execute("ALTER TABLE meals ADD COLUMN src_proteins_per_100 REAL") }
        runCatching { turso.execute("ALTER TABLE meals ADD COLUMN src_carbs_per_100 REAL") }
        runCatching { turso.execute("ALTER TABLE meals ADD COLUMN src_fat_per_100 REAL") }
        runCatching { turso.execute("ALTER TABLE meals ADD COLUMN client_id TEXT") }
        runCatching {
            turso.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_meals_user_client ON meals(user_id, client_id)"
            )
        }

        // Orden a mano dentro de una comida del día (arrastrar para reordenar), y también mover una
        // comida de un tipo a otro (de Desayuno a Cena). Un REAL, no un entero consecutivo: insertar
        // entre dos posiciones existentes es la media de las dos — `(a + b) / 2.0` —, así que mover
        // UNA fila nunca obliga a renumerar las demás. Huecos grandes (1000.0) entre filas nuevas
        // para que quepan muchas inserciones intermedias antes de que la precisión de un REAL se
        // note; para el volumen real de una app de uso personal no hay forma de agotarlo.
        //
        // NULL en lo registrado antes de esta columna: se ordena entonces por `created_at`, que es
        // el orden que ya tenía, en vez de intercalarse con fechas nuevas de forma arbitraria.
        runCatching { turso.execute("ALTER TABLE meals ADD COLUMN position REAL") }

        // Tabla de favoritos
        turso.execute("""
            CREATE TABLE IF NOT EXISTS food_favorites (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL,
                name TEXT NOT NULL,
                kcal_per_100 REAL NOT NULL,
                proteins_per_100 REAL NOT NULL,
                carbs_per_100 REAL NOT NULL,
                fat_per_100 REAL NOT NULL,
                created_at INTEGER NOT NULL,
                FOREIGN KEY(user_id) REFERENCES users(id) ON DELETE CASCADE
            )
        """.trimIndent())

        // Colecciones (Tarea B): documento único por usuario, igual que `workout_plans` — el
        // servidor no necesita consultar dentro de él, solo guardarlo y devolverlo entero.
        turso.execute("""
            CREATE TABLE IF NOT EXISTS food_collections (
                user_id    TEXT PRIMARY KEY,
                data       TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                FOREIGN KEY(user_id) REFERENCES users(id) ON DELETE CASCADE
            )
        """.trimIndent())

        // Alimentos propios: la salida de emergencia para lo que ninguna de las tres capas tiene
        // (Open Food Facts, los genéricos de la USDA, las cadenas de restauración). Hasta ahora no
        // existía ninguna forma de registrar un producto que el escáner no encontrara: era un
        // callejón sin salida con un snackbar de "producto no encontrado" y nada más.
        //
        // Misma forma que `food_favorites` (nombre y macros por 100 g), pero en su propia tabla y
        // no reutilizando esa: un favorito hoy es un alias de un producto que SÍ existe en otra
        // parte, mientras que un alimento propio ES la fuente del dato, y confundir las dos cosas
        // haría que borrar un favorito borrara el único sitio donde viven esos números.
        turso.execute("""
            CREATE TABLE IF NOT EXISTS custom_foods (
                id               TEXT PRIMARY KEY,
                user_id          TEXT NOT NULL,
                name             TEXT NOT NULL,
                kcal_per_100     REAL NOT NULL,
                proteins_per_100 REAL NOT NULL,
                carbs_per_100    REAL NOT NULL,
                fat_per_100      REAL NOT NULL,
                -- El código de barras que se escaneó cuando no se encontró nada, si fue por ahí
                -- como se llegó a crear el alimento. NULL si se creó desde la búsqueda sin haber
                -- escaneado. Con él, la próxima vez que se escanee el mismo producto se reconoce
                -- solo, sin que la persona tenga que buscarlo ni volver a teclear nada.
                barcode          TEXT,
                created_at       INTEGER NOT NULL,
                FOREIGN KEY(user_id) REFERENCES users(id) ON DELETE CASCADE
            )
        """.trimIndent())
        // Un mismo código de barras no puede dar dos alimentos distintos PARA EL MISMO USUARIO: si
        // ya lo creó una vez, la segunda vez tiene que encontrarlo, no duplicarlo. Entre usuarios
        // distintos sí puede repetirse (dos personas comprando el mismo producto de Alcampo, cada
        // una con su propia fila), por eso el índice es sobre el par y no sobre el código a secas.
        runCatching {
            turso.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_custom_foods_user_barcode " +
                    "ON custom_foods(user_id, barcode) WHERE barcode IS NOT NULL"
            )
        }
    }

    suspend fun getCollections(userId: String): FoodCollections {
        val result = turso.execute("SELECT data FROM food_collections WHERE user_id = ?", listOf(userId))
        val raw = turso.extractRows(result).firstOrNull()?.firstOrNull() ?: return FoodCollections()
        return runCatching { json.decodeFromString<FoodCollections>(raw) }.getOrElse { FoodCollections() }
    }

    suspend fun saveCollections(userId: String, collections: FoodCollections) {
        turso.execute(
            """INSERT INTO food_collections (user_id, data, updated_at) VALUES (?, ?, ?)
               ON CONFLICT(user_id) DO UPDATE SET data = excluded.data, updated_at = excluded.updated_at""",
            listOf(userId, json.encodeToString(collections), System.currentTimeMillis().toString())
        )
    }

    /**
     * Guarda una comida y devuelve su id.
     *
     * **Es idempotente cuando el cliente manda `clientId`**: el `INSERT OR IGNORE` no hace nada si ese
     * (user_id, client_id) ya existe, y después se lee el id de la fila que hay, así que un reintento
     * devuelve el id de la primera inserción en vez de crear una segunda fila. Eso es lo que impide el
     * doble conteo cuando el móvil pierde la conexión justo después de que el INSERT haya entrado.
     *
     * Sin `clientId` (apps ya instaladas) el comportamiento es el de antes: una fila por llamada.
     */
    suspend fun addMeal(userId: String, req: MealEntryRequest): String {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val clientId = req.clientId?.takeIf { it.isNotBlank() }

        // TursoService.execute solo acepta List<String>, así que no hay forma de pasar un NULL, y hay
        // dos columnas donde la diferencia entre NULL y "" importa:
        //
        // - `client_id`: con el índice UNIQUE(user_id, client_id), guardar "" haría que la segunda
        //   comida de un usuario que no manda clientId chocara con la primera y se ignorara en
        //   silencio. Los NULL sí son distintos entre sí en un índice UNIQUE de SQLite.
        // - `yield_factor`: es REAL, y "" no es un número.
        //
        // En las dos, cuando no hay valor se **omite la columna** y queda NULL. En `basis` y
        // `yield_id` da igual, porque la cadena vacía se vuelve a leer como null en la ruta.
        val columnas = mutableListOf(
            "id", "user_id", "name", "grams", "kcal_per_100", "proteins_per_100", "carbs_per_100",
            "fat_per_100", "meal_type", "date", "created_at", "basis", "yield_id"
        )
        val valores = mutableListOf(
            id, userId, req.name, req.grams.toString(), req.kcalPer100.toString(),
            req.proteinsPer100.toString(), req.carbsPer100.toString(),
            req.fatPer100.toString(), req.mealType, req.date, now.toString(),
            req.basis ?: "", req.yieldId ?: ""
        )
        req.yieldFactor?.takeIf { it.isFinite() && it > 0.0 }?.let {
            columnas += "yield_factor"
            valores += it.toString()
        }
        // Las cuatro de origen van juntas o no van: media conversión guardada a medias no sirve para
        // deshacer nada, y dejarla entrar obligaría a comprobar cada una por separado al leerla.
        val origen = listOf(
            "src_kcal_per_100" to req.sourceKcalPer100,
            "src_proteins_per_100" to req.sourceProteinsPer100,
            "src_carbs_per_100" to req.sourceCarbsPer100,
            "src_fat_per_100" to req.sourceFatPer100
        )
        if (origen.all { (_, v) -> v != null && v.isFinite() && v >= 0.0 }) {
            origen.forEach { (columna, valor) ->
                columnas += columna
                valores += valor!!.toString()
            }
        }
        clientId?.let {
            columnas += "client_id"
            valores += it
        }

        // Posición: la nueva comida va al final de su tipo (Desayuno, Comida...) ese día. +1000.0 deja
        // hueco de sobra para que luego se pueda arrastrar cualquier otra entre dos filas existentes
        // sin tener que renumerar nada (la posición de una inserción a mano es la media de sus vecinas).
        val maxPosicion = turso.extractRows(
            turso.execute(
                "SELECT MAX(position) FROM meals WHERE user_id = ? AND date = ? AND meal_type = ?",
                listOf(userId, req.date, req.mealType)
            )
        ).firstOrNull()?.firstOrNull()?.toDoubleOrNull()
        columnas += "position"
        valores += ((maxPosicion ?: 0.0) + 1000.0).toString()

        // INSERT OR IGNORE solo cuando hay clientId: es entonces cuando existe una restricción que
        // puede saltar y cuando ignorar es lo correcto. Sin él, un INSERT normal, para que un fallo
        // real no se tape.
        val verbo = if (clientId != null) "INSERT OR IGNORE" else "INSERT"
        turso.execute(
            "$verbo INTO meals (${columnas.joinToString(", ")}) " +
                "VALUES (${columnas.joinToString(", ") { "?" }})",
            valores
        )

        // Sin clientId no hay nada que reconciliar: la fila es siempre nueva.
        if (clientId == null) return id

        // Puede ser el id que acabamos de insertar o el de la fila que ya estaba: en los dos casos es
        // el id correcto que el cliente tiene que usar para editar o borrar esta comida.
        val existente = turso.execute(
            "SELECT id FROM meals WHERE user_id = ? AND client_id = ? LIMIT 1",
            listOf(userId, clientId)
        )
        return turso.extractRows(existente).firstOrNull()?.firstOrNull() ?: id
    }

    suspend fun getUserMeals(userId: String, date: String): List<List<String?>> {
        val result = turso.execute(
            "SELECT name, grams, kcal_per_100, proteins_per_100, carbs_per_100, fat_per_100, meal_type, id, basis, yield_id, yield_factor, position FROM meals WHERE user_id = ? AND date = ? ORDER BY COALESCE(position, created_at) ASC",
            listOf(userId, date)
        )
        return turso.extractRows(result)
    }

    /**
     * Ingesta total por día desde `sinceDay` (inclusive), para el autoajuste
     * (doc/10-fundamento-cientifico.md §5). Solo devuelve días con comidas registradas: los días sin
     * registrar **no** cuentan como 0 kcal, que falsearía la media a la baja y haría creer al sistema
     * que el usuario gasta mucho más de lo real.
     */
    suspend fun getDailyIntake(userId: String, sinceDay: String): List<Pair<String, Double>> {
        val result = turso.execute(
            """
            SELECT date, SUM(grams * kcal_per_100 / 100.0) AS kcal
            FROM meals
            WHERE user_id = ? AND date >= ?
            GROUP BY date
            ORDER BY date ASC
            """.trimIndent(),
            listOf(userId, sinceDay)
        )
        return turso.extractRows(result).mapNotNull { row ->
            val day = row.getOrNull(0) ?: return@mapNotNull null
            val kcal = row.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
            day to kcal
        }
    }

    // Historial — últimos alimentos únicos usados
    suspend fun getFoodHistory(userId: String): List<List<String?>> {
        val result = turso.execute(
            """
            SELECT name, kcal_per_100, proteins_per_100, carbs_per_100, fat_per_100, basis, yield_id,
                   yield_factor, src_kcal_per_100, src_proteins_per_100, src_carbs_per_100, src_fat_per_100
            FROM meals
            WHERE user_id = ? AND id IN (
                SELECT id FROM meals WHERE user_id = ?
                GROUP BY name
                HAVING MAX(created_at)
            )
            ORDER BY created_at DESC
            LIMIT 30
            """.trimIndent(),
            listOf(userId, userId)
        )
        return turso.extractRows(result)
    }

    suspend fun deleteMeal(id: String, userId: String) {
        turso.execute("DELETE FROM meals WHERE id = ? AND user_id = ?", listOf(id, userId))
    }

    suspend fun updateMeal(id: String, userId: String, req: MealEntryRequest) {
        val factor = req.yieldFactor?.takeIf { it.isFinite() && it > 0.0 }
        // `yield_factor` es REAL, y pasar "" ahí **no** la deja a NULL: SQLite no puede convertir la
        // cadena vacía a número, así que la guarda como TEXT '' dentro de una columna numérica
        // (comprobado). Como aquí no hay nada que parametrizar cuando no hay factor, se escribe NULL
        // literal en el SQL y la columna queda limpia.
        val asignacionFactor = if (factor != null) "yield_factor = ?" else "yield_factor = NULL"
        // `meal_type` faltaba aquí: el cliente ya lo mandaba siempre, pero esta UPDATE lo ignoraba en
        // silencio, así que arrastrar una comida a otro tipo (Desayuno → Cena) nunca podía funcionar
        // aunque el resto del camino (endpoint, request) ya estuviera listo.
        //
        // `position` solo se escribe cuando el arrastre la manda: una edición normal (cambiar gramos,
        // por ejemplo) no debe reordenar nada, así que null aquí significa "no tocar".
        val posicion = req.position?.takeIf { it.isFinite() }
        val asignacionPosicion = if (posicion != null) ", position = ?" else ""
        turso.execute(
            "UPDATE meals SET grams = ?, kcal_per_100 = ?, proteins_per_100 = ?, carbs_per_100 = ?, " +
                "fat_per_100 = ?, basis = ?, yield_id = ?, meal_type = ?, $asignacionFactor" +
                "$asignacionPosicion WHERE id = ? AND user_id = ?",
            listOfNotNull(
                req.grams.toString(), req.kcalPer100.toString(),
                req.proteinsPer100.toString(), req.carbsPer100.toString(),
                req.fatPer100.toString(), req.basis ?: "", req.yieldId ?: "", req.mealType,
                factor?.toString(),
                posicion?.toString(),
                id, userId
            )
        )
    }

    // Favoritos
    suspend fun addFavorite(userId: String, name: String, kcalPer100: Double,
                            proteinsPer100: Double, carbsPer100: Double, fatPer100: Double) {
        val id = UUID.randomUUID().toString()
        turso.execute(
            "INSERT INTO food_favorites (id, user_id, name, kcal_per_100, proteins_per_100, carbs_per_100, fat_per_100, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(id, userId, name, kcalPer100.toString(), proteinsPer100.toString(),
                carbsPer100.toString(), fatPer100.toString(), System.currentTimeMillis().toString())
        )
    }

    suspend fun removeFavorite(userId: String, name: String) {
        turso.execute(
            "DELETE FROM food_favorites WHERE user_id = ? AND name = ?",
            listOf(userId, name)
        )
    }

    suspend fun getFavorites(userId: String): List<List<String?>> {
        val result = turso.execute(
            "SELECT name, kcal_per_100, proteins_per_100, carbs_per_100, fat_per_100 FROM food_favorites WHERE user_id = ? ORDER BY created_at DESC",
            listOf(userId)
        )
        return turso.extractRows(result)
    }

    suspend fun isFavorite(userId: String, name: String): Boolean {
        val result = turso.execute(
            "SELECT id FROM food_favorites WHERE user_id = ? AND name = ?",
            listOf(userId, name)
        )
        return turso.extractRows(result).isNotEmpty()
    }

    // ── Alimentos propios ───────────────────────────────────────────────────

    /**
     * Crea un alimento propio, o lo actualiza si ya existe uno con el mismo [barcode] para este
     * usuario.
     *
     * El "o actualiza" importa: sin él, escanear dos veces el mismo producto de verdad (porque la
     * primera vez la persona se equivocó al teclear un macro) crearía una segunda fila con el mismo
     * código de barras en vez de corregir la primera, y el índice único lo rechazaría con un error
     * que no dice nada útil.
     */
    /**
     * Crea un alimento propio, o lo corrige si ya existía uno igual, para que "editar" sea
     * literalmente volver a guardar con los datos cambiados.
     *
     * La clave para reconocer "ya existía" depende de si hay código de barras:
     * - **Con barcode**: se busca por `(user_id, barcode)`, como hasta ahora. Es el caso de un
     *   producto de Open Food Facts (escaneado o encontrado buscando: los dos llegan con el mismo
     *   EAN) cuyos datos no se fían y se corrigen.
     * - **Sin barcode**: se busca por `(user_id, name)` exacto. Es el caso de un genérico, una
     *   cadena de restaurante, o un alimento propio que ya se creó sin escanear nada — no hay EAN
     *   con el que enlazar, así que el nombre hace ese papel.
     *
     * Los dos caminos no se cruzan a propósito: si llega un barcode pero no hay fila con ese
     * barcode, se crea una fila nueva aunque ya exista una sin barcode con el mismo nombre, en vez
     * de adivinar que es "la misma" y fusionarlas. Fusionar por nombre sin que el barcode lo
     * confirme podría juntar dos alimentos distintos que solo coinciden en cómo se llaman.
     */
    suspend fun saveCustomFood(
        userId: String, name: String, kcalPer100: Double, proteinsPer100: Double,
        carbsPer100: Double, fatPer100: Double, barcode: String?
    ): String {
        val existente = if (barcode != null) {
            turso.extractRows(
                turso.execute(
                    "SELECT id FROM custom_foods WHERE user_id = ? AND barcode = ?",
                    listOf(userId, barcode)
                )
            ).firstOrNull()?.firstOrNull()
        } else {
            turso.extractRows(
                turso.execute(
                    "SELECT id FROM custom_foods WHERE user_id = ? AND barcode IS NULL AND name = ?",
                    listOf(userId, name)
                )
            ).firstOrNull()?.firstOrNull()
        }
        val id = existente ?: UUID.randomUUID().toString()
        if (existente != null) {
            turso.execute(
                "UPDATE custom_foods SET name = ?, kcal_per_100 = ?, proteins_per_100 = ?, " +
                    "carbs_per_100 = ?, fat_per_100 = ? WHERE id = ?",
                listOf(name, kcalPer100.toString(), proteinsPer100.toString(),
                    carbsPer100.toString(), fatPer100.toString(), id)
            )
        } else {
            // Turso no admite NULL como argumento, así que un barcode ausente no se manda como
            // valor: se omite la columna entera, igual que `goal_changed_at` en ProfileService.
            val columnaBarcode = if (barcode != null) ", barcode" else ""
            val valorBarcode = if (barcode != null) ", ?" else ""
            val argBarcode = listOfNotNull(barcode)
            turso.execute(
                "INSERT INTO custom_foods (id, user_id, name, kcal_per_100, proteins_per_100, " +
                    "carbs_per_100, fat_per_100$columnaBarcode, created_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?$valorBarcode, ?)",
                listOf(id, userId, name, kcalPer100.toString(), proteinsPer100.toString(),
                    carbsPer100.toString(), fatPer100.toString()) + argBarcode +
                    listOf(System.currentTimeMillis().toString())
            )
        }
        return id
    }

    suspend fun getCustomFoods(userId: String): List<List<String?>> {
        val result = turso.execute(
            "SELECT name, kcal_per_100, proteins_per_100, carbs_per_100, fat_per_100, barcode " +
                "FROM custom_foods WHERE user_id = ? ORDER BY created_at DESC",
            listOf(userId)
        )
        return turso.extractRows(result)
    }

    /** El alimento propio que se creó a partir de este código de barras, si existe. */
    suspend fun findCustomFoodByBarcode(userId: String, barcode: String): List<String?>? {
        val result = turso.execute(
            "SELECT name, kcal_per_100, proteins_per_100, carbs_per_100, fat_per_100, barcode " +
                "FROM custom_foods WHERE user_id = ? AND barcode = ?",
            listOf(userId, barcode)
        )
        return turso.extractRows(result).firstOrNull()
    }

    suspend fun deleteCustomFood(userId: String, name: String) {
        turso.execute(
            "DELETE FROM custom_foods WHERE user_id = ? AND name = ?",
            listOf(userId, name)
        )
    }
}