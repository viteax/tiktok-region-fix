# TikTok Region Fix

Если в TikTok показываются только старые видео (в основном до 2022 года), а новых нет – значит, TikTok считает вас пользователем из России и отдаёт урезанную ленту.

Этот модуль заставляет **только TikTok** видеть немецкую SIM-карту и сеть. Остальные приложения (банки, Госуслуги, маркетплейсы) по-прежнему видят настоящую SIM-карту.

## Почему не помогает просто VPN

TikTok определяет регион не только по IP. Мы проверили на телефоне:

| Что было включено | Регион в TikTok | Лента |
|---|---|---|
| VPN (выход в Польше) | `ru` | старая |
| VPN + режим полёта | `ru` – в режиме полёта страна SIM-карты всё равно видна | старая |
| VPN + **SIM-карта вынута** | `de` | **свежая** |
| То же, потом SIM-карта вставлена обратно | `user_current_region` снова `RU` | снова старая |
| VPN + SIM-карта, но страна SIM-карты подменена на `de` | `DE` | **свежая** |

Вывод: TikTok берёт страну из SIM-карты и сети (`TelephonyManager` и системные свойства `gsm.sim.operator.*`, `gsm.operator.*`). Модуль подменяет их на `de` / `262-01` внутри TikTok.

**VPN с выходом не в России всё равно нужен** – модуль меняет только то, что TikTok видит про SIM-карту, а не ваш IP.

## Установка

### Вариант 1 – с root (Magisk) ✅ проверено

Проверено на Galaxy S20 FE, Android 16 (UN1CA), Magisk 31.1, Vector v2.2, TikTok 48.0.3.

1. Magisk с включённым Zygisk (Magisk → Настройки → Zygisk).
2. Установить [Vector](https://github.com/JingMatrix/Vector/releases) (бывший LSPosed, файл `Vector-*-Release.zip`) как модуль Magisk, перезагрузить телефон.
3. Скачать `tiktok-region-fix-*.apk` из [Releases](../../releases) и установить.
4. Включить модуль и выбрать TikTok – в менеджере Vector (открывается из уведомления «Vector») или командой:

   ```sh
   su -c 'sh /data/adb/modules/zygisk_vector/cli modules enable io.github.viteax.ttregion'
   su -c 'sh /data/adb/modules/zygisk_vector/cli scope set io.github.viteax.ttregion com.zhiliaoapp.musically/0'
   ```

5. Настройки Android → Приложения → TikTok → «Остановить».
6. Включить VPN, открыть TikTok, потянуть ленту вниз.

Если лента осталась старой даже с модулем – один раз перерегистрируйте TikTok без SIM-карты: выньте лоток, включите VPN, очистите данные TikTok (Настройки → Приложения → TikTok → Память → Очистить данные), откройте TikTok и войдите в аккаунт. Потом SIM-карту можно вставить обратно – модуль не даст TikTok снова увидеть `ru`.

Проверить, что модуль загрузился: `adb logcat | grep TTRegion` → `TTRegion: active in com.zhiliaoapp.musically -> de`.

### Вариант 2 – без root (LSPatch)

> ⚠️ Пока не проверено. Раздел будет обновлён после проверки.

[LSPatch](https://github.com/JingMatrix/LSPatch/releases) встраивает модуль прямо в TikTok, root не нужен. Минус: TikTok придётся переустановить в «пропатченном» виде – вход в аккаунт заново.

## Как проверить, что сработало

- **Без root:** в ленте снова появились свежие видео.
- **С root:** посмотреть, что TikTok записал у себя:

  ```sh
  su -c 'grep -ohE "<string name=\"(store_region|user_current_region)\">[^<]*" /data/data/com.zhiliaoapp.musically/shared_prefs/*.xml'
  ```

  Должно быть `de` / `DE`. Если `user_current_region` – `RU`, модуль не применился.

## Если что-то не так

- **Сразу после включения VPN сайты не открываются несколько секунд.** Если включён «Частный DNS» (например AdGuard), Android сначала проверяет его через VPN. Подождите 5–10 секунд.
- **Лента всё ещё старая.** Остановите TikTok (Настройки → Приложения → TikTok → Остановить) и откройте заново – модуль срабатывает при запуске приложения.

## Сборка

APK собирает GitHub Actions (`.github/workflows/build.yml`) на каждый push; на тег `v*` создаётся релиз. Локально: JDK 17, Android SDK, `gradle :app:assembleRelease`.
