[English README](README.md) | [中文README](https://github.com/lihenggui/blocker/blob/main/README.zh-CN.md)

## Blocker
[![release](https://img.shields.io/github/v/release/lihenggui/blocker?label=release&color=red)](https://github.com/lihenggui/blocker/releases)
[![download](https://shields.io/github/downloads/lihenggui/blocker/total?label=download)](https://github.com/lihenggui/blocker/releases/latest)
[![translation](https://weblate.sanmer.app/widget/blocker/svg-badge.svg)](https://weblate.sanmer.app/engage/blocker/)
[![follow](https://img.shields.io/badge/follow-Telegram-blue.svg?label=follow)](https://t.me/blockerandroid)
[![license](https://img.shields.io/github/license/lihenggui/blocker)](LICENSE)

Blocker — это менеджер компонентов для Android-приложений. Сейчас он умеет управлять состоянием компонентов через Package Manager и Intent Firewall. В крупных приложениях часто много лишних компонентов — Blocker позволяет управлять ими, отключать ненужные функции и экономить ресурсы системы.  
Между контроллерами можно свободно переключаться, а правила приложений — экспортировать и импортировать. Кроме того, поддерживаются резервные копии MyAndroidTools — их можно без труда преобразовать в правила Intent Firewall. Архитектура приложения позволяет расширять его и дальше.

[<img src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png"
     alt="Доступно в F-Droid"
     height="80">](https://f-droid.org/packages/com.merxury.blocker/)
[<img src="https://play.google.com/intl/en_us/badges/images/generic/en-play-badge.png"
     alt="Доступно в Google Play"
     height="80">](https://play.google.com/store/apps/details?id=com.merxury.blocker)

## Преимущества
1. Легкий, не нагружает систему
2. Простой в использовании
3. Поддерживает несколько режимов управления

## SDK и каталог компонентов

Blocker распознает сторонние SDK и показывает описания компонентов на основе данных из [blocker-catalog](https://github.com/lihenggui/blocker-catalog). Приложение загружает обновления каталога автоматически, поэтому новые SDK и описания компонентов появляются без обновления самого Blocker.

Если какой-то SDK еще не распознается, а описание компонента отсутствует или неточно, вы можете открыть issue или добавить правила напрямую в [blocker-catalog](https://github.com/lihenggui/blocker-catalog) — вручную или с помощью ИИ-агента (см. [руководство для контрибьюторов](https://github.com/lihenggui/blocker-catalog/blob/main/CONTRIBUTING.md)).

## Обзор контроллеров компонентов
### Package Manager

В Android есть системный инструмент PackageManager для управления установленными приложениями и получения информации о них. Один из его методов — `setComponentEnabledSetting(ComponentName, int, int)` — позволяет приложению менять состояние только собственных компонентов. Если попытаться управлять компонентами других приложений, система потребует разрешение уровня подписи (signature permission), иначе вызов завершится ошибкой.  
Для обхода этого ограничения в Android есть консольная утилита `pm`, но для ее запуска нужны права root. Отключить конкретный пакет или компонент можно такой командой:

```
pm disable [PackageName/ComponentName]
```

Независимо от того, используется PackageManager в коде или `pm` в командной строке, настройки записываются в `/data/system/users/0/package_restrictions.xml`.

### Intent Firewall
Intent Firewall появился в Android 4.4.2 (API 19) и работает даже в современных версиях системы. Он встроен в Android Framework и фильтрует интенты (Intent), которые отправляют приложения или сама система.

#### Что умеет Intent Firewall
Каждый интент, отправленный приложением, проходит через Intent Firewall. Правила хранятся в XML-файлах, и при их изменении фаервол сразу применяет обновления.

#### Ограничения Intent Firewall
Читать и изменять каталог с файлами конфигурации могут только системные приложения — у сторонних приложений такого доступа нет.

Фаервол не может остановить неявные широковещательные рассылки (implicit broadcasts) для отдельного приемника, поэтому в режиме Intent Firewall приемники (Broadcast Receiver) блокируются через Package Manager. Приложения могут определить, что такой компонент заблокирован.

#### Службы синхронизации аккаунтов

На некоторых устройствах блокировка службы синхронизации аккаунта (sync adapter) через Intent Firewall может приводить к циклическим перезагрузкам (бутлупам) Android после разблокировки экрана. При блокировке такой службы по отдельности Blocker запрашивает подтверждение. При пакетных действиях и импорте правил службы, распознанные как адаптеры синхронизации, пропускаются. Если пользовательский XML-файл нужно восстановить целиком и в нем есть такое правило, Blocker пропустит этот файл.

Когда у Blocker есть доступ к чтению правил фаервола, в списке приложений показывается предупреждение о действующих безусловных блокировках синхронизации аккаунтов — их можно сразу просмотреть и снять. Это затрагивает все профили пользователей и рабочие профили, не меняя настройки PackageManager.

#### Отличия Intent Firewall от Package Manager
Intent Firewall работает как сетевой экран и не меняет статус самого компонента: приложение видит, что компонент включен, но не может его запустить.

При блокировке через Package Manager попытка запустить компонент завершается системной ошибкой — приложение может ее отследить и снова включить компонент.

#### Ссылки
[Intent Firewall](https://carteryagemann.com/pages/android-intent-firewall.html)

### Shizuku/Sui
Shizuku — проект от Rikka: [RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku).

Если Shizuku или Sui работает с правами root или от имени системного пользователя, этот режим блокирует компоненты так же, как режим Intent Firewall. Если Shizuku запущен через ADB, используется PackageManager и действуют ограничения, описанные ниже.

Начиная с Android O, если установить приложение с флагом `test-only`, его компонентами можно управлять командой `pm`. Модифицировав APK под режим `test-only`, можно менять состояние компонентов через API Shizuku.

Руководство по модификации APK (только на китайском): [[实验性功能] [开发者向]如何免Root控制应用程序组件](https://github.com/lihenggui/blocker/wiki/%5B%E5%AE%9E%E9%AA%8C%E6%80%A7%E5%8A%9F%E8%83%BD%5D-%5B%E5%BC%80%E5%8F%91%E8%80%85%E5%90%91%5D%E5%A6%82%E4%BD%95%E5%85%8DRoot%E6%8E%A7%E5%88%B6%E5%BA%94%E7%94%A8%E7%A8%8B%E5%BA%8F%E7%BB%84%E4%BB%B6)

Обратите внимание: для обычных приложений прав Shell в режиме Shizuku недостаточно, чтобы переключать компоненты. Иными словами, немодифицированные APK без root-доступа менять нельзя. Если вы хотите управлять компонентами обычных приложений через Shizuku, запустите Shizuku с правами root.  
Реализация этого ограничения в AOSP: [frameworks/base/services/core/java/com/android/server/pm/PackageManagerService.java](https://cs.android.com/android/platform/superproject/main/+/main:frameworks/base/services/core/java/com/android/server/pm/PackageManagerService.java;l=3750;drc=02a77ed61cbeec253a1b49e732d1f27a9ff4b303;bpv=0;bpt=1)

## Скриншот-тесты

**Blocker** использует [Roborazzi](https://github.com/takahirom/roborazzi) для визуального тестирования экранов и элементов интерфейса. Для запуска проверок выполните задачу `verifyRoborazziDebug` или `recordRoborazziDebug`. Эталонные скриншоты записываются в CI на Linux, поэтому на других ОС изображения могут слегка отличаться и тесты не пройдут.

## Архитектура
Архитектура Blocker основана на подходе из [Now in Android](https://github.com/android/nowinandroid/blob/main/docs/ArchitectureLearningJourney.md) и следует [официальным рекомендациям Android](https://developer.android.com/topic/architecture).  
Подробнее о разбиении на модули можно прочитать в статье [Modularization Learning Journey](https://github.com/android/nowinandroid/blob/main/docs/ModularizationLearningJourney.md).

## Интерфейс
Дизайн приложения построен по гайдлайнам [Material 3](https://m3.material.io/). Подробнее о процессе и макетах можно узнать в [Figma](https://www.figma.com/file/T903MNmXtahDVf1yoOgXoI/Blocker).  
Огромное спасибо нашему UI-дизайнеру: [@COPtimer](https://github.com/COPtimer).  
Все экраны и элементы интерфейса полностью написаны на Jetpack Compose.

В приложении доступны две темы:

* **Динамический цвет** — подстраивает палитру под цвета вашей системы (если устройство это поддерживает)
* **По умолчанию** — использует встроенную палитру, если динамический цвет недоступен

Обе темы поддерживают ночной режим.

## Помощь с переводом
Основные строковые ресурсы Blocker находятся здесь:

`app-compose/src/main/res/values/strings.xml`  
`core/[module]/src/main/res/values/strings.xml`  
`sync/[module]/src/main/res/values/strings.xml`  
`feature/[module]/src/main/res/values/strings.xml`  

Переведите нужные файлы и положите их в соответствующие папки (`[module]/src/main/res/values-[lang]/strings.xml`).  

Также переводить можно через [Weblate](https://weblate.sanmer.app/projects/blocker/) (спасибо [@SanmerDev](https://github.com/SanmerDev) за предоставленный сервис).

## Частые вопросы (FAQ)

1. Почему в режиме Shizuku не получается изменить состояние компонента?

* Shizuku, запущенный через ADB, может управлять компонентами только в приложениях с флагом `test-only`. Для обычных приложений нужен Shizuku с правами root. Если Android отклоняет изменение компонента под правами ADB, Blocker предложит перезапустить Shizuku с root и повторить попытку.

2. Есть ли в Blocker аналитика или закрытые библиотеки?

* Нет. Blocker — полностью открытое приложение без Firebase, Google Mobile Services и SDK телеметрии во всех каналах распространения ([GitHub Releases](https://github.com/lihenggui/blocker/releases), [F-Droid](https://f-droid.org/packages/com.merxury.blocker/) и Google Play). Локальные журналы работы и сбоев остаются на устройстве и отправляются только тогда, когда вы сами выбираете **Экспорт журнала ошибок** в разделе **Поддержка и обратная связь**.
