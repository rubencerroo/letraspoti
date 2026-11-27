# LetraSpoti

Detecta la canción que suena en el móvil o en el PC y muestra su **letra sincronizada en la tele LG**.

## Piezas

| Carpeta | Qué hace |
|---|---|
| `app/` | App Android en **Kotlin**. Lee la canción que suena con un `NotificationListenerService` (`MediaListener.kt`) |
| `windows/` | App de escritorio en **C# (WinForms, .NET)**. Detecta la canción que suena en el PC |

Las dos funcionan solas y siguen el mismo esquema: buscan la letra con tiempos en [LRCLIB](https://lrclib.net) (`Lyrics`), la sirven desde un servidor local (`TvServer`) y abren esa página en la LG a través de su API webOS (`LgTv`). Con la tele solo hay que emparejarse una vez.

## Compilar

```bash
# Android
./gradlew assembleDebug

# Windows
cd windows && dotnet build -c Release
```

## Licencia

[MIT](LICENSE)
