# Проверка воспроизведения AirPods Max на Android и Windows

## Результат

Проверенная версия кода [4683c6d](https://github.com/Beyren1/airpods-companion-for-android/commit/4683c6d8964efb0eb517f527a4bffa38e025ef76). Все 208 тестов прошли без ошибок и пропусков. Физические AirPods Max, переключение вывода звука на телефоне и взаимодействие двух устройств вживую не проверялись.

| Проверка | Результат |
| --- | --- |
| [Android CI](https://github.com/Beyren1/airpods-companion-for-android/actions/runs/49833070421) | 110 тестов в `data` и 72 в `protocol-aap`. Собраны debug, fast и release. Подпись release проверена одноразовым тестовым ключом. |
| [Windows CI](https://github.com/Beyren1/airpods-companion-for-android/actions/runs/49833070548) | 26 тестов. Собраны вспомогательные программы, приложение и установщик. На виртуальной машине проверено открытие окна Pods Companion. |

Для повторения тестов из корня проекта в Windows выполните команды в PowerShell.

```powershell
.\gradlew.bat :protocol-aap:test testDebugUnitTest assembleFast
dotnet test windows/tests/PodsCompanion.Core.Tests
```

## Объём проверки

В [базовой версии](https://github.com/Beyren1/airpods-companion-for-android/commit/e61b5f4600cf5edca587827d71124d5967457ffe) сверены контрольные суммы 197 текстовых файлов, включая один пустой. В них 22 527 строк. На Kotlin, C# и C++ приходится 19 341 строка в 143 файлах, из которых 27 содержат тесты. Подсчёт включает пустые строки и комментарии.

| Модуль исходной версии | Файлов кода | Строк | Основные проверки |
| --- | ---: | ---: | --- |
| app | 16 | 2 518 | Служба, уведомления, передача между устройствами, проигрывание и перевод звука |
| core-bluetooth | 8 | 1 174 | События Bluetooth, запоздалые пакеты, выбор выхода |
| data | 44 | 4 974 | Выбор пары, сессии, настройки, автопауза, статистика, тесты |
| protocol-aap | 26 | 2 513 | Пакеты AAP, команды режимов, совместимость с Windows, тесты |
| ui | 24 | 4 703 | Настройки, выбор плеера, запрос доступа к уведомлениям |
| windows | 25 | 3 459 | Передача на ПК, меню, горячая клавиша, проигрывание, тесты |

В итоговом коде проверены места вызова команд передачи и воспроизведения. В ресурсах совпадают ключи и параметры форматирования 311 переводимых строк на каждом из трёх языков. Каталоги Android и Windows содержат одинаковые 26 идентификаторов моделей.

Ручной разбор сосредоточен на переходах между состояниями Bluetooth, датчиками надевания, выбором плеера и звукового выхода. В модулях `app`, `ui` и `core-bluetooth` нет отдельных локальных тестов. Сборка этих модулей не подтверждает поведение Android на конкретной прошивке.

## Как принимается решение

| Событие | Ожидаемое поведение | Код и тесты |
| --- | --- | --- |
| Сняли Max во время музыки | Пауза. После остановки воспроизведения приложение просит Android перевести звук на телефон, если включена эта настройка. | [PodsService.kt](../app/src/main/kotlin/dev/podscompanion/service/PodsService.kt), [OffHeadAudio.kt](../app/src/main/kotlin/dev/podscompanion/service/OffHeadAudio.kt), [PauseBeforeRoutingTest.kt](../data/src/test/kotlin/dev/podscompanion/data/route/PauseBeforeRoutingTest.kt) |
| Сами нажали паузу, сняли и снова надели Max без разрыва связи | Музыка остаётся на паузе. | [EarDetectionPolicy.kt](../data/src/main/kotlin/dev/podscompanion/data/autopause/EarDetectionPolicy.kt), [EarDetectionPolicyTest.kt](../data/src/test/kotlin/dev/podscompanion/data/autopause/EarDetectionPolicyTest.kt) |
| Приложение само остановило музыку | После надевания той же пары можно продолжить даже через восемь часов и после разрыва Bluetooth. Приоритет у прежней сессии, если после паузы ничего другого не играло. | [EarDetectionPolicyTest.kt](../data/src/test/kotlin/dev/podscompanion/data/autopause/EarDetectionPolicyTest.kt), [MediaRepository.kt](../data/src/main/kotlin/dev/podscompanion/data/media/MediaRepository.kt) |
| После автопаузы запустили видео на телефоне | Прежняя автопауза отменяется. Если приложение ранее изменило выход, при надевании запрашивается возврат звука видео в Max. | [PodsService.kt](../app/src/main/kotlin/dev/podscompanion/service/PodsService.kt), [OffHeadMediaPolicyTest.kt](../data/src/test/kotlin/dev/podscompanion/data/route/OffHeadMediaPolicyTest.kt) |
| Новое подключение после ручной паузы | После подтверждения надевания запускается выбранный плеер, если включён автозапуск. Первый список уже подключённых устройств при запуске службы не считается новым подключением. | [MusicAutomation.kt](../app/src/main/kotlin/dev/podscompanion/service/MusicAutomation.kt), [ConnectedFallbackTest.kt](../data/src/test/kotlin/dev/podscompanion/data/ConnectedFallbackTest.kt) |
| Воспроизведение на другом устройстве | Наушники остаются на прежнем устройстве до ручной команды. На ПК работает Ctrl+Alt+P. При передаче на телефон приоритет у выбранного плеера, даже если автозапуск выключен. | [PodsTakeOver.kt](../data/src/main/kotlin/dev/podscompanion/data/PodsTakeOver.kt), [PodsController.cs](../windows/src/PodsCompanion.Core/PodsController.cs) |
| Повторный запуск плеера или изменение правила во время музыки | Заданный режим применяется снова. Обновление названия трека или заряда само по себе режим не меняет. | [MusicRulesTest.kt](../data/src/test/kotlin/dev/podscompanion/data/media/MusicRulesTest.kt), [ModeRequestTest.kt](../protocol-aap/src/test/kotlin/dev/podscompanion/protocol/aap/ModeRequestTest.kt) |
| Два сигнала одинаковых Max | При неоднозначном выборе по рекламе автоматике нельзя опираться только на силу сигнала. На телефоне могут помочь собственный ключ пары и прямой ответ AAP. | [NearbyPodsTrackerTest.kt](../data/src/test/kotlin/dev/podscompanion/data/NearbyPodsTrackerTest.kt), [AapOverlayTest.kt](../data/src/test/kotlin/dev/podscompanion/data/AapOverlayTest.kt), [ParserTests.cs](../windows/tests/PodsCompanion.Core.Tests/ParserTests.cs) |

## Проверка на устройствах

Используйте сборки **app-fast** и **PodsCompanion-windows** одного коммита. На телефоне включите фоновый режим и автопаузу. В разделе **Музыка** разрешите доступ к плеерам и выберите приложение. Проверьте переключатели автозапуска, перевода музыки в телефон и правил для приложений. Обновление учитывает значения, которые пользователь уже задал.

1. Включите музыку в Max на небольшой громкости. Снимите их. После паузы проверьте выход в системном меню и запустите короткий ролик. Наденьте Max во время ролика. Должен быть слышен только ролик.
2. Повторите снятие, дождитесь автопаузы и оставьте наушники снятыми дольше трёх минут. Затем повторите с отключением и повторным подключением Bluetooth той же пары. Должна продолжиться только прежняя сессия. С включённым «Умным продолжением» после двух минут возможна перемотка на пять секунд назад.
3. Нажмите паузу сами. Снятие и надевание при сохранённой связи должны оставить музыку на паузе. Затем переподключите надетые Max. При включённом автозапуске ожидается один запуск выбранного плеера.
4. Запустите музыку на ПК и ролик на телефоне. До ручной команды подключение должно оставаться у ПК. Остановите ролик и нажмите «Забрать» на телефоне. Проверьте плеер и отсутствие музыки из колонок ПК. Для обратной проверки запустите звук на ПК, затем нажмите Ctrl+Alt+P.
5. Назначьте приложению шумоподавление, включите прозрачность кнопкой на Max, затем возобновите воспроизведение в том же приложении. Проверьте повторное применение правила. Измените правило во время воспроизведения и проверьте результат без перезапуска плеера.
6. Выберите другой выход или подключите другую пару в момент надевания. Прежняя команда Play не должна включить звук в динамике телефона или на другой паре.

## Ограничения

- Автопауза хранится в памяти работающего процесса. Перезапуск службы или приложения очищает её. Без доступа к конкретной сессии общая команда Play может выбрать другой плеер.
- На Android автоматическая команда Play требует подтверждённого маршрута на адрес той же пары. В этой версии такая проверка включена с Android 13. Если адрес скрыт, активен звонок или уже идёт воспроизведение, автоматический запуск пропускается. Прошивка может запретить смену выхода, а плеер может отказать в фоновом запуске.
- Время хранения паузы не ограничено. При продолжении после попытки вернуть звук в Max служба ждёт маршрут до 4 секунд. При новом подключении после подтверждения надевания она даёт системе 2 секунды, затем проверяет маршрут ещё до 8 секунд.
- Смена случайного Bluetooth-адреса может временно отложить распознавание Max. Один видимый сигнал без ключа сам по себе не доказывает принадлежность наушников.

## Отдельные замечания по коду

Эти потенциальные ошибки выходят за пределы согласованных изменений и остаются в текущей версии.

| Наблюдение | Возможное следствие |
| --- | --- |
| [AapProtocol.kt](../protocol-aap/src/main/kotlin/dev/podscompanion/protocol/aap/AapProtocol.kt) допускает ответ с одной частью данных пары, а [ProximityKeyStore.kt](../data/src/main/kotlin/dev/podscompanion/data/aap/ProximityKeyStore.kt) заменяет запись целиком. | При частичном обновлении ранее сохранённая вторая часть может исчезнуть. Стоит проверить раздельные ответы и повторное сопряжение. |
| [UsageTracking.kt](../app/src/main/kotlin/dev/podscompanion/service/UsageTracking.kt) и [UsageStats.kt](../data/src/main/kotlin/dev/podscompanion/data/stats/UsageStats.kt) используют общую активность музыки. Единственная подключённая пара считается слушателем даже при снятых наушниках. | Видео из динамика может попасть в статистику прослушивания через Max. Это поведение закреплено в [UsageStatsTest.kt](../data/src/test/kotlin/dev/podscompanion/data/stats/UsageStatsTest.kt). |
| [PodsTileService.kt](../app/src/main/kotlin/dev/podscompanion/tile/PodsTileService.kt) выбирает первое соединение с известным режимом. Снимок для плитки не содержит адрес пары. | При двух подключённых парах плитка может изменить режим другой пары. |
| [CaseBatteryCache.kt](../data/src/main/kotlin/dev/podscompanion/data/CaseBatteryCache.kt) и [CasePopup.kt](../data/src/main/kotlin/dev/podscompanion/data/popup/CasePopup.kt) используют модель для учёта состояния. | Две пары одной модели с зарядным кейсом могут получить одно значение запомненного заряда и общее состояние первого показа. |
| [TrayIcon.cs](../windows/src/PodsCompanion.App/TrayIcon.cs) сперва читает заряд из рекламы, а [FlyoutWindow.xaml.cs](../windows/src/PodsCompanion.App/FlyoutWindow.xaml.cs) отдаёт приоритет данным телефона. | Цифры в трее и окне могут отличаться при наличии обоих источников. |
