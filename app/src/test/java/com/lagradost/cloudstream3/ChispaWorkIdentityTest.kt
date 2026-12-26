package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.ui.result.canonicalWorkKey
import com.lagradost.cloudstream3.ui.result.dedupStable
import com.lagradost.cloudstream3.ui.result.normalizeWorkTitle
import com.lagradost.cloudstream3.ui.result.serverOptionKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chispa — PRUEBA CONTROLADA de la identidad común de obra y de opción (encargo §4/§5/§6),
 * sin red ni dispositivo. Lógica pura.
 */
class ChispaWorkIdentityTest {

    // --- Normalización de títulos ---

    @Test
    fun `el titulo se normaliza sin tildes, puntuacion ni mayusculas`() {
        assertEquals("el mago", normalizeWorkTitle("El Mago"))
        assertEquals("el mago", normalizeWorkTitle("  El  Mago!  "))
        assertEquals("el mago", normalizeWorkTitle("ÉL MÁGO"))
        assertEquals("intensamente 2", normalizeWorkTitle("IntensaMente 2 (2024)".substringBefore("(")))
        assertEquals("", normalizeWorkTitle(null))
    }

    // --- Clave canónica de obra ---

    @Test
    fun `misma pelicula en dos proveedores comparte clave`() {
        val a = canonicalWorkKey("El Mago", 1949, "movie")
        val b = canonicalWorkKey("el mago", 1949, "movie")
        assertEquals(a, b)
    }

    @Test
    fun `mismo nombre pero distinto año o tipo son obras distintas`() {
        val peli2024 = canonicalWorkKey("Dune", 2024, "movie")
        val peli1984 = canonicalWorkKey("Dune", 1984, "movie")
        val serie = canonicalWorkKey("Dune", 2024, "tv")
        assertNotEquals("distinto año => obra distinta", peli2024, peli1984)
        assertNotEquals("película vs serie => obra distinta", peli2024, serie)
    }

    // --- Clave de opción de servidor: arregla las colisiones ---

    @Test
    fun `dos opciones con mismo servidor y calidad pero distinto proveedor NO colisionan`() {
        val desdeA = serverOptionKey("ProveedorA", "Voe", "Voe", 1080, "M3U8", "")
        val desdeB = serverOptionKey("ProveedorB", "Voe", "Voe", 1080, "M3U8", "")
        assertNotEquals(desdeA, desdeB)
    }

    @Test
    fun `dos opciones iguales salvo el audio NO colisionan`() {
        val latino = serverOptionKey("ProveedorA", "Voe", "Voe", 1080, "M3U8", "spa")
        val subtitulado = serverOptionKey("ProveedorA", "Voe", "Voe", 1080, "M3U8", "eng")
        assertNotEquals(latino, subtitulado)
    }

    @Test
    fun `dos opciones identicas en todo si comparten clave`() {
        val uno = serverOptionKey("ProveedorA", "Voe", "Voe", 1080, "M3U8", "spa")
        val otro = serverOptionKey("ProveedorA", "Voe", "Voe", 1080, "M3U8", "spa")
        assertEquals(uno, otro)
    }

    // --- Deduplicación estable: A y B comparten una obra y cada uno tiene su exclusiva ---

    private data class Ref(val provider: String, val title: String, val year: Int)

    @Test
    fun `A y B con una pelicula compartida y una exclusiva cada uno dan TRES obras`() {
        // Orden de llegada: primero lo de A, luego lo de B.
        val items = listOf(
            Ref("A", "Película Compartida", 2023),
            Ref("A", "Exclusiva de A", 2021),
            Ref("B", "Película Compartida", 2023), // misma obra que la primera
            Ref("B", "Exclusiva de B", 2022),
        )
        val grupos = dedupStable(items) { canonicalWorkKey(it.title, it.year, "movie") }

        assertEquals("tres obras distintas", 3, grupos.size)
        // La obra compartida es la primera (orden preservado) y junta las referencias de A y B.
        val (_, compartida) = grupos.first()
        assertEquals(2, compartida.size)
        assertTrue(compartida.any { it.provider == "A" } && compartida.any { it.provider == "B" })
        // Las exclusivas quedan con una sola referencia.
        assertEquals(1, grupos[1].second.size)
        assertEquals(1, grupos[2].second.size)
    }
}
