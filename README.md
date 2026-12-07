# Шахматное Королевство — Android

Офлайн-приложение: 7 уроков, 10 задач (3 уровня), партия с ботом трёх сил и автоигра,
зал славы с рейтингом, живые голоса через системный TTS. Интернет не используется.

## Сборка
Android Studio → Open → Build APK(s).
Или: `gradle assembleDebug` (Gradle 8.7, JDK 17, SDK 35).
APK: `app/build/outputs/apk/debug/app-debug.apk`

## Учтённые грабли WebView
- localStorage живёт на origin `https://appassets.androidplatform.net` (WebViewAssetLoader) + дубль в filesDir.
- Голос — нативный TextToSpeech-мост, а не speechSynthesis (его в WebView нет).
- Скачивание диплома/сейва — SAF ACTION_CREATE_DOCUMENT, импорт — onShowFileChooser.
- Аппаратная «Назад» ходит внутри игры, выход по двойному нажатию.
- Поворот экрана не перезагружает игру (configChanges), прогресс сохраняется.
- Музыка выключена при запуске, включается кнопкой 🎵.
