# Политика конфиденциальности Pods Companion

*Обновлено: 16 декабря 2026 г. English version below.*

В Android-приложении нет рекламы и аналитики. После привязки по коду оно обменивается данными с ПК по локальной сети. Программа Windows также проверяет наличие обновлений на GitHub. Данные наушников для этой проверки не нужны.

Всё, что приложение хранит (настройки, имена и ключи ваших наушников, статистика использования),
лежит только в его личной папке на телефоне. Оно удаляется вместе с приложением и не попадает
в облачную резервную копию Android.

## Зачем нужны разрешения

| Разрешение | Зачем |
|---|---|
| Устройства поблизости (Bluetooth: поиск и подключение) | Видеть пакеты, которые наушники рассылают с зарядом, и подключаться к ним напрямую для настроек и режимов шумоподавления. На Android 12+ поиск идёт без определения местоположения. |
| Местоположение (только Android 10–11) | На этих версиях Android не даёт искать Bluetooth-устройства без него. Само местоположение приложение не читает. |
| Уведомления | Уведомление с зарядом, предупреждения о низком заряде, запуск плеера. |
| Работа в фоне, запуск после включения телефона | Следить за наушниками, пока приложение закрыто: автопауза, виджет, плитка. |
| Телефон: состояние звонка и ответ на звонок | Только для жестов головой: узнать, что идёт входящий звонок, и ответить или отклонить его кивком. Номера и журнал звонков приложение не читает. Разрешение просится, только если вы включаете жесты. |
| Поверх других окон | Показать окно с зарядом при открытии кейса. Просится, только если вы включаете это окно. |
| Локальная сеть и широковещательные пакеты Wi-Fi | Для связи с ПК по UDP 47820 приложения передают имя устройства, временный идентификатор, короткий хэш адреса наушников, состояние подключения и микрофона, заряд, режим и команды. Сообщения PCLINK защищены AES-GCM. Сигнал передачи на телефон PCSW передаётся по Bluetooth и UDP с открытым коротким хэшем, меткой времени, случайным номером и кодом аутентификации. |
| Доступ к уведомлениям | Только для функций музыки: без него Android не показывает приложению, какой плеер сейчас играет и какой трек. Сами уведомления приложение не читает вообще. Доступ даётся вручную в настройках Android, только если вы включаете эти функции. |

Статистика (время в ушах, музыка, звонки) считается на телефоне и хранит только длительности
по каждой паре наушников за последние 30 дней, без названий треков и номеров.

## Связь

Вопросы и сообщения об ошибках: [Issues](https://github.com/Beyren1/airpods-companion-for-android/issues).

---

# Pods Companion privacy policy

*Updated December 16, 2026.*

Android has no ads or analytics. Pairing enables two-way local communication on UDP 47820.
AES-GCM messages carry device names, session IDs, truncated headset address hashes, connection
and microphone status, battery, listening mode and commands. The separate PCSW handoff signal
over BLE and UDP includes a visible truncated address hash, timestamp, nonce and authentication tag.
The pairing code is stored locally in the two apps’ settings. Windows checks GitHub for updates.

Everything the app stores (settings, your headphones' names and keys, usage statistics) stays in the
app's private storage on your phone. It is removed with the app and excluded from Android cloud backup.

Permissions are used only for these purposes: Bluetooth (read battery broadcasts and connect to the
headphones for settings), location on Android 10–11 only (required by the system for Bluetooth scanning;
location itself is never read), notifications, background service and start on boot (auto-pause,
widget, tile), phone state and answering calls (only for head gestures, no numbers or call log are
read), display over other apps (only for the case-open popup), and notification access (only for
music features: Android requires it to let the app see which player and track is playing; the app never reads
notifications themselves).

Contact: [GitHub Issues](https://github.com/Beyren1/airpods-companion-for-android/issues).
