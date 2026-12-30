package com.lagradost.cloudstream3.orion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActualizacionTest {
    private val casa = "https://github.com/SantiagoAgudelo369/orion-stream/releases/latest/download/version.json"
    private val suma = "a".repeat(64)

    private fun anuncio(
        codigo: Int = 30000022, enlace: String = "https://github.com/SantiagoAgudelo369/orion-stream/releases/download/v18/orion-stream.apk",
        peso: Long = 94_069_704L, suma: String = this.suma
    ) = """{"codigo":$codigo,"version":"18","instalador":"$enlace","peso":$peso,"sha256":"$suma","trae":"Algo nuevo.","android":23}"""

    @Test
    fun `lee el anuncio que publica la herramienta`() {
        val v = Version.lee(anuncio(suma = "A".repeat(64)), casa)!!
        assertEquals(30000022, v.codigo)
        assertEquals("18", v.nombre)
        assertEquals("Algo nuevo.", v.trae)
        assertEquals(94_069_704L, v.peso)
        assertEquals(23, v.androide)
        // La suma se compara en minúsculas.
        assertEquals(suma, v.suma)
    }

    @Test
    fun `un anuncio a medias o de otra parte no instala nada`() {
        assertNull(Version.lee("", casa))
        assertNull(Version.lee("<html>Not Found</html>", casa))
        assertNull(Version.lee("""{"codigo":30000022}""", casa))
        assertNull(Version.lee(anuncio(suma = "abc"), casa))
        assertNull(Version.lee(anuncio(peso = 12), casa))
        assertNull(Version.lee(anuncio(enlace = "https://otra.com/orion-stream.apk"), casa))
        assertNull(Version.lee(anuncio(enlace = "https://github.com/otro/orion-stream/releases/download/v18/orion-stream.apk"), casa))
        // Sin «trae» y sin el Android más viejo también sirve.
        assertNotNull(Version.lee(anuncio().replace(""","trae":"Algo nuevo.","android":23""", ""), casa))
    }

    @Test
    fun `los sitios viajan enteros dentro de la direccion`() {
        val m = Maleta(
            listOf(
                Maleta.Caja("Proveedor Latinos", "https://raw.githubusercontent.com/x/y/builds/repo.json", listOf("Cinecalidad", "Señal ñandú", "Gnula")),
                Maleta.Caja("Otra", "https://ejemplo.org/repo.json?a=1&b=2", listOf("Uno"))
            )
        )
        val e = m.enlace()
        assertTrue(e.startsWith("https://github.com/SantiagoAgudelo369/orion-stream?sitios="))
        // Nada que una dirección corta pueda dañar.
        assertTrue(e.substringAfter("sitios=").all { it.isLetterOrDigit() || it == '-' || it == '_' })
        val v = Maleta.de(e)!!
        assertEquals(4, v.cuantos)
        assertEquals("Proveedor Latinos", v.cajas[0].nombre)
        assertEquals(listOf("Cinecalidad", "Señal ñandú", "Gnula"), v.cajas[0].sitios)
        assertEquals("https://ejemplo.org/repo.json?a=1&b=2", v.cajas[1].url)
    }

    @Test
    fun `una direccion ajena no trae sitios`() {
        assertNull(Maleta.de(""))
        assertNull(Maleta.de("http://www.techlist.com/go/orion/"))
        assertNull(Maleta.de(Maleta.CASA))
        assertNull(Maleta.de(Maleta.CASA + "!!!"))
        // Los sitios que no vengan por conexión segura no entran.
        assertNull(Maleta.de(Maleta(listOf(Maleta.Caja("x", "http://malo.com/repo.json", listOf("a")))).enlace()))
    }

    @Test
    fun `los sitios que piden cuenta no viajan`() {
        assertTrue(Codigo.pideCuenta("Peliculas y series en espanol latino desde hdfull.org (necesita cuenta)"))
        assertTrue(Codigo.pideCuenta("Requires an account"))
        assertTrue(!Codigo.pideCuenta("Peliculas, series y animes en espanol latino desde cinecalidad.org"))
        assertTrue(!Codigo.pideCuenta("Series que cuentan historias reales"))
        assertTrue(!Codigo.pideCuenta(null))
    }
}
