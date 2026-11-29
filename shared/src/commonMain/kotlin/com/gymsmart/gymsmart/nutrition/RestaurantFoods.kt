package com.gymsmart.gymsmart.nutrition

// ─────────────────────────────────────────────────────────────────────────────────────────────────
//  Este fichero SÍ se edita a mano: es el modelo y la búsqueda.
//
//  Los datos viven en `RestaurantMenu.kt`, que está generado y no se toca. La cadena completa es:
//
//      PDF oficial de la cadena
//        └─ tools/extraer_restaurantes.py  →  tools/restaurantes.csv   (revisable, va al repo)
//             └─ tools/gen_restaurantes.py →  RestaurantMenu.kt        (generado, no se toca)
//
//  A diferencia de `GenericFoods.kt`, que lleva modelo y datos en el mismo fichero generado, aquí
//  están separados: son 589 productos y el modelo arrastra la explicación de por qué esta capa
//  existe. Mantener esa prosa dentro de una cadena de Python la volvería intocable.
// ─────────────────────────────────────────────────────────────────────────────────────────────────

/**
 * Productos de cadenas de restauración: la tercera capa de datos, la que no tiene ni Open Food Facts
 * ni la USDA.
 *
 * ## Por qué hace falta una capa aparte
 *
 * Open Food Facts es una base de **productos envasados indexados por código de barras**. Una Big Mac
 * no está envasada, así que no tiene EAN, así que no entra en su modelo: no es un hueco en sus datos,
 * es su diseño. Su propio proyecto de comida rápida lo reconoce — *"most fast food products don't
 * have a barcode"*. Medido el 2026-11-29 contra la API real:
 *
 * - `brands:"mcdonald's" countries:"en:spain"` devuelve **0 resultados**. Como [FoodService] filtra
 *   por España, un producto de cadena es literalmente inencontrable.
 * - Las 26 fichas de "Big Mac" que sí existen en OFF son códigos de tienda inventados
 *   (`2000000002603`, `07622222`), sin país, duplicadas y **contradictorias entre ellas**: 228, 245 y
 *   284 kcal/100 g para la misma hamburguesa, un 25 % de diferencia. Quitar el filtro de país para
 *   "que salga algo" mostraría tres Big Macs distintas y el usuario elegiría una al azar: peor que no
 *   mostrar nada, porque un dato falso con aspecto de dato bueno no se detecta.
 *
 * Y los genéricos de la USDA tampoco sirven: son alimentos en base cruda, y aquí no hay nada crudo ni
 * nada genérico. Una Big Mac es una receta concreta de una cadena concreta en un país concreto.
 *
 * ## De dónde salen los números
 *
 * **Solo de la ficha oficial publicada por la propia cadena para España.** Nunca de un tercero. Esto
 * no es celo burocrático: para la Big Mac circulan 544, 521 y 480 kcal según quién la cite, y OFF da
 * tres valores más. Cada fila lleva su [RestaurantFood.source] con la fecha de consulta, y
 * `RestaurantFoodsTest` falla si alguna fila no la trae — la trazabilidad está forzada por el
 * compilador y los tests, no por la buena voluntad de quien edite el CSV.
 *
 * Las recetas de cadena **cambian** (y cambian por país), así que la fecha no es decorativa: es lo
 * que permite saber cuándo toca revisar la tabla.
 *
 * ## Por qué el dato se guarda por unidad y no por 100 g
 *
 * Porque es como se come y como lo publica la cadena: nadie pesa 100 g de hamburguesa, se come *una*.
 * Las kcal/100 g se **derivan** de la unidad ([kcalPer100] y compañía), y así no puede haber dos
 * números discrepantes para lo mismo — que es exactamente el fallo de OFF descrito arriba.
 *
 * Cuando la cadena publica además el valor por 100 g, se guarda en [publishedKcalPer100] **solo para
 * auditarlo**: un test comprueba que el derivado coincide con el publicado. Es la única defensa
 * automática contra el número más fácil de teclear mal, el peso de la unidad, que es justo el que OFF
 * tiene mal de tres formas distintas.
 *
 * ## Por qué nunca se les aplica la conversión crudo/cocinado
 *
 * Un producto de cadena ya viene terminado: no tiene base cruda, así que ningún factor de
 * [COOKING_YIELDS] tiene sentido sobre él. El riesgo es real y no teórico: la conversión se decide
 * **solo por el nombre del producto**, así que un "Pollo McCrispy" entraría por la regla del pollo y
 * la app ofrecería convertirlo. Por eso [isExcludedFromCooking] consulta esta tabla, y lo hace en ese
 * único punto a propósito: así quedan cubiertos de una vez todos los sitios que deciden sobre la
 * conversión, incluidos los que solo tienen el nombre guardado de una comida ya registrada.
 */
data class RestaurantFood(
    /** Como lo llama la cadena en su carta: "Big Mac", "McPollo". */
    val name: String,
    /** La cadena. Se muestra donde un producto de marca muestra su marca. */
    val brand: String,
    /**
     * Lo que pesa una unidad servida, en gramos.
     *
     * Es el número más delicado de la tabla: de él dependen todos los valores por 100 g, y es justo
     * el que Open Food Facts tiene mal de tres formas distintas para la misma hamburguesa.
     */
    val unitGrams: Int,
    /**
     * true si [unitGrams] **no** lo publica la cadena y se ha calculado.
     *
     * Burger King y Taco Bell publican el peso de la ración, así que ahí es `false`. KFC y Five Guys
     * no lo publican, pero publican los valores por ración **y** por 100 g, y el peso sale de
     * dividirlos: 666 kcal por ración ÷ 314 kcal/100 g × 100 = 212 g.
     *
     * Eso es aritmética sobre dos datos oficiales, no una estimación, pero arrastra el redondeo de
     * los dos. **Cuánto, exactamente, depende de la cadena**, y la primera versión de esta nota se
     * quedó corta al decir "alrededor de un 1 %":
     *
     * - En **KFC** la derivación es excelente: el peso sale igual desde los cuatro macros, con una
     *   desviación mediana del 0,01 % y máxima de 0,4 g. Que los cuatro coincidan convierte la
     *   derivación en su propia comprobación.
     * - En **Five Guys** la ficha redondea a dos cifras significativas ("17", "6,5"), así que
     *   derivar desde las kcal y derivar desde la proteína pueden discrepar hasta un **12-15 %** en
     *   los productos pequeños y en los cafés (`Cappuccino`: 242 g por kcal frente a 205 g por
     *   proteína). El peso que se guarda es siempre el derivado de las kcal; los macros no se
     *   escalan, se copian del bloque por ración, así que esa incertidumbre afecta **solo al
     *   gramaje que se muestra**, no a los macros que se registran.
     *
     * Se marca porque un dato calculado y un dato publicado no valen lo mismo, y confundirlos es la
     * clase de cosa que luego nadie puede auditar.
     */
    val unitGramsIsDerived: Boolean = false,
    val kcalPerUnit: Double,
    val proteinsPerUnit: Double,
    val carbsPerUnit: Double,
    val fatPerUnit: Double,
    /**
     * Fibra por unidad, cuando la cadena la publica (Burger King y Five Guys sí, KFC y Taco Bell no,
     * y entonces vale 0).
     *
     * La app todavía no la usa para nada, y viaja de todas formas por una razón concreta: la
     * comprobación central del extractor es reconstruir la energía desde los macros, y **la fibra
     * aporta 2 kcal/g** según el Anexo XIV del Reglamento (UE) 1169/2011. Sin ella, esa comprobación
     * no se podía repetir a este lado de la frontera CSV→Kotlin, así que el dato se usaba para
     * decidir y luego se tiraba. Con ella, `RestaurantFoodsTest` puede volver a hacerla donde
     * importa, que es sobre lo que de verdad se compila.
     */
    val fiberPerUnit: Double = 0.0,
    /**
     * Quién publica el dato y cuándo se consultó, p. ej. "McDonald's España, ficha oficial,
     * consultada 2026-11-29". Obligatorio: un test falla si está en blanco.
     */
    val source: String,
    /**
     * Cómo se nombra la ración en la interfaz. Casi siempre "1 unidad", pero hay productos que se
     * sirven en tamaños ("1 ración mediana") y la etiqueta tiene que decir cuál es.
     */
    val unitLabel: String = "1 unidad",
    /**
     * Las kcal/100 g **tal como las publica la cadena**, si las publica. No se usan para calcular
     * nada.
     *
     * **Lo que comprueba y lo que no.** Una versión anterior de esta nota decía que era "la única
     * defensa automática contra un [unitGrams] mal teclado". Era falso, y conviene que quede dicho
     * por qué, porque es un error de razonamiento fácil de repetir:
     *
     * - En KFC y Five Guys el peso **se derivó** de `kcalPorUnidad / kcalPor100 × 100`, así que
     *   comprobar que `kcalPer100 == publishedKcalPer100` es una **identidad algebraica**.
     * - En Taco Bell las kcal por unidad **se calcularon** como `kcalPor100 × peso/100`: la misma
     *   circularidad al revés.
     * - En Burger King, las únicas filas donde peso y kcal son dos datos publicados e
     *   independientes —y por tanto las únicas donde la comprobación tendría contenido—, la ficha
     *   no publica el valor por 100 g y este campo es `null`.
     *
     * Lo único que detecta de verdad es una **edición a mano del CSV** que cambie el peso sin tocar
     * las kcal, que no es poco pero no es lo que prometía. Quien quiera comprobar el peso de verdad
     * tiene que cruzarlo contra algo independiente: la reconstrucción energética desde los macros
     * (ver [fiberPerUnit]), el kJ de la ficha, o la coherencia con las demás variantes del mismo
     * producto. Las tres están en `tools/extraer_restaurantes.py`.
     */
    val publishedKcalPer100: Double? = null,
    /**
     * Otras formas de buscarlo. Aquí importan más que en los genéricos, porque el nombre comercial no
     * es como se busca: a la Big Mac se llega escribiendo "hamburguesa mcdonalds", y a las patatas
     * "patatas fritas mcdonalds". Sin alias, un producto de cadena solo lo encuentra quien ya sabe
     * cómo se llama exactamente.
     */
    val aliases: List<String> = emptyList(),
) {
    /** kcal por 100 g, derivadas de la unidad. Ver la nota de la clase sobre por qué se derivan. */
    val kcalPer100: Double get() = per100(kcalPerUnit)
    val proteinsPer100: Double get() = per100(proteinsPerUnit)
    val carbsPer100: Double get() = per100(carbsPerUnit)
    val fatPer100: Double get() = per100(fatPerUnit)

    private fun per100(perUnit: Double): Double =
        if (unitGrams > 0) perUnit * 100.0 / unitGrams else 0.0

    /** La ración que se ofrece en la interfaz, en el mismo formato que usan los genéricos. */
    val portion: FoodPortion get() = FoodPortion(unitLabel, unitGrams)
}

/**
 * Lo que se le suma a un producto de cadena sobre un producto de marca con el mismo encaje.
 *
 * **Cero, a propósito.** Un genérico sí lleva empujón ([GENERIC_BOOST]) porque buscando "arroz" lo
 * que se quiere es arroz y no unas tortitas de arroz. Aquí no aplica el mismo razonamiento: buscando
 * "hamburguesa" lo más probable es que se quiera la hamburguesa genérica, no una Big Mac. Un producto
 * de cadena no necesita ayuda cuando se le busca por su nombre, porque entonces gana por coincidencia
 * exacta (1000 puntos) sin ningún empujón; y cuando no se le busca por su nombre, adelantar al
 * genérico sería justo lo contrario de lo que se quiere.
 *
 * Lo que de verdad hace encontrable un producto de cadena son sus [RestaurantFood.aliases], no un
 * número que lo suba a la fuerza.
 */
internal const val RESTAURANT_BOOST = 0

/**
 * Relevancia de un producto de cadena, contando su nombre, sus alias y **la cadena**.
 *
 * Incluir la marca es la diferencia con los genéricos: "mcdonalds" tiene que devolver la carta de
 * McDonald's, igual que buscar "hacendado" devuelve productos de Hacendado. Es la forma natural de
 * buscar cuando sabes dónde has comido pero no cómo se llama lo que pediste.
 */
fun RestaurantFood.relevanceFor(query: String): Int = searchRankFor(query).first

/**
 * Puntuación y criterio de desempate de un producto de cadena: `(relevancia, desempate)`.
 *
 * **Por qué el desempate no puede ser la longitud del nombre, como en los genéricos.** Buscar
 * "burger king" hace que `searchRelevance(brand, query)` dé la coincidencia exacta —casi 1000— a
 * **los 185 productos de la cadena a la vez**, así que la puntuación no ordena nada y todo lo decide
 * el desempate. Con la longitud del nombre, el resultado medido era: *Bacon, Gofre, Tomate, Cebolla*
 * y el Whopper en quinto lugar. Buscar una hamburguesería devolvía sus condimentos.
 *
 * Así que una coincidencia que viene **solo de la marca** se trata aparte: entra en su propio
 * escalón, por debajo de cualquier coincidencia por nombre, y dentro de ese escalón manda la ración
 * más calórica, que es un buen indicio de "plato" frente a "acompañamiento". Buscando "burger king"
 * salen primero las hamburguesas; buscando "whopper" sigue ganando el Whopper por su nombre.
 */
fun RestaurantFood.searchRankFor(query: String): Pair<Int, Int> {
    val q = normalizeFoodName(query).trim()
    val marca = normalizeFoodName(brand).trim()
    val mencionaMarca = marca.isNotEmpty() && q.contains(marca)
    // Lo que queda de la consulta al quitarle la marca, para que "burger king whopper" encuentre el
    // Whopper por su nombre. Se resta en vez de probar "marca + nombre" contra la consulta, que era
    // el error de la primera versión: "Burger King Bacon" **empieza por** "burger king", así que
    // cualquier búsqueda de la marca puntuaba como coincidencia de nombre y los 185 productos
    // entraban en el escalón alto. El resultado medido era «Bacon, Gofre, Tomate, Cebolla» y el
    // Whopper quinto.
    val resto = if (mencionaMarca) q.replace(marca, " ").split(' ')
        .filter { it.isNotEmpty() }.joinToString(" ") else q

    val porNombre = maxOf(
        searchRelevance(name, q),
        if (resto.isNotEmpty() && resto != q) searchRelevance(name, resto) else 0,
        aliases.maxOfOrNull {
            maxOf(
                searchRelevance(it, q),
                if (resto.isNotEmpty() && resto != q) searchRelevance(it, resto) else 0
            )
        } ?: 0
    )
    if (porNombre > 0) return porNombre to name.length
    if (!mencionaMarca) return 0 to name.length
    // El desempate va en negativo porque `rankFoodResults` lo ordena de menor a mayor.
    return RESTAURANT_BRAND_ONLY_SCORE to -kcalPerUnit.toInt()
}

/**
 * Techo de puntuación de una coincidencia que solo encaja con la marca.
 *
 * 120 queda por debajo del escalón más flojo de [searchRelevance] que aún significa algo (150,
 * "todas las palabras presentes plegando plurales"), así que cualquier producto cuyo **nombre**
 * tenga algo que ver con lo buscado adelanta a la carta entera de una cadena que solo coincide por
 * su rótulo.
 */
private const val RESTAURANT_BRAND_ONLY_SCORE = 120

/** Los productos de cadena que encajan con la consulta, ya filtrados. */
fun matchingRestaurantFoods(query: String): List<RestaurantFood> =
    RESTAURANT_FOODS.filter { it.relevanceFor(query) > 0 }

/**
 * true si [productName] es un producto de una cadena de restauración.
 *
 * Se compara el nombre **normalizado y completo**, no por palabras sueltas: es deliberadamente
 * conservador para que un producto envasado cualquiera no quede excluido de la conversión
 * crudo/cocinado por parecerse de lejos a una entrada de la carta.
 *
 * Solo por nombre, sin la marca, porque tiene que funcionar también donde la marca no está
 * disponible: una comida ya registrada guarda el nombre, y es ahí donde se vuelve a decidir si
 * aplicar un factor (ver `NutritionService`). Si una ficha de OFF se llama exactamente igual que una
 * entrada de la carta, excluirla también es lo correcto: es la misma comida, y tampoco tiene base
 * cruda.
 */
fun isRestaurantItem(productName: String?): Boolean {
    val normalized = normalizeFoodName(productName ?: return false).trim()
    if (normalized.isEmpty()) return false
    return normalized in RESTAURANT_NAME_KEYS
}

/**
 * Los nombres de la carta ya normalizados, para que [isRestaurantItem] sea una consulta y no un
 * recorrido.
 *
 * Importa porque [isRestaurantItem] no se llama una vez: cuelga de [isExcludedFromCooking], que
 * cuelga de [findCookingYield], y eso se evalúa **una vez por fila** al reconstruir el historial de
 * comidas (`NutritionService.getHistory`). Recorrer las 563 entradas normalizando cada nombre salían
 * decenas de miles de normalizaciones con su `StringBuilder` por cada carga del diario; medido, la
 * llamada pasaba de ~0,10 ms a ~0,29 ms, y en un móvil de gama media eso se multiplica.
 *
 * `by lazy` y no una constante porque la tabla no debe inicializarse al arrancar la app: solo se
 * toca al entrar en nutrición.
 */
private val RESTAURANT_NAME_KEYS: Set<String> by lazy {
    RESTAURANT_FOODS.mapTo(HashSet(RESTAURANT_FOODS.size)) { normalizeFoodName(it.name).trim() }
}
