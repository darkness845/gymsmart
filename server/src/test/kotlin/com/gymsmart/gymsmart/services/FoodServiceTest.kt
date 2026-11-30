package com.gymsmart.gymsmart.services

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests del saneado de los datos de Open Food Facts y de la energía del Anexo XIV.
 *
 * Son los primeros tests del módulo `server`. Hasta ahora solo existía el esqueleto
 * `ApplicationTest`, y la auditoría del 2026-11-27 (doc/13) señaló esto como el hueco de test más
 * rentable del proyecto: toda la capa de datos de alimentos estaba sin cubrir.
 *
 * Los productos de los casos son **reales**, descargados de OFF-España durante esa auditoría, con su
 * EAN en el nombre del test para poder volver a comprobarlos.
 */
class FoodServiceTest {

    private fun nutr(
        kcal: Double? = null,
        p: Double? = null,
        c: Double? = null,
        g: Double? = null,
        fibra: Double? = null,
        alcohol: Double? = null,
        polioles: Double? = null
    ) = Nutriments(
        energy_kcal_100g = kcal, proteins_100g = p, carbohydrates_100g = c, fat_100g = g,
        fiber_100g = fibra, alcohol_100g = alcohol, polyols_100g = polioles
    )

    private fun producto(n: Nutriments?, nombre: String = "X") =
        Product(product_name = nombre, nutriments = n)

    // ── Energía del Anexo XIV ────────────────────────────────────────────────

    @Test
    fun la_fibra_se_cobra_a_2_kcal_por_gramo_y_no_a_4() {
        // Wasa "Fibres" (EAN 7300400481588): 333 kcal de etiqueta. 4/4/9 da 281, un -15,6 %.
        val n = nutr(p = 12.0, c = 47.0, g = 5.0, fibra = 26.0)
        assertEquals(333.0, n.energiaAnexoXIV(), 0.5)
        val cuatroCuatroNueve = 12.0 * 4 + 47.0 * 4 + 5.0 * 9
        assertEquals(281.0, cuatroCuatroNueve, 0.5)
    }

    @Test
    fun el_alcohol_se_cuenta_a_7_kcal_por_gramo() {
        // Leffe Blonde (EAN 5410228142218): 58 kcal/100 ml de etiqueta, 6,6 g de alcohol.
        // Sin el término de alcohol, 4/4/9 da 23,2: un -60 %.
        val n = nutr(p = 0.4, c = 5.4, g = 0.0, alcohol = 6.6)
        assertEquals(69.4, n.energiaAnexoXIV(), 0.1)
        assertEquals(23.2, 0.4 * 4 + 5.4 * 4 + 0.0 * 9, 0.1)
    }

    @Test
    fun los_polioles_no_se_cuentan_dos_veces() {
        // El Anexo I mete los polioles dentro de los hidratos, y el Anexo XIV los cobra a 2,4.
        // 40 g de maltitol en 100 g: con 4/4/9 se sobrecuenta en 1,6 x 40 = 64 kcal.
        val conPolioles = nutr(p = 5.0, c = 60.0, g = 30.0, polioles = 40.0)
        val sinDistinguir = 5.0 * 4 + 60.0 * 4 + 30.0 * 9
        assertEquals(64.0, sinDistinguir - conPolioles.energiaAnexoXIV(), 0.1)
    }

    @Test
    fun unos_polioles_mayores_que_los_hidratos_no_dan_energia_negativa() {
        // Dato incoherente de OFF: polioles > carbohidratos. Se recorta, no se resta de más.
        val n = nutr(p = 0.0, c = 10.0, g = 0.0, polioles = 90.0)
        assertTrue(n.energiaAnexoXIV() >= 0.0)
        assertEquals(24.0, n.energiaAnexoXIV(), 0.1)
    }

    @Test
    fun sin_ningun_macro_la_energia_estimada_es_cero() {
        assertEquals(0.0, nutr().energiaAnexoXIV(), 0.0)
    }

    // ── Saneado: lo que debe rechazarse ──────────────────────────────────────

    @Test
    fun sin_bloque_de_nutrientes_no_hay_producto() {
        assertNull(sanearProducto(producto(null)))
    }

    @Test
    fun sin_kcal_por_100g_no_hay_producto() {
        // Es el caso del vino español en OFF: ni kcal, ni macros, ni alcohol. Antes esto llegaba al
        // selector de ración por el escáner y se podía registrar una comida de 0 kcal.
        assertNull(sanearProducto(producto(nutr(), "Vino tinto")))
    }

    @Test
    fun se_rechaza_una_energia_imposible() {
        assertNull(sanearProducto(producto(nutr(kcal = 0.0, p = 1.0))))
        assertNull(sanearProducto(producto(nutr(kcal = -10.0, p = 1.0))))
        // Por encima de 100 g de grasa pura (900 kcal) no hay alimento posible.
        assertNull(sanearProducto(producto(nutr(kcal = 1500.0, p = 0.0, c = 0.0, g = 100.0))))
    }

    @Test
    fun se_rechaza_coco_rallado_con_105_g_por_100_g_EAN_8411378000172() {
        assertNull(sanearProducto(producto(nutr(kcal = 735.0, p = 16.0, c = 24.0, g = 65.0), "Coco rallado")))
    }

    @Test
    fun un_exceso_de_decimas_sobre_100_g_se_tolera_a_proposito_EAN_8413176904720() {
        // "Aceite de Oliva" real: P+C+G = 100,6 g/100 g, que es imposible... por 0,6 g.
        //
        // Este test documenta que **se acepta**, y por qué. El umbral está en 101 g porque con ese
        // valor, de 102 productos españoles válidos medidos no se descarta ninguno; bajarlo a 100,5
        // para cazar este caso arriesga falsos positivos que no se han medido. Y el daño aquí es
        // nulo: 900 kcal con 100 g de grasa es justo lo que es un aceite, y las 0,6 g de proteína
        // son ruido de la etiqueta. Lo que el filtro tiene que cazar es el coco rallado (105 g) y,
        // sobre todo, la energía que no cuadra con los macros, que es donde están los errores
        // grandes (75 % y 150 %).
        assertNotNull(sanearProducto(producto(nutr(kcal = 900.0, p = 0.6, c = 0.0, g = 100.0), "Aceite de Oliva")))
    }

    @Test
    fun se_rechaza_un_queso_cuya_energia_no_cuadra_con_sus_macros_EAN_8480017232007() {
        // "Queso fresco de cabra" real: declara 99,6 kcal y sus macros dan 249. Error del 150 %.
        assertNull(sanearProducto(producto(nutr(kcal = 99.6, p = 13.5, c = 1.6, g = 21.0), "Queso fresco de cabra")))
    }

    @Test
    fun se_rechazan_unos_caramelos_cuya_energia_no_cuadra_EAN_8413080004868() {
        // Declara 238 kcal; sus macros dan 416. Error del 75 %.
        assertNull(sanearProducto(producto(nutr(kcal = 238.0, p = 7.0, c = 97.0, g = 0.0), "Caramelos de eucalipto")))
    }

    @Test
    fun se_rechaza_un_macro_fuera_de_rango_o_no_finito() {
        assertNull(sanearProducto(producto(nutr(kcal = 100.0, p = -5.0))))
        assertNull(sanearProducto(producto(nutr(kcal = 100.0, c = 150.0))))
        assertNull(sanearProducto(producto(nutr(kcal = Double.NaN, p = 10.0))))
        assertNull(sanearProducto(producto(nutr(kcal = Double.POSITIVE_INFINITY, p = 10.0))))
        assertNull(sanearProducto(producto(nutr(kcal = 100.0, p = 10.0, fibra = Double.NaN))))
    }

    @Test
    fun se_rechaza_un_producto_que_OFF_ya_marca_como_erroneo() {
        val bueno = producto(nutr(kcal = 120.0, p = 22.5, c = 0.0, g = 2.6), "Pechuga de pollo")
        assertNotNull(sanearProducto(bueno, errores = emptyList()))
        assertNull(sanearProducto(bueno, errores = listOf("en:nutrition-value-over-1000-energy-kcal")))
        // Un error de calidad que no afecta a los números no descarta el producto.
        assertNotNull(sanearProducto(bueno, errores = listOf("en:ingredients-single-ingredient-from-category-does-not-match-actual-ingredients")))
    }

    // ── Saneado: lo que debe aceptarse ───────────────────────────────────────

    @Test
    fun un_producto_correcto_pasa_intacto() {
        val p = producto(nutr(kcal = 120.0, p = 22.5, c = 0.0, g = 2.62), "Pechuga de pollo")
        assertEquals(p, sanearProducto(p))
    }

    @Test
    fun un_pan_con_mucha_fibra_pasa_pese_a_desviarse_de_4_4_9() {
        // All-Bran real: 412 kcal de etiqueta, 388 con 4/4/9. La fibra justifica la diferencia y el
        // margen del saneado tiene que dejarla pasar.
        assertNotNull(sanearProducto(producto(nutr(kcal = 412.0, p = 8.0, c = 62.0, g = 12.0, fibra = 12.0))))
    }

    @Test
    fun el_aceite_de_oliva_de_la_usda_pasa_el_techo_de_energia() {
        // 884 kcal/100 g: el alimento más calórico de la tabla de genéricos. No debe caerse.
        assertNotNull(sanearProducto(producto(nutr(kcal = 884.0, p = 0.0, c = 0.0, g = 100.0), "Aceite de oliva")))
    }

    @Test
    fun una_cerveza_con_alcohol_declarado_pasa_pese_a_que_sus_macros_no_cuadren() {
        // 58 kcal de etiqueta frente a 23 según 4/4/9: lo explica el etanol, así que con el término
        // de alcohol la comprobación cruzada cuadra y el producto se acepta.
        assertNotNull(sanearProducto(producto(nutr(kcal = 58.0, p = 0.4, c = 5.4, g = 0.0, alcohol = 6.6), "Cerveza")))
    }

    @Test
    fun un_producto_sin_macros_pero_con_kcal_pasa_porque_no_hay_con_que_contrastar() {
        // La comprobación cruzada solo se aplica si hay macros con los que estimar. Un producto con
        // kcal y sin desglose es pobre, pero no es imposible, y rechazarlo seria inventarse un error.
        assertNotNull(sanearProducto(producto(nutr(kcal = 250.0))))
    }

    // ── Paginación de la búsqueda ─────────────────────────────────────────────
    //
    // El servidor completa los nutrientes de 12 productos por petición porque la API de producto de
    // Open Food Facts permite 15 peticiones por minuto **contra la única IP de Render**, compartida
    // por todos los usuarios. Antes lo que no entraba en esos 12 era inalcanzable: no había forma de
    // pedir el candidato número 13.

    @Test
    fun la_primera_pagina_coge_los_doce_primeros_y_avisa_de_que_quedan_mas() {
        val r = repartoDePagina(pendientes = 50, pagina = 0)
        assertEquals(0, r.desde)
        assertEquals(12, r.hasta)
        assertTrue(r.quedanMas)
    }

    @Test
    fun cada_pagina_coge_la_siguiente_tanda_sin_repetir_ni_saltarse_ninguna() {
        // Que el final de una página sea el principio de la siguiente es lo que garantiza que no se
        // pierda ningún candidato por el camino ni salga dos veces.
        var anterior = repartoDePagina(50, 0)
        for (p in 1..3) {
            val actual = repartoDePagina(50, p)
            assertEquals(anterior.hasta, actual.desde, "la página $p no continúa donde acabó la anterior")
            anterior = actual
        }
    }

    @Test
    fun la_ultima_pagina_no_ofrece_ver_mas() {
        // Decir que quedan más cuando no quedan deja al usuario pulsando un botón que no añade nada.
        assertFalse(repartoDePagina(pendientes = 24, pagina = 1).quedanMas)
        assertFalse(repartoDePagina(pendientes = 12, pagina = 0).quedanMas)
        // Y en el tope de páginas tampoco, aunque el índice tuviera más candidatos.
        assertFalse(repartoDePagina(pendientes = 500, pagina = 3).quedanMas)
    }

    @Test
    fun una_pagina_fuera_de_rango_no_se_sale_de_la_lista() {
        // La página llega de un parámetro de la URL, así que puede valer cualquier cosa. Lo que no
        // puede es producir un rango inválido: `subList` lanzaría y la búsqueda devolvería un 500.
        for (pagina in listOf(-5, 0, 3, 99, Int.MAX_VALUE)) {
            val r = repartoDePagina(pendientes = 7, pagina = pagina)
            assertTrue(r.desde in 0..7, "desde fuera de rango con página $pagina")
            assertTrue(r.hasta in r.desde..7, "hasta fuera de rango con página $pagina")
        }
    }

    @Test
    fun sin_candidatos_pendientes_el_reparto_es_vacio() {
        val r = repartoDePagina(pendientes = 0, pagina = 0)
        assertEquals(0, r.desde)
        assertEquals(0, r.hasta)
        assertFalse(r.quedanMas)
    }

    // ── Relajación de la búsqueda por palabras ─────────────────────────────────
    //
    // Medido el 2026-11-30 contra la API real de Open Food Facts: "yogur natural hacendado" daba
    // CERO resultados aunque el producto existe (EAN 8480000169990, marca "hacendado"), porque el
    // índice exige las tres palabras a la vez y el etiquetado de marca en OFF es inconsistente — la
    // misma marca blanca aparece unas veces como "hacendado" y otras como "mercadona" (la cadena
    // matriz), según quién subió la ficha. `dejarUnaPalabraFuera` relaja la consulta a "como mucho
    // falta una", y se verificó entonces que así SÍ aparecía un Hacendado real en el puesto 5 de 50.

    @Test
    fun deja_cada_palabra_fuera_una_vez_y_las_une_con_or() {
        val q = dejarUnaPalabraFuera(listOf("yogur", "natural", "hacendado"))
        assertEquals("(natural AND hacendado) OR (yogur AND hacendado) OR (yogur AND natural)", q)
    }

    @Test
    fun con_cuatro_palabras_cada_combinacion_deja_tres() {
        val clausulas = dejarUnaPalabraFuera(listOf("a", "b", "c", "d")).split(" OR ")
        // Cuatro cláusulas (una por palabra que se deja fuera), cada una con las otras tres unidas
        // por AND.
        assertEquals(4, clausulas.size)
        for (clausula in clausulas) {
            val terminos = clausula.removePrefix("(").removeSuffix(")").split(" AND ")
            assertEquals(3, terminos.size, "se esperaban 3 términos en «$clausula»")
        }
    }

    @Test
    fun con_dos_palabras_la_relajacion_es_pura_disyuncion() {
        // Con solo dos palabras, "dejar una fuera" de cada una es la palabra que queda sola: el
        // resultado es un OR simple entre las dos, sin ningún AND.
        assertEquals("(natural) OR (hacendado)", dejarUnaPalabraFuera(listOf("hacendado", "natural")))
    }

    @Test
    fun con_una_palabra_no_hay_nada_que_relajar() {
        // El caso límite: "dejar la única palabra fuera" da una cláusula vacía. No se usa en la
        // práctica (RELAJACION_MINIMO_PALABRAS exige al menos 3), pero la función no debe reventar.
        assertEquals("()", dejarUnaPalabraFuera(listOf("hacendado")))
    }

    // ── Filtro de país en la consulta sin countries:"en:spain" ─────────────────
    //
    // Medido el 2026-11-30 contra la API real: buscar "McDonald's" da 0 en las dos consultas que
    // filtran por España (no existe, literalmente, ningún McDonald's con código de barras en
    // España), y la tercera, sin filtro de país, devolvía 451 resultados de cualquier sitio —
    // hamburguesas rusas, estadounidenses — que acababan ganándole el puesto a los 83 productos
    // reales de McDonald's España de RestaurantFoods.kt, porque un resultado de marca con el nombre
    // exacto puntúa más alto en el ranking que un simple acierto de marca en la tabla propia.

    private fun hit(countries: List<String>?) = SearchHit(code = "1", countries = countries)

    @Test
    fun un_producto_de_espana_pasa_el_filtro() {
        assertTrue(esDeEspana(hit(listOf("en:spain"))))
        assertTrue(esDeEspana(hit(listOf("en:france", "en:spain"))), "España en cualquier posición de la lista")
    }

    @Test
    fun un_producto_de_otro_pais_no_pasa() {
        assertFalse(esDeEspana(hit(listOf("en:united-states"))))
        assertFalse(esDeEspana(hit(listOf("en:russia"))))
    }

    @Test
    fun sin_dato_de_pais_no_pasa_por_si_acaso() {
        // Deliberadamente estricto: no se deja pasar "por si acaso". Es exactamente el hueco por el
        // que colaban los productos rusos y estadounidenses, que tampoco traían countries_tags.
        assertFalse(esDeEspana(hit(null)))
        assertFalse(esDeEspana(hit(emptyList())))
    }
}
