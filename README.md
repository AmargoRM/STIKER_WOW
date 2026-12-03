# 🔊 Sticker WOW

Web para preparar stickers con sonido para WhatsApp, paso a paso.

1. **Base:** foto, video o emoji.
2. **Recorte:** barra tipo editor de video con miniaturas para elegir hasta 5 s.
3. **Texto y estilo.**
4. **Sonido:** el original del video, un audio subido o tu voz grabada, con barra de recorte sobre la forma de onda.
5. **Listo:** crea un video de hasta 5 s con el sonido incluido. En WhatsApp: 😊 → Stickers → + Crear → elegir ese video.

Todo funciona dentro del navegador: nada se sube a internet.

## Publicarla gratis con GitHub Pages
Settings → Pages → Deploy from a branch → elegir la rama y la carpeta `/ (root)`.

## App Android (carpeta `android/`)

App "Sticker WOW" para crear stickers con sonido en el teléfono.

- **Sin vincular (seguro):** crea el sticker (.webp) y el sonido, y los comparte como video con sonido o como sticker mudo.
- **Envío directo (opcional, con riesgo):** se vincula a WhatsApp como dispositivo extra no oficial y manda el sticker con sonido verdadero. WhatsApp podría suspender la cuenta.

El APK se compila solo con GitHub Actions y aparece en **Releases**.

Basada en [SoundSticker](https://github.com/AmIAnshu/SoundSticker) (licencia GPLv3).
