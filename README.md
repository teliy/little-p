# Little P

**Little P** — маленький GUI-прокси для Android и Android TV: внутри настоя
little-t tor (демон, без Tor Browser) со снежными мостами **Snowflake**.
Приложение поднимает локальный SOCKS5-прокси **127.0.0.1:9050** — к нему
подключайте любые приложения, которые умеют SOCKS5.

> Название — шутка-параллель: «little-t tor» → «little-p» (proxy).

- Минимальная версия: **Android 9 (API 28)**, целевая — Android 14
- Платформы: **телефон и Android TV** (навигация с пульта D-pad поддерживается)
- Языки интерфейса: **Русский / English / 中文** — выбираются автоматически по
  языку системы телефона (в приложении нет переключателя, он и не нужен)
- Сборка: Kotlin, tor бинарно берётся из Maven-артефакта
  `info.guardianproject:tor-android` (то же ядро, что и в Orbot),
  snowflake-client собирается из исходников снежинки на Go

## Что показывает и умеет (как в статус-панели Tor)

| Функция | Где в приложении |
| --- | --- |
| Tor: запущен/остановлен + **PID процесса** | Статусная строка сверху |
| Прогресс подключения (bootstrap, %) | Полоса прогресса + подпись этапа |
| **Выходной IP**, страна, провайдер | Секция «Выходной узел» |
| Скорость: приём/отдача (B/s) | Секция «Скорость» (по control-порту: `traffic/read`, `traffic/written`) |
| Количество мостов в работе | Секция «Мосты» |
| **Порт для клиентов 127.0.0.1:9050** | Большая зелёная плашка «Подключение клиентов» |
| Проверить соединение | Кнопка «Проверить соединение» (запрос через tor к ip-api.com) |
| Обновить мосты | Кнопка «Обновить мосты» (запрашивает свежие снежинки с bridges.torproject.org и перезапускает tor) |
| **Свои мосты** | Кнопка «Мои мосты»: ввод любых мостов вручную (по одному в строке; snowflake и vanilla; строки с bridges.torproject.org можно вставлять как есть). Сохранить/Очистить — tor перезапускается сразу |
| **Проверка обновлений** | Кнопка «Обновления»: сверяет версию с релизом `latest` на GitHub, скачивает APK через DownloadManager и открывает установщик |
| Остановить Tor | Кнопка «Остановить Tor» — работает в любой фазе, даже если подключение зависло (например, на `conn_done_pt`): SIGTERM/SIGKILL для tor **и** его дочерних процессов snowflake |
| Язык интерфейса | Строка «Язык: …» — следует настройкам телефона; ниже — версия приложения |

Состояние держит foreground-сервис с уведомлением в шторке
(«Tor запущен · SOCKS5 127.0.0.1:9050»), поэтому прокси не убивается системой.

## Как это устроено

```
┌─────────────────────── little-p (приложение) ───────────────────────┐
│  MainActivity (статус, кнопки)                                      │
│  TorProxyService (foreground, уведомление)                          │
│  TorManager:                                                        │
│    • exec libtor.so  -f torrc  --DataDirectory …                    │
│    • ControlPort 127.0.0.1:9051, авторизация по cookie              │
│    • GETINFO process/pid, traffic/read, traffic/written             │
│    • события BOOTSTRAP / CIRCUIT_ESTABLISHED                        │
│    • проверка выхода через SOCKS5 → http://ip-api.com               │
│  torrc (генерируется в filesDir):                                   │
│    SocksPort 9050                                                   │
│    ClientTransportPlugin snowflake exec …/libsnowflake-client.so    │
│    Bridge snowflake … (по умолчанию стандартная снежинка)           │
└──────────────────────────────────────────────────────────────────────┘
```

- `libtor.so` (tor 0.4.9.x для arm64-v8a / armeabi-v7a / x86_64) приходит из
  артефакта `info.guardianproject:tor-android:0.4.9.18.1`.
- `libsnowflake-client.so` собирается скриптом
  [`scripts/build-snowflake.sh`](scripts/build-snowflake.sh) из официального
  репозитория snowflake (чистый Go, без NDK). Он же собирается автоматически в CI.
- Бинарники упаковываются в `jniLibs` и распаковываются на устройстве
  (`useLegacyPackaging = true`) — tor и снежинка запускаются из
  `nativeLibraryDir`, это разрешённый на Android способ запускать бинарники.

## Быстрый старт: готовый APK через GitHub Actions (1 минута)

Workflow сборки лежит в репозитории как `ci/build-apk.yml` (GitHub запрещает
заливать workflow-файлы токеном без скоупа `workflow`). Чтобы включить
автосборку:

1. На GitHub открой репозиторий → `.github/workflows/build.yml` → **Edit**
   (если файла ещё нет — **Add file → Create new file** с таким путём).
2. Содержимое — скопируй целиком из [`ci/build-apk.yml`](ci/build-apk.yml)
   и закоммить.
3. После каждого push в `main` CI:
   - собирает снежинку и APK (debug **и** release);
   - release подписан debug-ключом (см. `app/build.gradle.kts`), поэтому
     **release-APK устанавливается как обычное приложение** и обновляет
     debug-версию без удаления (подпись одинаковая);
   - кладёт артефакт `little-p-apk-<номер сборки>`;
   - публикует pre-release **`latest`** со файлами
     `little-p-1.1.<N>-release.apk`, `…-debug.apk` и `version.json`
     (именно оттуда приложение берёт обновления).
4. Вкладка **Releases** → `latest` → скачивай APK и ставь на телефон/ТВ.

Версия автоматизирована: `versionCode = 100 + <номер запуска Actions>`,
`versionName = 1.1.<N>` — поэтому каждое обновление «свежее» предыдущего.

## Обновление внутри приложения

- При каждом запуске приложение тихо проверяет релиз `latest`
  (`api.github.com/repos/teliy/little-p/releases/latest`), при новой
  `versionCode` показывает диалог «Доступно обновление».
- Кнопка «Обновления» делает то же вручную (с тостами-результатами).
- Скачивание — через системный DownloadManager (видно в шторке), после
  загрузки Android предлагает установку. Первый раз нужно разрешить
  установку из этого источника (Android сам откроет нужную настройку).
- obfs4/meek мосты не поддерживаются — только snowflake и vanilla.

## Сборка из исходников

Нужно: Android Studio (AGP 8.7+) и Go 1.21+ для снежинки.

```bash
git clone https://github.com/teliy/little-p.git
cd little-p
bash scripts/build-snowflake.sh   # jniLibs/<abi>/libsnowflake-client.so
# дальше — открыть проект в Android Studio и нажать Run
# либо: gradle assembleDebug
```

Без снежинки сборка тоже пройдёт, но при запуске приложение покажет
предупреждение, что `libsnowflake-client.so` не найден (мосты не заработают).

## Как подключать клиенты

Адрес: **SOCKS5 → 127.0.0.1:9050** (телефон) — тот же адрес и на TV.

```bash
# Termux / adb shell
curl --socks5-hostname 127.0.0.1:9050 https://check.torproject.org/api/ip
```

- Приложения с поддержкой SOCKS5 (некоторые браузеры, мессенджеры, Termux,
  yt-dlp и т.п.) просто указывают этот адрес.
- «Завернуть весь трафик устройства» little-p не умеет — для этого нужен
  VPN-режим (это территория Orbot). Little P — именно прокси, как и просит
  скриншот-референс: клиенты подключаются к порту 9050.
- На Android TV подключайте приложения, умеющие прокси, либо используйте
  адрес с другой машины через adb reverse (при необходимости).

## Языки интерфейса

Приложение берёт язык из настроек телефона: `values-ru/` — русский,
`values-zh/` — китайский, `values/` — английский (по умолчанию). Приложение
объявляет `localeConfig`, поэтому на Android 13+ поддерживается и per-app
язык из системных настроек.

## Ограничения и заметки о безопасности

- Root не нужен и не рекомендуется: tor никогда не запускается от root.
- Весь трафик приложения идёт через снежинки; если Snowflake недоступен в
  вашей сети, нажмите «Обновить мосты» (нужен хотя бы один доступ к
  bridges.torproject.org, можно через VPN).
- `bridges.txt` и сгенерированный `torrc` лежат в приватной папке приложения.
- Проверка выходного узла делает запрос к `ip-api.com` уже **через tor**.

## Структура репозитория

```
little-p/
├── app/src/main/java/org/littlep/proxy/
│   ├── MainActivity.kt        # экран статуса (телефон + TV, D-pad)
│   ├── TorProxyService.kt     # foreground-сервис + уведомление
│   ├── TorManager.kt          # запуск/жёсткая остановка tor, torrc, control-порт, мосты
│   ├── TorControlClient.kt    # минимальный клиент control-протокола
│   ├── SocksHttpClient.kt     # SOCKS5-клиент для проверки выхода
│   ├── Updater.kt             # проверка обновлений + скачивание APK
│   └── Format.kt              # «1.0 KB/s»
├── app/src/main/res/          # layout, строки en/ru/zh, иконки, TV-banner
├── scripts/build-snowflake.sh # сборка libsnowflake-client.so (Go)
└── ci/build-apk.yml           # workflow для GitHub Actions (скопируй в .github/workflows/)
```

## Лицензия

MIT для кода репозитория; tor — BSD 3-Clause (The Tor Project),
snowflake — MIT (Tor Project Anti-Censorship Team). Подробности в [LICENSE](LICENSE).
