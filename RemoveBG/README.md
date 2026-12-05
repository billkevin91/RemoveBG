# Quitar Fondo (offline) – Android

App que quita el fondo de fotos **sin internet**, usando el modelo U²-Net (`u2net.onnx`) con ONNX Runtime.

## Cómo usarlo

1. **Descarga el modelo** (~170 MB):
   https://github.com/danielgatis/rembg/releases/download/v0.0.0/u2net.onnx
2. Cópialo en:
   `app/src/main/assets/u2net.onnx`
   (el nombre debe ser exactamente ese)
3. Abre la carpeta `RemoveBG` con **Android Studio** y espera a que termine el *Gradle Sync*.
4. Conecta tu celular (con depuración USB) o usa un emulador y pulsa **Run ▶**.

## Notas

- Requiere Android 10 (API 29) o superior.
- El APK pesará ~170 MB por el modelo. La primera vez que procesas una foto, la app copia el modelo
  a su almacenamiento interno (tarda unos segundos); después es más rápido.
- Las fotos se redimensionan a un máximo de 2048 px por lado para no quedarse sin memoria.
- El resultado se guarda como **PNG** en `Imágenes/RemoveBG` (el JPG no soporta transparencia).
- La app no pide ningún permiso ni usa internet.

## Estructura

```
RemoveBG/
├── app/src/main/
│   ├── assets/u2net.onnx          <- tú lo agregas
│   ├── java/com/example/removebg/
│   │   ├── MainActivity.kt        <- interfaz, selector de foto, guardado
│   │   └── BackgroundRemover.kt   <- lógica del modelo (preproceso, inferencia, máscara)
│   └── res/ ...
└── build.gradle.kts, settings.gradle.kts, ...
```

## Si algo falla

- **Error de memoria (OOM):** baja `MAX_SIDE` en `MainActivity.kt` (por ejemplo a 1536).
- **Línea o halo blanco en el borde:** pulsa el botón **Quitar borde** (cada pulsación recorta 1-3 px más). Para cambiar el
  recorte automático inicial: en `BackgroundRemover.kt` (sección "Ajustes del borde") sube `ERODE_FRACTION`
  (por ejemplo a 0.002) para recortar más el contorno. Si se come detalles finos como el cabello, bájalo.
- **Se ve lento:** en `BackgroundRemover.kt` puedes subir `setIntraOpNumThreads(4)` o probar `u2netp.onnx`
  (5 MB, menos preciso) cambiando `MODEL_NAME`.
- **Versiones de Gradle/AGP:** si Android Studio sugiere actualizar, acepta; el código no cambia.
