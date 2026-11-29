package com.gymsmart.gymsmart.nutrition

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Comprobaciones sobre la tabla de productos de cadenas de restauración.
 *
 * Los datos se generan desde los PDF oficiales (`tools/extraer_restaurantes.py`), y el extractor ya
 * valida lo que mete. Estos tests existen de todas formas por dos razones:
 *
 * 1. El CSV intermedio **se puede editar a mano**, y una corrección con el dedo torcido no debe
 *    llegar a producción.
 * 2. Hay invariantes que no son del extractor sino de la relación de esta tabla con el resto del
 *    código, y esos solo se pueden comprobar aquí. El importante es el de la conversión
 *    crudo/cocinado.
 */
class RestaurantFoodsTest {

    @Test
    fun la_tabla_no_se_queda_vacia() {
        // Una regeneración fallida deja la lista vacía sin que nada más se queje: la búsqueda
        // seguiría funcionando, solo que sin productos de cadena. Este es el único sitio donde eso
        // se nota.
        assertTrue(RESTAURANT_FOODS.size >= 500, "se esperaban al menos 500 productos de cadena")
        assertTrue(
            RESTAURANT_FOODS.map { it.brand }.distinct().size >= 4,
            "se esperaban al menos 4 cadenas"
        )
    }

    @Test
    fun cada_producto_dice_de_donde_sale() {
        // La promesa de la tabla es que cualquier fila se puede auditar contra la ficha oficial. Sin
        // fuente no se puede, y una fila sin fuente es indistinguible de un número inventado.
        for (f in RESTAURANT_FOODS) {
            assertTrue(f.source.isNotBlank(), "${f.brand} / ${f.name}: sin fuente")
            assertTrue(f.brand.isNotBlank(), "${f.name}: sin marca")
            assertTrue(f.name.isNotBlank(), "${f.brand}: producto sin nombre")
        }
    }

    @Test
    fun los_valores_caen_en_rangos_posibles() {
        for (f in RESTAURANT_FOODS) {
            val donde = "${f.brand} / ${f.name}"
            assertTrue(f.unitGrams in 5..2000, "$donde: peso de unidad imposible (${f.unitGrams} g)")
            assertTrue(f.kcalPerUnit > 0, "$donde: sin kcal")
            // 902 kcal/100 g es grasa pura: nada comestible pasa de ahí.
            assertTrue(f.kcalPer100 <= 902.0, "$donde: ${f.kcalPer100} kcal/100 g es imposible")
            assertTrue(
                minOf(f.proteinsPerUnit, f.carbsPerUnit, f.fatPerUnit) >= 0.0,
                "$donde: macro negativo"
            )
            // Los macros no pueden pesar más que la ración entera. Es la comprobación que caza un
            // peso de unidad mal leído, que es el número del que todo lo demás depende.
            val macros = f.proteinsPerUnit + f.carbsPerUnit + f.fatPerUnit
            assertTrue(
                macros <= f.unitGrams * 1.02,
                "$donde: los macros suman ${macros} g pero la ración pesa ${f.unitGrams} g"
            )
        }
    }

    @Test
    fun el_peso_de_la_unidad_reproduce_las_kcal_que_publica_la_cadena() {
        // Esta es la única defensa automática contra el error más fácil de cometer y más difícil de
        // ver: equivocarse en el peso de la unidad. Si el peso está mal, las kcal/100 g derivadas no
        // coinciden con las que publica la cadena y esto salta.
        //
        // El 3 % de margen está medido, no elegido: la peor desviación real de las 402 filas con
        // valor publicado es del 1,96 %, y son las salsas de 7 a 14 g, donde redondear el peso al
        // gramo ya supone ese 2 %.
        val conValorPublicado = RESTAURANT_FOODS.filter { it.publishedKcalPer100 != null }
        assertTrue(
            conValorPublicado.size >= 300,
            "se esperaban al menos 300 filas con kcal/100 g publicada, hay ${conValorPublicado.size}"
        )
        for (f in conValorPublicado) {
            val publicada = f.publishedKcalPer100!!
            val desvio = abs(f.kcalPer100 - publicada) / publicada
            assertTrue(
                desvio <= 0.03,
                "${f.brand} / ${f.name}: ${f.unitGrams} g dan ${f.kcalPer100} kcal/100 g " +
                    "pero la ficha publica $publicada (${(desvio * 100).toInt()}% de desvío)"
            )
        }
    }

    @Test
    fun no_hay_dos_productos_iguales_en_la_misma_cadena() {
        // Un nombre repetido rompe dos cosas a la vez: la búsqueda muestra dos filas idénticas, y
        // la exclusión de la conversión crudo/cocinado, que identifica el producto por su nombre,
        // deja de poder distinguirlos.
        val claves = RESTAURANT_FOODS.map { it.brand to normalizeFoodName(it.name).trim() }
        val repetidos = claves.groupBy { it }.filter { it.value.size > 1 }.keys
        assertTrue(repetidos.isEmpty(), "productos repetidos: $repetidos")
    }

    @Test
    fun la_exclusion_de_la_conversion_tapa_un_riesgo_real_y_medido() {
        // **Este test estaba mal planteado y no comprobaba nada.** Decía ser "el invariante central"
        // y recorría los 563 productos afirmando `isExcludedFromCooking(f.name)`. Pero esa función
        // empieza con `if (isRestaurantItem(name)) return true`, e `isRestaurantItem` pregunta si el
        // nombre está en esta misma tabla: para una fila de la tabla es cierto **por construcción**.
        // El test no podía fallar ni con los datos ni con el código roto.
        //
        // Lo que sí tiene contenido es medir la **exposición**: cuántos de estos productos recibirían
        // un factor crudo→cocinado si el cortocircuito no estuviera, es decir cuánto trabajo está
        // haciendo de verdad la exclusión. Si alguien reordena las comprobaciones de
        // `isExcludedFromCooking` y el cortocircuito deja de ir primero, este número se convierte en
        // conversiones mal aplicadas y el test lo dice.
        val expuestos = RESTAURANT_FOODS.filter { emparejadoCrudoPorNombre(it.name) != null }
        assertTrue(
            expuestos.size >= 40,
            "solo ${expuestos.size} productos encajarían con una regla de cocinado por su nombre; " +
                "se esperaban más de 40. Si la tabla ha cambiado tanto, revisa que la exclusión " +
                "siga haciendo falta antes de bajar este número"
        )
        // Y con el cortocircuito puesto, ninguno recibe factor.
        for (f in expuestos) {
            assertNull(
                findCookingYield(f.name),
                "${f.brand} / ${f.name}: encaja con «${emparejadoCrudoPorNombre(f.name)}» y la " +
                    "exclusión no lo ha parado"
            )
        }
    }

    /**
     * Con qué regla de [COOKING_YIELDS] encajaría [nombre] **si no existiera** la exclusión de
     * productos de cadena, o `null` si con ninguna.
     *
     * Repite a propósito el emparejado de `findCookingYield` **sin** su primera línea, que es la que
     * cortocircuita. Es la única forma de medir lo que la exclusión está tapando: preguntándole a la
     * función de verdad siempre sale `null`, y de ahí venía el test tautológico.
     */
    private fun emparejadoCrudoPorNombre(nombre: String): String? {
        val n = normalizeFoodName(nombre)
        return COOKING_YIELDS.firstOrNull { y ->
            y.keywords.any { phraseMatches(n, it) } && y.excludes.none { phraseMatches(n, it) }
        }?.id
    }

    @Test
    fun las_kcal_cuadran_con_los_macros_salvo_en_las_filas_marcadas() {
        // La comprobación central del extractor, repetida a este lado de la frontera CSV→Kotlin.
        // Antes no se podía hacer aquí porque la fibra se usaba para decidir y luego se tiraba; ahora
        // viaja en el modelo (ver `RestaurantFood.fiberPerUnit`) justo para esto.
        //
        // Importa porque el CSV se edita a mano: una corrección con el dedo torcido pasaba por el
        // generador y llegaba a compilar sin que nada volviera a mirar la coherencia energética.
        //
        // El margen es el mismo que usa el extractor para rechazar (35 % y 12 kcal de diferencia
        // absoluta a la vez), no el que usa para marcar: las filas entre el 12 % y el 35 % existen a
        // propósito, son incoherencias de las fichas oficiales y están documentadas con un aviso
        // encima de cada entrada en `RestaurantMenu.kt`.
        var marcadas = 0
        for (f in RESTAURANT_FOODS) {
            val reconstruidas = f.proteinsPerUnit * 4 + f.carbsPerUnit * 4 +
                f.fatPerUnit * 9 + f.fiberPerUnit * 2
            val diferencia = abs(reconstruidas - f.kcalPerUnit)
            if (diferencia >= 12.0 && diferencia / f.kcalPerUnit > 0.12) marcadas++
            assertTrue(
                diferencia < 12.0 || diferencia / f.kcalPerUnit <= 0.35,
                "${f.brand} / ${f.name}: declara ${f.kcalPerUnit} kcal pero sus macros " +
                    "reconstruyen ${reconstruidas.toInt()}, por encima del 35 % admitido"
            )
        }
        // Se fija el número de filas incoherentes para que una regeneración no las multiplique en
        // silencio: si suben mucho, o la ficha ha cambiado o el volcado se ha torcido.
        assertTrue(
            marcadas <= 55,
            "$marcadas filas con las kcal fuera del 12 %; eran 36 de 658. Revisa la extracción"
        )
    }

    @Test
    fun la_tabla_de_cadenas_no_le_quita_la_conversion_a_un_generico() {
        // La exclusión va por nombre, así que un producto de cadena que se llame igual que un
        // genérico se lo lleva por delante. Hoy hay ocho colisiones (Bacon, Cebolla, Tomate,
        // Mayonesa, Plátano) y ninguna hace daño: "bacon" ya estaba en GLOBAL_EXCLUDES y las otras
        // no tienen factor.
        //
        // Pero el día que una cadena publique un "Arroz" o una "Patata", el genérico perdería su
        // conversión **en silencio**. Este test convierte ese accidente futuro en un fallo de
        // compilación.
        // "Alitas de pollo" no está en la lista a propósito: el genérico existe, pero no tiene
        // factor propio en [COOKING_YIELDS] —solo lo tienen la pechuga y el muslo—, así que no hay
        // nada que pueda perder.
        for (nombre in listOf(
            "Pechuga de pollo", "Muslo de pollo",
            "Arroz blanco", "Arroz integral", "Patata"
        )) {
            assertNotNull(
                findCookingYield(nombre),
                "el genérico «$nombre» ha perdido su factor crudo→cocinado: " +
                    "¿hay un producto de cadena que se llama igual?"
            )
        }
    }

    @Test
    fun se_encuentra_un_producto_por_su_nombre() {
        val whopper = matchingRestaurantFoods("whopper")
        assertTrue(whopper.isNotEmpty(), "no se encuentra el Whopper")
        assertTrue(whopper.all { it.brand == "Burger King" })
    }

    @Test
    fun se_encuentra_la_carta_de_una_cadena_escribiendo_la_marca() {
        // Es la forma natural de buscar cuando sabes dónde has comido pero no cómo se llamaba lo que
        // pediste. Por eso `relevanceFor` mira también la marca y no solo el nombre.
        val carta = matchingRestaurantFoods("burger king")
        assertTrue(carta.size >= 50, "solo ${carta.size} productos para «burger king»")
        assertEquals(setOf("Burger King"), carta.map { it.brand }.toSet())
    }

    @Test
    fun un_generico_gana_a_un_producto_de_cadena_cuando_se_busca_lo_generico() {
        // Los productos de cadena entran **sin empujón** a propósito (ver RESTAURANT_BOOST): quien
        // busca "alitas de pollo" quiere el alimento, no la ración de una cadena concreta. Quien
        // quiere la de la cadena escribe su nombre, y entonces gana por coincidencia exacta.
        val orden = rankFoodResults(
            query = "alitas de pollo",
            generics = matchingGenerics("alitas de pollo"),
            branded = emptyList<Pair<String?, String>>(),
            toGeneric = { "GENERICO:${it.name}" },
            restaurants = matchingRestaurantFoods("alitas de pollo"),
            toRestaurant = { "CADENA:${it.brand}:${it.name}" }
        )
        assertTrue(orden.isNotEmpty(), "la búsqueda no devolvió nada")
        assertTrue(
            orden.first().startsWith("GENERICO:"),
            "lo primero debería ser el alimento genérico, y fue ${orden.first()}"
        )
        assertTrue(
            orden.any { it.startsWith("CADENA:") },
            "los productos de cadena deberían salir también, más abajo"
        )
    }

    @Test
    fun buscar_el_nombre_exacto_de_un_producto_de_cadena_lo_pone_primero() {
        val orden = rankFoodResults(
            query = "whopper",
            generics = matchingGenerics("whopper"),
            branded = listOf<Pair<String?, String>>("Whopper salsa barbacoa" to "MARCA"),
            toGeneric = { "GENERICO:${it.name}" },
            restaurants = matchingRestaurantFoods("whopper"),
            toRestaurant = { "CADENA:${it.name}" }
        )
        assertEquals("CADENA:Whopper", orden.first())
    }

    @Test
    fun isRestaurantItem_es_conservador() {
        // Se compara el nombre completo normalizado, no por palabras sueltas, para que un producto
        // envasado no quede excluido de la conversión por parecerse de lejos a una entrada de carta.
        assertTrue(isRestaurantItem("Whopper"))
        assertTrue(isRestaurantItem("  whopper  "), "debería tolerar espacios y mayúsculas")
        assertFalse(isRestaurantItem("Whopper de la abuela"))
        assertFalse(isRestaurantItem("Pan de molde integral"))
        assertFalse(isRestaurantItem(null))
        assertFalse(isRestaurantItem("   "))
    }

    @Test
    fun las_kcal_por_100_se_derivan_de_la_unidad() {
        // El Whopper es el caso que mejor lo ilustra: 289 g publicados y 643 kcal publicadas por
        // ración dan 222,5 kcal/100 g, y no puede haber un segundo número discrepante para lo mismo
        // —que es justo el fallo de Open Food Facts, con 228, 245 y 284 para esta hamburguesa—.
        val whopper = RESTAURANT_FOODS.first { it.brand == "Burger King" && it.name == "Whopper" }
        assertEquals(289, whopper.unitGrams)
        assertEquals(643.0, whopper.kcalPerUnit)
        assertFalse(whopper.unitGramsIsDerived, "Burger King publica el peso, no se deriva")
        assertEquals(222.5, whopper.kcalPer100, 0.1)
        assertEquals(10.5, whopper.proteinsPer100, 0.1)
    }

    @Test
    fun la_racion_por_defecto_es_una_unidad() {
        // Nadie pesa 100 g de hamburguesa: se come una. La ración viaja en los mismos campos que usa
        // un producto de marca, así que el botón sale igual sin duplicar nada.
        for (f in RESTAURANT_FOODS) {
            assertEquals(f.unitGrams, f.portion.grams)
            assertTrue(f.portion.label.isNotBlank())
        }
    }

    @Test
    fun ningun_nombre_pasa_del_limite_que_acepta_el_servidor() {
        // `MAX_NAME_LENGTH = 120` en server/.../routes/NutritionRoutes.kt. Un producto con el nombre
        // más largo se puede buscar y seleccionar, pero al pulsar "Añadir" el servidor lo rechaza y
        // el usuario ve un error genérico sin explicación: un producto visible e irregistrable.
        //
        // Hubo uno de **163 caracteres**, porque una nota al pie del PDF de Five Guys se pegó como
        // nombre. Es el test más barato de todo el fichero y habría cazado aquello solo.
        for (f in RESTAURANT_FOODS) {
            assertTrue(
                f.name.length <= 120,
                "${f.brand} / «${f.name}»: ${f.name.length} caracteres, y el servidor no deja " +
                    "guardar más de 120"
            )
        }
    }

    @Test
    fun los_nombres_no_arrastran_titulos_ni_se_repiten() {
        // Los dos defectos de nombre que produjo la extracción, cada uno con su test.
        //
        // 1. Trozos de cabecera en MAYÚSCULAS dentro del nombre: cuando una categoría del PDF de
        //    Taco Bell tiene una sola variante, el título y la fila de datos van en la misma línea
        //    ("NACHOS FIRE Nachos Fire 198 196 ..."), y el producto acababa archivado bajo la
        //    categoría del producto anterior. Nueve filas.
        // 2. Tartamudeo: "Chocoball Chocoball", "Aquarius Aquarius".
        //
        // Se admiten las siglas reales de la carta (CBK, XXL, BBQ, BLT), que son de dos o tres
        // letras; lo que no se admite son dos palabras largas seguidas en mayúsculas.
        val siglasAdmitidas = setOf("CBK", "XXL", "BBQ", "BLT", "KFC")
        for (f in RESTAURANT_FOODS) {
            val palabras = f.name.split(" ").filter { it.isNotEmpty() }
            val gritadas = palabras.filter {
                it.length >= 4 && it.any { c -> c.isLetter() } &&
                    it.all { c -> !c.isLetter() || c.isUpperCase() } && it !in siglasAdmitidas
            }
            assertTrue(
                gritadas.size < 2,
                "${f.brand} / «${f.name}»: lleva un trozo de cabecera dentro del nombre ($gritadas)"
            )
            val repetida = palabras.zipWithNext().firstOrNull { (a, b) -> a.equals(b, true) }
            assertNull(
                repetida,
                "${f.brand} / «${f.name}»: repite una palabra seguida ($repetida)"
            )
        }
    }

    @Test
    fun hay_alias_donde_el_nombre_comercial_no_se_entiende() {
        // KFC abrevia la receta en el nombre: "CR" es crujiente y "OR" original. Nadie busca "3
        // tiras de pechuga CR", así que el nombre desplegado entra como alias.
        //
        // Este test existe porque **esos alias fueron código muerto sin que nada lo notara**: las
        // cuatro líneas del extractor que los generan llevaron un byte 0x08 (retroceso) en lugar de
        // la secuencia `\b`, de modo que el regex buscaba un carácter que nunca aparece. Resultado:
        // cero alias en los 563 productos, la rama de alias de `relevanceFor` convertida en código
        // muerto, y el razonamiento de `RESTAURANT_BOOST` apoyado en algo que no existía.
        val conAlias = RESTAURANT_FOODS.filter { it.aliases.isNotEmpty() }
        assertTrue(
            conAlias.size >= 10,
            "solo ${conAlias.size} productos con alias; los de KFC abreviados en CR/OR deberían " +
                "traer su nombre desplegado"
        )
        val abreviados = RESTAURANT_FOODS.filter { f ->
            f.brand == "KFC" && f.name.split(" ").any { it == "CR" || it == "OR" }
        }
        for (f in abreviados) {
            assertTrue(
                f.aliases.any { it.contains("crujiente", true) || it.contains("original", true) },
                "${f.name}: sin alias que despliegue la abreviatura"
            )
        }
        // Y que el alias sirva de verdad para encontrarlo, no solo que exista.
        assertTrue(
            matchingRestaurantFoods("tiras de pechuga crujiente").isNotEmpty(),
            "los alias no hacen encontrable el producto"
        )
    }

    @Test
    fun buscar_una_cadena_devuelve_sus_platos_antes_que_sus_condimentos() {
        // Buscar "burger king" daba `Bacon, Gofre, Tomate, Cebolla` y el Whopper en quinto lugar:
        // todos los productos de la cadena empatan a casi 1000 porque la marca coincide exacta, así
        // que el orden lo decidía el desempate, y era la longitud del nombre.
        val carta = rankFoodResults(
            query = "burger king",
            generics = matchingGenerics("burger king"),
            branded = emptyList<Pair<String?, RestaurantFood>>(),
            toGeneric = { error("no hay genéricos que se llamen así") },
            restaurants = matchingRestaurantFoods("burger king"),
            toRestaurant = { it }
        )
        assertTrue(carta.size >= 50, "solo ${carta.size} productos para «burger king»")
        val primeros = carta.take(5)
        assertTrue(
            primeros.all { it.kcalPerUnit >= 300 },
            "los primeros resultados de una cadena deberían ser platos y son " +
                primeros.joinToString { "${it.name} (${it.kcalPerUnit.toInt()} kcal)" }
        )
        // Y una coincidencia por nombre tiene que seguir ganando a la carta entera de una marca.
        val porNombre = rankFoodResults(
            query = "whopper",
            generics = emptyList(),
            branded = emptyList<Pair<String?, RestaurantFood>>(),
            toGeneric = { error("sin genéricos") },
            restaurants = matchingRestaurantFoods("whopper"),
            toRestaurant = { it }
        )
        assertEquals("Whopper", porNombre.first().name)
    }

    @Test
    fun un_generico_gana_en_todas_las_consultas_que_son_su_nombre() {
        // La versión anterior de este invariante se probaba con **una sola** consulta elegida a
        // mano ("alitas de pollo"), y pasaba porque el genérico se llama exactamente así. Barriendo
        // los 137 nombres aparecían dos que no cumplían: "huevo" devolvía el huevo de Five Guys (182
        // kcal/100 g) por delante de "Huevo entero" (143), y "chocolate" el sirope de batido por
        // delante del chocolate negro. Un +27 % de kcal por elegir el primer resultado.
        //
        // La causa no era el boost sino el nombre: los ingredientes de Five Guys entraban con una
        // sola palabra ("Huevo", "Chocolate"), ganaban por coincidencia exacta y el genérico, que se
        // llama "Huevo entero", no podía igualarla. Se arregló anteponiéndoles su sección.
        val perdidos = mutableListOf<String>()
        for (g in GENERIC_FOODS) {
            val consulta = g.name.lowercase()
            val orden = rankFoodResults(
                query = consulta,
                generics = matchingGenerics(consulta),
                branded = emptyList<Pair<String?, String>>(),
                toGeneric = { "GENERICO:${it.name}" },
                restaurants = matchingRestaurantFoods(consulta),
                toRestaurant = { "CADENA:${it.brand}/${it.name}" }
            )
            val primero = orden.firstOrNull() ?: continue
            if (!primero.startsWith("GENERICO:")) perdidos.add("«$consulta» -> $primero")
        }
        assertTrue(
            perdidos.isEmpty(),
            "un producto de cadena se ha colado por delante del alimento genérico en " +
                "${perdidos.size} consultas: ${perdidos.take(6)}"
        )
    }

    @Test
    fun ninguna_variante_tiene_los_numeros_de_otra() {
        // Dos filas con los mismos números dentro de una cadena son casi siempre un copia-pega de la
        // ficha oficial. Pasó dos veces: `Crispy Sasuke` traía los macros de `King Fusion Naruto`
        // (un sándwich de pollo con 37,7 g de azúcar) y `Mini Sundae Chocolate Blanco` copiaba la
        // fila del sundae grande, 145 g en vez de 88.
        //
        // Ninguna comprobación de una sola fila puede verlo: los dos son internamente coherentes y
        // Atwater cuadra al 0,3 %. Solo se delatan al compararlos entre sí.
        //
        // Se admite compartir ficha cuando los nombres tienen alguna palabra en común, que es el
        // caso legítimo: los dos sabores de Red Bull, o el "Menú" que trae solo el plato.
        val porNumeros = RESTAURANT_FOODS.groupBy {
            listOf(it.brand, it.unitGrams, it.kcalPerUnit, it.proteinsPerUnit,
                   it.carbsPerUnit, it.fatPerUnit)
        }
        for ((_, grupo) in porNumeros.filter { it.value.size > 1 }) {
            val palabras = grupo.map { normalizeFoodName(it.name).split(" ").toSet() }
            val comunes = palabras.reduce { a, b -> a intersect b }
            assertTrue(
                comunes.isNotEmpty(),
                "estos productos sin relación tienen los mismos números, así que uno los tiene " +
                    "prestados: " + grupo.joinToString { "${it.brand}/${it.name}" }
            )
        }
    }

    @Test
    fun los_pesos_derivados_estan_marcados_como_tales() {
        // Un dato calculado y un dato publicado no valen lo mismo, y confundirlos es lo que luego
        // nadie puede auditar. Burger King y Taco Bell publican el peso; KFC y Five Guys no.
        val porMarca = RESTAURANT_FOODS.groupBy { it.brand }
        for ((marca, esperado) in listOf(
            "Burger King" to false, "Taco Bell" to false,
            "KFC" to true, "Five Guys" to true
        )) {
            val productos = porMarca[marca] ?: continue
            assertTrue(
                productos.all { it.unitGramsIsDerived == esperado },
                "$marca: se esperaba unitGramsIsDerived=$esperado en todos sus productos"
            )
        }
    }
}
