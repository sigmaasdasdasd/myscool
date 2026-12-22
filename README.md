# Дневник — Android-приложение

Android-приложение для просмотра расписания, домашних заданий и оценок электронного дневника. Интерфейс реализован в WebView, данные сохраняются локально, а Android-виджет показывает ближайший урок, домашние задания и средний балл.

## Открытие проекта

1. Скачайте репозиторий через **Code → Download ZIP**.
2. Распакуйте архив и откройте папку проекта в Android Studio.
3. Установите JDK 17 и Android SDK Platform 34, если Android Studio предложит.
4. Выполните Gradle Sync.
5. Выберите **Build → Build Bundle(s) / APK(s) → Build APK(s)**.

Параметры Android: namespace/applicationId `ru.diary`, compileSdk 34, minSdk 26, targetSdk 34.

## Сборка APK через GitHub Actions

Workflow находится в `.github/workflows/apk.yml`. Он запускается при push и вручную через вкладку **Actions**. После успешной сборки скачайте артефакт `diary-apk` из завершённого запуска.

## Структура

- `app/src/main/java/ru/diary/MainActivity.kt` — экран приложения, авторизация, синхронизация и JavaScript-мост.
- `app/src/main/java/ru/diary/DiaryWidget.kt` — Android-виджет.
- `app/src/main/assets/index.html` — интерфейс приложения.
- `app/src/main/res/layout/widget.xml` — разметка виджета.
- `app/src/main/res/drawable/` — ресурсы оформления виджета.
- `app/src/main/res/xml/widget_info.xml` — настройки Android App Widget.

## Безопасность

Не публикуйте токены, cookie, пароли и другие данные авторизации в репозитории или логах.
