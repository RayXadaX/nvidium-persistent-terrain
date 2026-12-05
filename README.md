# Nvidium Terrain Cache

Complemento cliente para Fabric y Minecraft Java 26.3. Instala el JAR del complemento en `mods/` junto a los JAR oficiales de **Nvidium 0.4.4-beta8-26.3**, **Sodium 0.9.3+mc26.3** y **Fabric API**. El proyecto se compiló con Java 25 y Fabric Loader 0.19.3. La restauración requiere que Nvidium esté activo y detecte una GPU compatible.

## Uso

Explora una partida local con Nvidium activo. El complemento guarda las mallas opacas y con recorte alfa mientras juegas. Al reentrar o volver a una dimensión, lee primero las regiones cercanas y sube las secciones en tandas. Cuando Sodium termina una compilación real, Nvidium la muestra en lugar de la malla provisional. Las transparencias como agua y vidrio aparecen con la compilación normal. Esta versión admite partidas locales.

Para recuperar terreno más allá de la distancia de Minecraft, amplía **Region Keep Distance** en las opciones de Nvidium. La restauración usa ese alcance hasta 128 chunks, dentro del presupuesto de memoria, y busca en toda la altura de la dimensión. Con la opción **Vanilla**, la restauración se limita a la distancia normal de Minecraft.

## Ajustes de vídeo

En **Opciones → Ajustes de vídeo → Caché de Nvidium** puedes ajustar el alcance, activar las subidas adaptativas, priorizar la cámara y reservar memoria para dimensiones recientes. Los valores iniciales son **144 MiB de RAM**, **384 MiB de VRAM provisional**, **1 GiB de disco por mundo** y hasta **1024 KiB de subida por fotograma**. El límite efectivo de VRAM también respeta una cuarta parte del presupuesto de Nvidium. Aplicar los ajustes actualiza `config/nvidium-terrain-cache.json`.

Activa **Estadísticas de rendimiento (F3)** para ver la latencia hasta la primera subida, el tiempo de frame p95/p99 y la VRAM provisional. Al salir se registran los accesos a RAM y disco, las escrituras y las que se descartaron por presión de memoria.

La caché de cada mundo está en `<carpeta del mundo>/nvidium-terrain-cache/`. La versión 0.3 usa dos lectores independientes de un escritor. Añade al archivo de cada región solo los datos de las secciones que cambiaron y publica un nuevo índice con suma de comprobación. Si un guardado se interrumpe, puede recuperar el índice anterior. Los datos obsoletos se compactan en segundo plano.

La 0.3 lee archivos de caché de las versiones 0.1 y 0.2 y los convierte individualmente al volver a escribirlos. Las versiones anteriores no pueden leer las regiones ya convertidas. DEFLATE es el valor inicial. **Compresión rápida (LZ4)** cambia el códec de las nuevas escrituras y los archivos pueden contener ambos códecs.

## Desarrollo

Usa `gradlew.bat build` en Windows o `./gradlew build` en Linux. La tarea comprueba el almacenamiento y produce el complemento en `build/libs/`. `gradlew.bat runClient` arranca una instancia de desarrollo con las dependencias oficiales. Los mensajes de apertura y cierre de la caché se registran en `latest.log` con el nombre **Nvidium Terrain Cache**.

`gradlew.bat compressionBenchmark` compara los códecs sobre una muestra de archivos antiguos en modo de solo lectura. Para indicar otra caché, configura la propiedad Gradle `benchmarkCacheDir`.

Para validar el render en una GPU compatible, explora una zona, cierra y reabre el mundo, y cruza de ida y vuelta por un portal. Comprueba que se restauran secciones, que las reconstrucciones de Sodium reemplazan terreno modificado y que las mallas de una dimensión no aparecen en la otra.

La implementación de la geometría usa el formato interno de la rama 26.3 de [Nvidium](https://github.com/MCRcortex/nvidium/tree/e1d4d0c). [NviCache](https://github.com/kimberlitex/nvicache) sirvió como referencia para el diseño de la persistencia. Licencia LGPL-3.0-only.
