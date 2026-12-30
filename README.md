<p align="center"><img src=".github/images/orion-stream.svg" alt="Orión Stream" width="540"></p>

# Orión Stream

App de películas y series para Android TV. Se maneja completa con las flechas del control y la letra está pensada para leerse desde el sofá en un televisor de 32 pulgadas.

Está hecha sobre [CloudStream](https://github.com/recloudstream/cloudstream): por dentro usa su motor de sitios, descargas y reproducción; las pantallas del televisor son propias.

## Qué trae

- **Inicio** con la foto de la película a pantalla completa. Abre en lo que dejaste a medias, con los minutos que faltan.
- **Explorar**: todo el catálogo de la guía pública y de tus sitios en un solo muro, separado por películas, series, anime, documentales, infantil y novelas, y también por género, año, país y sitio.
- **Lo último**: lo más visto en Netflix Colombia con la fecha de su semana, lo que más se mira hoy en el mundo y los estrenos.
- **Buscar** en todos los sitios a la vez, por teclado o por voz. Primero sale el nombre exacto, aunque lo escribas sin tildes.
- **Ficha** con temporadas, episodios con nombre y, en cada uno, los servidores con su calidad y su idioma.
- **Reseña, reparto y más**: la sinopsis completa, la ficha técnica, los actores con foto, la saga en orden y títulos parecidos. Se abre en la ficha, en Inicio y encima de la película.
- **Reproductor** que muestra la escena de cada punto mientras te mueves de a 10 segundos. Dice con palabras qué hace cada tecla, cuánto falta y a qué hora termina.
- **Latino primero**: junta los servidores de todos los sitios y abre en español latino siempre que exista.
- **Sonido**: si una fuente llega sin audio, la app pasa sola a otra y sigue en el mismo minuto.
- **Mi lista**, descargas y perfiles.

## Qué no trae

- Sitios de películas ya puestos. De fábrica solo se ve cine libre de [Internet Archive](https://archive.org/details/movies); los demás se agregan como extensiones y cada persona responde por los que use.
- Canales de televisión en vivo.
- Contenido para adultos.
- Publicidad.

## Instalar

1. En la tienda del televisor instala [Downloader](https://play.google.com/store/apps/details?id=com.esaba.downloader).
2. Ábrela, escribe `is.gd/orionstream` y dale OK. Esa dirección baja siempre la última [versión](https://github.com/SantiagoAgudelo369/orion-stream/releases).
3. Cuando el televisor lo pida, prende el permiso de Downloader, vuelve y dale Instalar.
4. Abre Orión Stream. Si otro televisor de la familia ya la tiene, escribe los seis números que salen allá en Ajustes, «Ponerla en otro televisor», y quedan los mismos sitios. También se agregan en Ajustes, Extensiones.

La app se actualiza sola. Baja la versión nueva cuando nadie está viendo nada y la ofrece al abrir; desde Android 12 entra sin preguntar.

Instala desde Android 6. Está probada en Android TV 10, 11 y 14.

## Compilar

Hace falta Java 17 y el SDK de Android.

```bash
./gradlew :app:assemblePrereleaseDebug
./gradlew :app:testPrereleaseDebugUnitTest
```

## Créditos y licencia

- [CloudStream](https://github.com/recloudstream/cloudstream) y quienes lo escriben. Esta versión se modifica desde diciembre de 2026 y sale con la misma licencia, [GPL 3.0](LICENSE).
- Los títulos, las fotos y las sinopsis vienen de [TMDB](https://www.themoviedb.org/). Este producto usa la API de TMDB, pero TMDB no lo avala ni lo certifica.
- Lo más visto en Netflix sale de [Netflix Top 10](https://www.netflix.com/tudum/top10).
- La letra es [Red Hat Text](https://github.com/RedHatOfficial/RedHatFont), con [licencia SIL OFL 1.1](docs/licencias/RedHatText-OFL.txt).
