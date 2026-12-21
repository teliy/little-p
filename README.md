# Little P

**Little P** — маленький GUI-прокси для Android и Android TV: внутри настоящий
little-t tor (демон, без Tor Browser) с мостами **Snowflake**, **obfs4** и
**meek_lite**.
Приложение поднимает локальный SOCKS5-прокси **127.0.0.1:9050** — к нему
подключайте любые приложения, которые умеют SOCKS5.

> Название — шутка-параллель: «little-t tor» → «little-p» (proxy).

- Минимальная версия: **Android 9 (API 28)**, целевая — Android 14
- Платформы: **телефон и Android TV** (навигация с пульта D-pad поддерживается)
- Языки интерфейса: **Русский / English / 中文** — выбираются автоматически по
  языку системы телефона (в приложении нет переключателя, он и не нужен)
- Сборка: Kotlin, tor бинарно берётся из Maven-артефакта
  `info.guardianproject:tor-android` (то же ядро, что и в Orbot),
  pluggable-transport'ы (snowflake-client и obfs4proxy) собираются из исходников на Go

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
| Обновить мосты | Кнопка «Обновить мосты» (запрашивает свежие snowflake **и** obfs4 мосты с bridges.torproject.org и перезапускает tor) |
| **Свои мосты** | Кнопка «Мои мосты»: ввод любых мостов вручную (по одному в строке; obfs4, snowflake, meek_lite и vanilla; строки с bridges.torproject.org или от ботов вставляйте ровно как получили — «(http://…)» и префикс «Bridge » обрабатываются автоматически). Сохранить/Очистить — tor перезапускается сразу |
| **Проверка обновлений** | Кнопка «Обновления»: сверяет версию с релизом `latest` на GitHub, скачивает APK через DownloadManager и открывает установщик |
| Остановить Tor | Кнопка «Остановить Tor» — работает в любой фазе, даже если подключение зависло (например, на `conn_done_pt`): SIGTERM/SIGKILL для tor **и** его дочерних процессов (snowflake, obfs4proxy) |
| **VPN-туннель по приложениям** | Секция «VPN-туннель»: «Выбрать приложения» + «Включить туннель» — трафик выбранных приложений идёт через Tor без настройки SOCKS у самих приложений (см. раздел ниже) |
| Язык интерфейса | Строка «Язык: …» — следует настройкам телефона; ниже — версия приложения |

Состояние держит foreground-сервис с уведомлением в шторке
(«Tor запущен · SOCKS5 127.0.0.1:9050»), поэтому прокси не убивается системой.

## VPN-туннель по приложениям (пер-приложенческий режим)

Кроме SOCKS-порта little-p умеет заворачивать трафик **выбранных приложений**
в Tor через Android VPN (`VpnService`) — без root:

1. Запусти Tor (мосты — как обычно).
2. В секции «VPN-туннель» нажми **«Выбрать приложения»** и отметь нужные.
3. Нажми **«Включить туннель»** и подтверди системный диалог VPN.

Два режима:

- **по умолчанию**: через Tor идут **только выбранные** приложения;
- переключатель «Режим исключения»: через Tor идут **все, кроме выбранных**.

Технически: TUN-интерфейс обслуживает встроенный движок **sing-box (libbox)**,
который направляет TCP в SOCKS5 tor (127.0.0.1:9050), перехватывает **весь DNS**
(UDP/TCP порт 53, включая «зашитые» в приложениях 8.8.8.8) и резолвит его через
нативный DNS-резолвер Tor (DNSPort 127.0.0.1:9053 — резолв идёт через
тор-цепочки, как у SOCKS5h), а LAN (192.168.x, 10.x и т.п.) пускает напрямую.
Само little-p из туннеля всегда исключено — иначе tor зациклился бы сам на себе.
Android допускает только один активный VPN на устройстве.

## Как это устроено

```
┌─────────────────────── little-p (приложение) ───────────────────────┐
│  MainActivity (статус, кнопки)                                                     │
│  TorProxyService (foreground, уведомление)                                         │
│  TorManager:                                                                       │
│    • exec libtor.so  -f torrc  --DataDirectory …                                   │
│    • ControlPort 127.0.0.1:9051, авторизация по cookie                             │
│    • GETINFO process/pid, traffic/read, traffic/written                            │
│    • события BOOTSTRAP / CIRCUIT_ESTABLISHED                                       │
│    • проверка выхода через SOCKS5 → http://ip-api.com                              │
│  torrc (генерируется в filesDir):                                                  │
│    SocksPort 9050                                                                  │
│    ClientTransportPlugin snowflake exec …/libsnowflake-client.so                   │
│    ClientTransportPlugin obfs4    exec …/libobfs4proxy.so                          │
│    ClientTransportPlugin meek_lite exec …/libobfs4proxy.so                         │
│    Bridge … (по умолчанию — стандартная снежинка; свои — из bridges.txt)           │
└──────────────────────────────────────────────────────────────────────┘
```

- `libtor.so` (tor 0.4.9.x для arm64-v8a / armeabi-v7a / x86_64) приходит из
  артефакта `info.guardianproject:tor-android:0.4.9.5`.
- `libsnowflake-client.so` и `libobfs4proxy.so` (обслуживает obfs4 и meek_lite)
  собираются скриптом [`scripts/build-transports.sh`](scripts/build-transports.sh)
  через Go module proxy. В CI это делается автоматически для всех ABI
  (arm64-v8a, armeabi-v7a, x86_64; x86 — для obfs4proxy; снежинка для x86
  пропускается без NDK).
- Движок VPN-туннеля `libbox.aar` собирается для тех же четырёх ABI.
- Бинарники упаковываются в `jniLibs` и распаковываются на устройстве
  (`useLegacyPackaging = true`) — tor и транспорты запускаются из
  `nativeLibraryDir`, это разрешённый на Android способ запускать бинарники.

## Быстрый старт: готовый APK через GitHub Actions (1 минута)

Workflow сборки уже в репозитории: [`.github/workflows/build.yml`](.github/workflows/build.yml).
CI запускается сам на каждый push в `main` (и на теги `v…`) и:

   - собирает транспорты (snowflake + obfs4proxy), движок туннеля libbox
     (sing-box v1.14.10) и APK (debug **и** release);
   - подписывает оба APK **стабильным ключом** из GitHub Secrets
     `KS_BASE64` / `KS_PASS` (ключ сгенерирован один раз, см. ниже), поэтому
     каждое обновление ставится поверх предыдущего без удаления;
   - кладёт артефакт `little-p-apk-<номер сборки>`;
   - публикует pre-release **`latest`** с файлами
     `little-p-1.1.<N>-release.apk`, `…-debug.apk` и `version.json`
     (именно оттуда приложение берёт обновления).

Вкладка **Releases** → `latest` → скачивай APK и ставь на телефон/ТВ.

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
- Поддерживаемые типы мостов: **obfs4**, **snowflake**, **meek_lite** и
  vanilla (host:port [отпечаток]). Строки от ботов вставляй как есть —
  приложение само уберёт «(http://…)» и лишний текст вокруг мостов.

## Сборка из исходников

Нужно: Android Studio (AGP 8.7+) и Go 1.26+.

```bash
git clone https://github.com/teliy/little-p.git
cd little-p
bash scripts/build-transports.sh  # jniLibs/<abi>/libsnowflake-client.so + libobfs4proxy.so
bash scripts/build-libbox.sh      # app/libs/libbox.aar — движок VPN-туннеля (нужны ANDROID_HOME/NDK)
# дальше — открыть проект в Android Studio и нажать Run
# либо: gradle assembleDebug
```

Без транспортов сборка тоже пройдёт, но приложение предупредит, что нужного
`.so` нет (соответствующие мосты не подключатся). **Без `libbox.aar`** код
VPN-туннеля не скомпилируется — в CI он собирается автоматически, локально
запусти `scripts/build-libbox.sh`. Чтобы все сборки ставились поверх друг друга,
подложи один и тот же keystore:
`KS_FILE=/путь/little-p.keystore KS_PASS=<пароль> gradle assembleRelease`.

## Как подключать клиенты

Адрес: **SOCKS5 → 127.0.0.1:9050** (телефон) — тот же адрес и на TV.

```bash
# Termux / adb shell
curl --socks5-hostname 127.0.0.1:9050 https://check.torproject.org/api/ip
```

- Приложения с поддержкой SOCKS5 (некоторые браузеры, мессенджеры, Termux,
  yt-dlp и т.п.) просто указывают этот адрес.
- Если приложение не умеет SOCKS5 — используй **VPN-туннель по приложениям**
  (секция «VPN-туннель»: выбираешь приложения → их трафик идёт через Tor через
  системный VPN, root не нужен).
- На Android TV подключайте приложения, умеющие прокси, либо используйте
  адрес с другой машины через adb reverse (при необходимости).

## Языки интерфейса

Приложение берёт язык из настроек телефона: `values-ru/` — русский,
`values-zh/` — китайский, `values/` — английский (по умолчанию). Приложение
объявляет `localeConfig`, поэтому на Android 13+ поддерживается и per-app
язык из системных настроек.

## Ограничения и заметки о безопасности

- Root не нужен и не рекомендуется: tor никогда не запускается от root.
- Весь трафик приложения идёт через мосты (snowflake/obfs4); если мосты
  недоступны в вашей сети, нажмите «Обновить мосты» или введите свои
  («Мои мосты»). Если bridges.torproject.org заблокирован, получи obfs4-мосты
  у @GetBridgesBot в Telegram или по почте bridges@torproject.org.
- `bridges.txt` и сгенерированный `torrc` лежат в приватной папке приложения.
- Проверка выходного узла делает запрос к `ip-api.com` уже **через tor**
  (у бесплатного ip-api есть лимит запросов с общего exit-IP — редкие
  «не удалось проверить» могут быть лимитом, а не проблемой tor).
- Tor SOCKS5 не переносит UDP: в VPN-туннеле не-DNS UDP (QUIC, WebRTC, NTP)
  явно блокируется — приложения откатываются на TCP. Голосовые звонки и
  игры, требующие UDP, через туннель работать не будут.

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
│   ├── Format.kt              # «1.0 KB/s»
│   └── tunnel/                # VPN-туннель по приложениям (sing-box/libbox)
│       ├── TunnelVpnService.kt     # VpnService + PlatformInterface для libbox
│       ├── AppPickerActivity.kt    # выбор приложений (2 режима, поиск)
│       ├── TunnelConfig.kt         # JSON-конфиг sing-box
│       └── TunnelPrefs.kt          # настройки режима и списка приложений
├── app/src/main/res/          # layout, строки en/ru/zh, иконки, TV-banner
├── scripts/build-transports.sh # сборка libsnowflake-client.so + libobfs4proxy.so (Go)
├── scripts/build-libbox.sh     # сборка libbox.aar (gomobile, sing-box v1.14.10)
└── .github/workflows/build.yml # CI: транспорты + libbox + APK → релиз «latest»
```

## Лицензия

MIT для кода репозитория; tor — BSD 3-Clause (The Tor Project),
snowflake — MIT (Tor Project Anti-Censorship Team). Подробности в [LICENSE](LICENSE).
