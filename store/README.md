# Публикация в Google Play

## Состояние на 22.11.2026

Раздел оставлен как история первой публикации. С тех пор приложение вышло в продакшн (см. `AGENTS.md`), поэтому пункты
«Осталось» про внутреннее и закрытое тестирование уже выполнены; новые версии выпускаются по разделу «Как выпускать версию».

Сделано:
- Приложение создано в Play Console; сборка 1.4.0 (versionCode 7) загружена во **внутреннее тестирование черновиком**.
- Карточка загружена через Fastlane на 5 языках: тексты, значок 512×512, обложка 1024×500, по 5 скриншотов.
- Разовая покупка `remove_ads` создана и активирована: базовая цена 1,99 USD, 174 региона.
- Firebase: `android/app/google-services.json` (проект `router-manager-for-zyxel`). AdMob: приложение `ca-app-pub-6420074467468909~9463913628`, баннер `…/8215953120`. Межстраничного блока нет: пустой ID в `ads.xml` выключает полноэкранную рекламу.
- Ключ загрузки (SHA-256 `27:8D:05:E0:…:CF:A0`) и его пароли лежат в Infisical (`/apps/routermanager/android`); сборка получает их через `android/scripts/release.sh`. Реестр секретов и способ восстановления: `~/dev/mobile-secrets/registry.toml`.
- Страница приложения: https://usharik.dev/apps/router-manager/ (en, ru, cs). Политика конфиденциальности: https://usharik.dev/apps/router-manager/privacy/ (en, ru, cs; uk и de — `…/privacy/uk/`, `…/privacy/de/`); приложение открывает её на языке интерфейса (строка `privacy_policy_url`). Исходники — репозиторий сайта `usharik/claudflare-domain-web`: тексты политики `site-src/app-privacy/router-manager.<язык>.html`, страница — `router-manager` в `site-src/gen_site.py` (`play=False`, пока приложение не вышло в продакшн; после выхода убрать флаг и добавить в `HOME_APPS`). Старый адрес на usharik.github.io переадресует на новый.
- Ключ Play API: общий сервисный аккаунт `github-play@…`, лежит в Infisical (`/shared/google-play`); файл `android/play-api-key.json` больше не нужен.

Осталось (только в консолях, руками):
1. **AdMob → Privacy & messaging:** создать и опубликовать сообщение GDPR для этого приложения. Сейчас UMP отвечает «no form(s) configured for the input app ID»: в ЕЭЗ не будет формы согласия, Firebase там не включится, реклама будет только неперсонализированной.
2. AdMob: зарегистрировать свои телефоны как тестовые устройства (Settings → Test devices).
3. Play Console → App content: анкеты (ответы ниже, раздел Data safety и п. 8), категория «Инструменты», контакты, сайт `https://usharik.dev/apps/router-manager/`; **Privacy policy** в App content: `https://usharik.dev/apps/router-manager/privacy/`.
4. Внутреннее тестирование: добавить тестировщиков и выпустить черновик (Release → Internal testing → Edit release → Review → Start rollout). License testing — свои аккаунты, проверить покупку и возврат.
5. Закрытое тестирование: 12 тестировщиков на 14 дней (`scripts/release.sh android promote from:internal to:alpha`), затем заявка на продакшн.

## Как выпускать версию

Секреты (ключ загрузки, ключ Play API, `google-services.json`) берутся из Infisical через `android/scripts/release.sh`
(`msec run routermanager -- bundle exec fastlane …`); правила и устранение неполадок: `AGENTS.md`.

```
cd android
bundle install                                                 # один раз
bundle exec fastlane android test                              # unit-тесты и lint, секреты не нужны
scripts/release.sh android check_access                        # ключ Play API и доступ к приложению (только чтение)
scripts/release.sh android build                               # подписанный AAB с проверкой сертификата, без загрузки
scripts/release.sh android deploy track:internal dry_run:true  # тесты → сборка → проверка в Play, ничего не публикует
scripts/release.sh android deploy track:internal               # тесты → сборка → внутреннее тестирование
scripts/release.sh android deploy track:alpha                  # то же в закрытое тестирование (alpha)
scripts/release.sh android promote from:internal to:production
scripts/release.sh android metadata                            # тексты и графика карточки из fastlane/metadata
```
Прежние имена `internal` и `closed` работают как `deploy track:internal` и `deploy track:alpha`.
Перед новой версией поднять `versionCode`/`versionName` в `android/app/build.gradle.kts`. Приложение опубликовано, поэтому выпуски загружаются со статусом `completed`; черновиком: `RELEASE_STATUS=draft`.
Графика: `swift tools/store_graphics.swift` (значок и обложка), `ANDROID_SERIAL=emulator-5600 python3 tools/store_screenshots.py` (скриншоты демо-режима без рекламы; нужна debug-сборка на эмуляторе).

## Что сделать вручную (по порядку, исходный план)

1. **Название** выбрано: «Router Manager for Zyxel» (ru/uk «Менеджер роутера для Zyxel», cs «Správce routeru pro Zyxel», de «Router-Manager für Zyxel»). «Zyxel» стоит после «for», а в описании и в «О приложении» сказано, что приложение неофициальное, — так требуют правила Play о товарных знаках. Иконка своя, без логотипа Zyxel.
2. **Firebase.** Создать проект (или добавить Android-приложение `com.usharik.routermanager` в существующий), скачать `google-services.json` в `android/app/`. Файл в Git не попадает. (Сделано: теперь файл лежит в Infisical, `/apps/routermanager/firebase`, и его записывает дорожка `build`; вручную его не скачивают.) Плагины Firebase и Crashlytics включатся сами. В Firebase → Analytics (GA4) → Data settings: выключить Google signals и персонализацию рекламы, проверить срок хранения данных (14 месяцев, как в политике).
3. **AdMob** (аккаунт `pub-6420074467468909`): добавить приложение, создать блоки «Баннер» и «Межстраничное объявление», вписать идентификаторы в `android/app/src/release/res/values/ads.xml`. Пока там тестовые ID, release не соберётся без `-PallowTestAds`. Сообщение GDPR (Privacy & messaging → European regulations) создать для этого приложения и **опубликовать**, иначе форма согласия в ЕЭЗ не появится, а Firebase там не включится; при желании — ещё сообщение для штатов США (US state regulations). **До установки release с настоящими ID** зарегистрировать свои телефоны в AdMob как тестовые устройства (Settings → Test devices), иначе свои показы и клики могут засчитать как недействительный трафик. `app-ads.txt` лежит на usharik.dev (и на usharik.github.io); в карточке Play указать сайт `https://usharik.dev/apps/router-manager/`.
4. **Ключ загрузки** создан и хранится в Infisical (`/apps/routermanager/android`); подпись приложения — Play App Signing. Сборка для Play идёт через `android/scripts/release.sh android build` (см. «Как выпускать версию»). `android/keystore.properties` остался только запасным путём для ручной `./gradlew`-сборки и новым не создаётся.

   Release-сборка **падает**, если нет `android/app/google-services.json` (его записывает дорожка `build` из Infisical), нет ключа загрузки или в `ads.xml` остались тестовые ID AdMob. Для локальной проверки без настоящих ID — флаг `-PallowTestAds` (такую сборку не загружать в Play).
5. **Политика конфиденциальности** — на usharik.dev (см. «Состояние» выше); при изменении того, какие данные приложение собирает, править `site-src/app-privacy/router-manager.*.html` в репозитории сайта на всех пяти языках.
6. **Play Console:** создать приложение, заполнить платёжный профиль продавца (Settings → Payments profile) и налоговые сведения: без них разовый товар `remove_ads` создать нельзя. Первая загрузка AAB (`android/scripts/release.sh android deploy track:internal`), затем разовый товар `remove_ads`: в Console или `android/scripts/release.sh android product price:1.99`. Товар появляется только после первой загрузки AAB.
7. **Тестирование:** внутренний трек (`android/scripts/release.sh android deploy track:internal`). Новым личным аккаунтам разработчика нужно закрытое тестирование: 12 тестировщиков в течение 14 дней до выхода в продакшн. В Settings → License testing добавить свои аккаунты и проверить покупку `remove_ads` тестовой картой и возврат денег (Order management → Refund с отзывом покупки: реклама должна вернуться).

   Тех, кто ставил APK с Google Drive, предупредить: там другая подпись, поэтому версия из Play поверх не встанет. Перед установкой из Play старую версию нужно удалить (сохранённый пароль и история устройств при этом пропадут).
8. Заполнить анкеты (App content): Data safety (ниже), Content rating (утилита, без пользовательского контента), Target audience (18+ или 13+, не для детей), Ads: «Да, есть реклама», Advertising ID: «Да», цели — реклама и аналитика, Financial features: нет, Government: нет, Health apps: нет, News apps: нет.
   **App access:** «Все или часть функций ограничены» и в инструкции для проверяющих написать, что роутер не нужен: на экране входа есть кнопка «Try without a router» («Попробовать без роутера»), она открывает демо-режим со встроенными данными без сети.
9. **После публикации:** в AdMob привязать приложение к карточке Play (Apps → App settings → Add app store details), затем проверить в AdMob статус `app-ads.txt` (Apps → app-ads.txt): он должен найти файл на сайте разработчика из карточки.

## Скидки на отключение рекламы

Скидка — предложение (offer) варианта покупки `lifetime` товара `remove_ads`, заводится скриптом:
```
ruby tools/play-remove-ads-sale.rb                                          # какие скидки есть в Play
ruby tools/play-remove-ads-sale.rb christmas-2026 40 2026-12-19 2026-12-26  # −40 % с 19.12 по 25.12 включительно (UTC)
ruby tools/play-remove-ads-sale.rb christmas-2026 off                       # выключить досрочно
```
Приложение с 1.6.1 само берёт самое дешёвое действующее предложение: в «Обзоре» карточка-объявление «Рождественская скидка …» видна всем (без порога подключений) до первого ответа, в меню, «О приложении» и диалоге после рекламы — цена со скидкой и старая цена. Объявление показывается один раз на каждый `offerId`, поэтому у каждой новой скидки должен быть новый id. Тексты сейчас рождественские (`sale_title` в `strings.xml`); для другой акции поменять строки. Более старые версии продают по полной цене.

Проведённые: `christmas-2026` — −40 %, 19–25.12.2026.

## Карточка магазина

Тексты на пяти языках (en-US, ru-RU, uk, cs-CZ, de-DE) лежат в формате Fastlane: `android/fastlane/metadata/android/<язык>/{title,short_description,full_description}.txt`. Загрузить: `android/scripts/release.sh android metadata`.

**Категория:** Инструменты. **Графика:** значок 512×512 PNG, обложка 1024×500, от 2 скриншотов телефона (лучше 4–6: Обзор, Устройства, карточка устройства, Контроль, Журнал), для каждого языка свои. Снимать на моке (`mock/mock_router.js`, в эмуляторе адрес `10.0.2.2:8443`), без реальных MAC и имён.

Черновик новых текстов, где модели стоят в начале: `store/listing-draft/` (не опубликован, ни одна дорожка его не читает).

### Совместимые модели

Приложение говорит с роутером через тот же веб-API, что и веб-интерфейс Zyxel: вход `/UserLogin` с RSA + AES, данные `/cgi-bin/DAL?oid=cardpage_status`, `lanhosts` и т. д. Тот же протокол реализует библиотека `nr7101` (интеграция Home Assistant `ha-zyxel`). Её пользователи подтвердили работу на этих моделях:

| Модель | Тип | Откуда |
|---|---|---|
| **VMG8623-T50B** | VDSL | проверено нами на живом роутере |
| VMG8825-T50, VMG3625-T50B | VDSL | README ha-zyxel |
| VMG4005-B50A | VDSL | ha-zyxel #31 (после обновления прошивки V5.17) |
| AX7501-B0 | оптика / Ethernet | README ha-zyxel |
| EX5601-T1 | Ethernet | ha-zyxel #60, #66 (после исправления одновременных сессий; у нас запросы и так идут по одному) |
| NR5103E, NR5103 v2, NR5307, NR7101, NR7102, NR7302 | 5G | README ha-zyxel, #50 |
| FWA505, FWA510, FWA710 | 5G | README ha-zyxel |
| LTE3202-M437, LTE5398-M904, LTE7490-M904 | LTE | README ha-zyxel |

Под вопросом: DX3301-T0/T1, EX5601-T0, EX3301-T0 (у пользователей ha-zyxel были проблемы, частично исправленные), T56, EE5301 (не подключились).

Оговорки для описания: на 4G/5G-моделях нет DSL-скорости линии, а состав родительского контроля и журнала может отличаться. Поэтому в описании стоит «проверено на VMG8623-T50B, должно работать с…» без обещания полной совместимости. Список моделей в описании одной строкой, без повторов, иначе Play может счесть это спамом ключевыми словами. Источники: github.com/zulufoxtrot/ha-zyxel (README и issues), github.com/zulufoxtrot/nr7101.

## Товарные знаки и авторские права

Что уже сделано:
- Название по схеме «… for Zyxel», бренд не в начале; в описании, «О приложении» и в экране лицензий написано, что приложение неофициальное и Zyxel его не одобряла.
- Иконка своя (векторный роутер), без логотипа и фирменных цветов Zyxel. В скриншотах и обложке не использовать логотип Zyxel, фото роутеров с сайта Zyxel и вид веб-интерфейса роутера.
- Протокол входа реализован для совместимости по обмену с роутером; из `nr7101`/`ha-zyxel` взят только список совместимых моделей. Код прошивки и веб-интерфейса Zyxel (JS, картинки) в приложение не входит. Если когда-нибудь переносить код из `nr7101` — сначала проверить его лицензию и указать в `open_source_licenses.txt`.
- Справочник производителей по MAC (`assets/oui.dat`) собран из открытых реестров IEEE; источник указан в экране лицензий.
- Фикстуры в репозитории обезличены (MAC, IP из 198.51.100.0/24, имена `device-N`, SSID `Net-N`).
- «О приложении» → «Лицензии открытого ПО»: текст `assets/open_source_licenses.txt` (Apache 2.0 и MIT требуют прикладывать лицензии к сборке). При добавлении библиотеки сверить список: `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`.

Остающиеся риски и решения:
- Имя пакета `com.usharik.routermanager` выбрано без товарного знака (до 1.4 было `com.usharik.zyxelrouter`): после первой загрузки в Play его не сменить, а при жалобе Zyxel пришлось бы выпускать новое приложение. Установленные с Google Drive версии 1.x со старым именем обновиться до версии из Play не могут, их нужно удалить.
- **Список моделей в описании** — номинативное использование, но 18 названий подряд Play может счесть спамом ключевыми словами. Если карточку отклонят — оставить 3–4 модели и «и другие роутеры Zyxel с тем же веб-интерфейсом».
- Если Zyxel пришлёт жалобу через Play, ответ: приложение неофициальное, бренд используется только для указания совместимости, логотипов нет.

## Data safety (ответы для анкеты)

| Вопрос | Ответ |
|---|---|
| Собирает или передаёт данные? | Да |
| Шифрование при передаче | Да |
| Можно запросить удаление | Нет (данные на сервере только у Google, без привязки к аккаунту) |
| Device or other IDs | Собирается (AdMob, Firebase): реклама, аналитика; передаётся (AdMob) |
| App interactions (App activity) | Собирается: аналитика (Firebase Analytics, в том числе события показа рекламы и покупки `remove_ads`); реклама (AdMob: показы и клики по объявлениям); передаётся (AdMob) |
| Crash logs | Собирается: аналитика (Crashlytics) |
| Diagnostics | Собирается: аналитика (Crashlytics); реклама (AdMob: сведения об устройстве и производительности); передаётся (AdMob) |
| Approximate location | AdMob может определять по IP: реклама |
| Purchase history | Собирается: функциональность приложения (Google Play Billing), аналитика (события покупки в Firebase Analytics, без платёжных данных) |
| Личная информация, контакты, фото, файлы, точное местоположение | Нет |

Пароль роутера, сведения об устройствах в сети и журнал роутера с устройства не уходят (только на сам роутер), поэтому в анкету не входят.

Пароль Wi-Fi читается с роутера только когда пользователь открывает «Поделиться сетью», обрабатывается на устройстве и нигде не сохраняется. Наружу он уходит только по явному действию пользователя — в приложение, выбранное в системном меню «Поделиться». По правилам Play это не сбор и не передача данных, поэтому в анкету не входит. В аналитику идут только `wifi_qr_shown` и `wifi_qr_shared` без имени сети и пароля.

## Что проверить перед выпуском

- Из `android/`: `scripts/release.sh android deploy track:internal dry_run:true` (unit-тесты, lint, подписанный `bundleRelease` без `-PallowTestAds`, проверка подписи AAB и проверка в Play; ничего не публикует и не отправляет в Firebase). Прямой `./gradlew :app:bundleRelease` без секретов из Infisical не пройдёт `checkReleaseConfig`.
- На реальном телефоне с Play Store: покупка `remove_ads` тестовым аккаунтом (License testing в Play Console), баннер исчезает, после переустановки покупка восстанавливается.
- Форма согласия в ЕЭЗ и пункт меню «Настройки рекламы и конфиденциальности». В ЕЭЗ без согласия (цель 1) события в DebugView не приходят; после согласия приходят. С купленным `remove_ads` формы нет.
- Демо-режим: кнопка на экране входа открывает приложение без сети и без роутера.
- В Firebase DebugView приходят события (`adb shell setprop debug.firebase.analytics.app com.usharik.routermanager`; в debug-сборке сбор выключен, проверять release или временно включить).
