# LetraSpoti

Muestra la **letra sincronizada** de la canción que suena en Spotify, en el **PC (.exe)** o en el **móvil Android (.apk)**. Opcionalmente, puede **mandar la letra a la tele LG**.

## Piezas

| Carpeta | Qué es |
|---|---|
| `app/` | App Android en **Kotlin**. Detecta la canción con un `NotificationListenerService` (`MediaListener.kt`) y muestra la letra (`Player.kt`) |
| `windows/` | App de escritorio en **C# (WinForms, .NET)**. Detecta la canción que suena en el PC y muestra la letra (`MainForm.cs`) |

Las dos funcionan por separado y siguen el mismo esquema:

1. Buscan la letra con tiempos en [LRCLIB](https://lrclib.net) (`Lyrics`).
2. La muestran sincronizada con la canción.
3. Si quieres verla en la tele, la sirven desde un servidor local (`TvServer`) y abren esa página en la LG a través de su API webOS (`LgTv`). Con la tele solo hay que emparejarse una vez.

## Compilar

```bash
# Android (.apk)
./gradlew assembleDebug

# Windows (.exe)
cd windows && dotnet publish -c Release
```

## Licencia

[MIT](LICENSE)
