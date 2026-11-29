// Recoge las fichas nutricionales de una categoría de mcdonalds.es.
//
// POR QUÉ ESTO NO ES UN SCRIPT NORMAL DE tools/
// ---------------------------------------------
// Las otras cuatro cadenas publican un PDF que `extraer_restaurantes.py` descarga y lee. McDonald's
// España no publica ningún documento: su información nutricional vive solo en la web, una página
// por producto. Y su servidor devuelve **403 a cualquier petición que no venga de un navegador**,
// así que no hay forma de automatizarlo desde el repositorio.
//
// Su CMS tampoco: las fichas se sirven desde Prismic (`mcdonalds.cdn.prismic.io`), pero pedir el
// catálogo devuelve `Invalid access token`. **No se busca ese token**: entre el 403, la protección
// antibots y la API con credencial, la postura de la casa está clara, y extraer su credencial del
// HTML para vaciarles el catálogo sería saltarse un control de acceso.
//
// Lo que sí es legítimo es que una persona lea páginas públicas con su propio navegador, que es
// exactamente lo que hace esto. Va con 1,2 s de pausa entre página y página para no castigar su
// servidor, de modo que el ritmo es comparable al de alguien navegando.
//
// CÓMO SE USA
// -----------
// 1. Abre una página de categoría, por ejemplo:
//      https://mcdonalds.es/productos/sandwiches-principales
//    Otras: /productos/postres-y-helados, /productos/complementos-y-masxmenos,
//           /productos/ensaladas, /productos/bebidas, /productos/mccafe
// 2. F12 -> pestaña "Console". Si el navegador lo pide, escribe `allow pasting` y Enter.
// 3. Pega esto, Enter, y espera (unos 40 s para 30 productos).
// 4. Se descarga un `mcdonalds.json`. Pásaselo a:
//      python tools/extraer_restaurantes.py <bk.pdf> <kfc.pdf> <tb.pdf> mcdonalds.json <fg.pdf>
//
// QUÉ RECOGE
// ----------
// De cada ficha, el bloque `<script type="application/json">` que Nuxt deja incrustado, tal cual y
// sin interpretarlo. Ahí dentro están `porcion_valor_energetico_kcal` y `100g_valor_energetico_kcal`
// —los dos—, así que el peso de la ración sale por división, igual que en KFC y Five Guys.
// Comprobado contra la Big Mac: 544 kcal por ración y 232 por 100 g dan 234 g, y los macros
// reconstruyen 545 kcal frente a las 544 declaradas.

(async () => {
  // Enlaces a producto de esta categoría: los que tienen algo después de /productos/<categoria>/.
  const urls = [...new Set([...document.querySelectorAll('a[href*="/productos/"]')]
    .map(a => a.href))].filter(u => (u.split('/productos/')[1] || '').includes('/'));
  console.log('productos encontrados:', urls.length);

  const out = [];
  for (const u of urls) {
    try {
      const html = await (await fetch(u)).text();
      const m = html.match(/<script type="application\/json"[^>]*>([\s\S]*?)<\/script>/);
      out.push({ url: u, data: m ? m[1] : null });
    } catch (e) {
      // Un fallo suelto no tumba la recogida: se anota y se sigue. El extractor lo reportará.
      out.push({ url: u, error: String(e) });
    }
    console.log(out.length + '/' + urls.length);
    await new Promise(r => setTimeout(r, 1200));
  }

  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([JSON.stringify(out)], { type: 'application/json' }));
  a.download = 'mcdonalds.json';
  a.click();
  console.log('listo:', out.filter(x => x.data).length, 'fichas con datos');
})();
