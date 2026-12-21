# Нативная сборка ZI-Ops для Linux

Windows и Linux используют одни Kotlin-исходники. Для CachyOS и других Linux x86_64 предусмотрен нативный архив со встроенной Java. Wine и Proton для него не нужны. Для сборки необходим JDK 21.

```bash
bash build-linux.sh
```

Чтобы дополнительно проверить интерфейс в графическом сеансе:

```bash
ZI_OPS_UI_TEST=1 bash build-linux.sh
```

Результат: `dist/<версия>/ZI-Ops-<версия>-linux-x86_64.tar.gz`. Распакуйте архив на Linux и запустите `ZI-Ops/bin/ZI-Ops`. Не переносите исполняемый файл отдельно от остальной папки.

## Общий ZIP

Когда готовы обе сборки одной версии, упакуйте их вместе:

```text
python3 scripts/assemble-universal.py ВЕРСИЯ ПУТЬ_К_WINDOWS_EXE ПУТЬ_К_LINUX_TAR_GZ ZI-Ops-universal.zip
```

Скрипт ожидает `ZI-Ops.exe` в папке с номером версии, например `dist/2.3.3.0/ZI-Ops.exe`. Внутри общего ZIP две папки: `Windows/` и `Linux/`. Linux-архив остаётся в формате `.tar.gz`, чтобы сохранить права запуска. Рабочие настройки в архив не кладите.

## Проверки

Версия 2.3.3.0 проверена на Windows. Для переносимого EXE доступны `--self-test` и `--ui-self-test --software-render`. Обе команды работают без рабочего конфига и Rust-сервера. Нативный Linux-бинарник, Wine и Proton пока не проверены.

Локальный сетевой стенд запускается с уже собранным приложением:

```text
python qa/offline-qa/run.py build/compose/binaries/main/app/ZI-Ops
```

Стенд поднимает тестовые FTP, WebRCON, UDP Query и HTTP на `127.0.0.1`.
