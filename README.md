<p align="center"><img src="docs/images/icon.png" width="128" alt=""></p>

# Pods Companion for Android

Неофициальное приложение-компаньон для беспроводных наушников Apple на Android.
Не связано с Apple Inc. AirPods — товарный знак Apple Inc., он используется
только для указания совместимости.

*English summary below.*

## Что умеет

- Заряд левого и правого наушника и кейса: на главном экране, в уведомлении, в виджете
  и в плитке быстрых настроек. Окно с зарядом при первом открытии кейса.
- Автопауза, когда наушник вынимают из уха, и продолжение, когда возвращают.
- Режимы шумоподавления (выкл., прозрачность, адаптивный, шумоподавление) и их
  переключение из приложения и из плитки.
- Настройки наушников, которые они сами сообщают: действия при нажатии, адаптивная
  громкость, распознавание разговора и другие; отдельные настройки AirPods Max.
- Переименование наушников, ответ на звонок кивком и отклонение покачиванием головы.
- Уведомления о низком заряде.
- Музыка: текущий трек, запуск плеера при подключении, режим шумоподавления под приложение,
  умное продолжение воспроизведения.
- Статистика по каждой паре: время в ушах, музыка, звонки.
- Языки: английский, русский, французский. Светлая и тёмная тема.

Проверено на Google Pixel 9 (без root) с AirPods 4 (ANC), AirPods Pro 2 и AirPods Max (USB-C).
Остальные модели распознаются, но могут поддерживать не все функции.

## Установка

1. Откройте страницу [Releases](../../releases) и скачайте файл `PodsCompanion-<версия>.apk`.
2. Откройте его на телефоне. Android попросит разрешить установку из этого источника
   (браузера или «Файлов») — разрешите.
3. При первом запуске приложение попросит доступ к устройствам поблизости и уведомлениям.

Требуется Android 10 или новее. Root не нужен.

## Переключение с телефона на Windows 11

1. Один раз выполните сопряжение AirPods с компьютером в параметрах Bluetooth Windows.
2. В GitHub Actions откройте **Windows Bluetooth** и распакуйте архив **ConnectAirPods-win-x64**.
   Можно собрать самостоятельно из папки `windows` командой `build.cmd` с Visual Studio Build Tools
   (C++ для рабочего стола и Windows SDK).
3. Если наушники заняты телефоном, нажмите **Отключить от телефона для ПК** под карточкой заряда.
   Сопряжение сохранится. Если Android отклонил запрос, кнопка откроет настройки Bluetooth
   для ручного отключения. Во время звонка приложение не запрашивает отключение.
4. Для AirPods Max запустите `ConnectAirPodsMax.exe`. Он ищет одну пару с «AirPods Max» в имени.
   При отсутствии Max он не подключит другие AirPods. Для остальных моделей запустите `ConnectAirPods.exe`. Если нужна горячая клавиша, назначьте её в свойствах
   ярлыка на рабочем столе. Для нескольких пар или переименованных наушников добавьте в поле
   «Объект» после пути к программе уникальную часть имени в кавычках, например
   `ConnectAirPods.exe "AirPods Max"`. Параметр `--list` показывает найденные стереоустройства.

Программа запрашивает подключение у драйвера Bluetooth и до 8 секунд ждёт подтверждения.
При успехе окно не появляется. Если звук остался на колонках, выберите AirPods в меню вывода
звука Windows. Утилита не меняет устройство по умолчанию, не запускает музыку и не работает в фоне.
Устройства только с LE Audio не поддерживаются. Для переключения не нужна сеть.

## Автопродолжение

Плеер может продолжить работу в течение трёх минут после автопаузы, если снова надета та же
пара и проверка вывода звука пройдена. После более долгого перерыва нажмите Play вручную.
При включённом «Умном продолжении» перемотка на пять секунд применяется после двух минут
в пределах этого окна. Если Android скрыл адрес выхода, автоматический запуск пропускается.

## Разрешения и приватность

Приложение ничего не отправляет в интернет, в нём нет рекламы и аналитики. Разрешение на сеть
нужно только, чтобы слышать кнопку «Отдать телефону» программы для Windows в домашней сети.
Все данные (настройки, статистика) хранятся только на телефоне.
Подробно, зачем нужно каждое разрешение: [PRIVACY.md](PRIVACY.md).

## Сборка

Сборку делает GitHub Actions:

- `.github/workflows/android.yml` — тесты, debug- и fast-сборки на каждый PR;
- `.github/workflows/release.yml` — подписанная сборка выпуска и черновик Release по тегу `v*`.

Как выпустить новую версию: [docs/vypusk.md](docs/vypusk.md).

Локально: откройте папку в Android Studio или выполните `./gradlew assembleDebug`.
Тесты протокола: `./gradlew :protocol-aap:test`.

## Благодарности

Форматы пакетов Bluetooth взяты из публичных исследований протокола, прежде всего
[LibrePods](https://github.com/kavishdevar/librepods), а также CAPod и OpenPods,
и проверены на реальных наушниках. Код приложения написан с нуля.

---

## English

Pods Companion is an unofficial companion app for Apple wireless headphones on Android.
It shows the battery of each earbud and the case (app, notification, widget, Quick Settings tile,
case-open popup), pauses music when an earbud is taken out, switches noise control modes,
exposes the headphone settings the device reports (including AirPods Max), renames the headphones,
answers or declines calls with head gestures, warns about low battery, integrates with music players
and keeps per-pair usage statistics. No root required; tested on a Pixel 9 with AirPods 4 (ANC),
AirPods Pro 2 and AirPods Max (USB-C).

The app never sends anything to the internet and has no ads or analytics; all data stays on the phone.
The network permission only lets it hear the Windows app's "Give to phone" button on your home network.
See [PRIVACY.md](PRIVACY.md). Download the APK from [Releases](../../releases).

Not affiliated with Apple Inc. AirPods is a trademark of Apple Inc.
