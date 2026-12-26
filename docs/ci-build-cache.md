# Кэш сборки production-образа — 0399, 26 декабря 2026

`.github/actions/build-image` собирает полный существующий `Dockerfile` для
`linux/amd64`: frontend, jar и runtime. Вход `sha` — полный `github.sha`,
совпадающий с HEAD checkout. Выход — локальный `partsflow:ci`; публикации из
этого action нет. Dockerfile и его правила исполнения тестов не меняются.

BuildKit сохраняет слои в GHA cache только на `push` в `main`. Остальные
ветки читают доступный main cache; произвольный PR не записывает источник,
который затем потребляет main. Scope включает платформу и hash Dockerfile,
`.dockerignore`, pom, `.mvn`, package.json и package-lock. Внутренние ключи
BuildKit учитывают содержимое всех COPY и команды RUN: scope не является
заменой инвалидирования исходников. APP_VERSION остаётся аргументом последнего
Maven RUN, поэтому слои npm ci/dependency:go-offline переживают новый SHA,
а build-info внутри jar обязан обновиться.

Кэш не разрешает пропустить build или проверку результата. После каждого
build из runtime извлекается `/app/app.jar` (без запуска приложения),
сверяются `build.sha` и непустой `static/index.html`. Ошибка сборки, неверный
SHA, отсутствие jar/frontend дают красный исход и на холодном, и на тёплом
пути. Испорченный cache может дать ошибку BuildKit; успешного результата
из одного факта существования cache нет. Автоматический `.dockerbuild`
artifact выключен: потребителя/уборщика у него нет.

`.dockerignore` исключает локальные зависимости и результаты прежней сборки,
`.scratch`, git и секреты ячейки из передаваемого контекста. Исходники и тесты
остаются входами Dockerfile. Ни secrets, ни build secrets action не принимает.

## Интерфейс workflow

В `deploy` после установки Python-зависимостей:

```yaml
- name: Контракт сборки и передачи образа
  run: python3 tools/ci-image.py --selftest
- name: Сборка боевого образа с кэшем
  uses: ./.github/actions/build-image
  with:
    sha: ${{ github.sha }}
- name: Образ файлом
  if: github.event_name == 'push'
  run: python3 tools/ci-image.py save '${{ github.sha }}' /tmp/partsflow-image.tar
```

Существующий `upload-artifact` с именем `app-image` получает **оба** файла:

```yaml
path: |
  /tmp/partsflow-image.tar
  /tmp/partsflow-image.tar.json
```

Сохраняются `if: github.event_name == 'push'`, `retention-days: 1` и прежний
уборщик `app-image` с `always()`. На PR образ проверяется, файл не выгружается.

В `publish` после download `app-image` в `/tmp`:

```yaml
run: |
  set -euo pipefail
  python3 tools/ci-image.py load '${{ github.sha }}' /tmp/partsflow-image.tar
  docker tag partsflow:ci '${{ steps.image.outputs.ref }}'
  docker push '${{ steps.image.outputs.ref }}'
```

`save` проверяет jar, сохраняет образ и receipt с полным SHA, image ID и
SHA256 tar. `load` проверяет receipt и файл перед Docker load, затем image ID
и jar после загрузки. У helper нет команды сборки или публикации. Все
существующие `needs` и защита вердикта публикации остаются обязательными.
Сам файл workflow принадлежит 0396; этот документ задаёт интерфейс 0399.

## Проверки и границы замера

`python3 tools/ci-image.py --selftest` проверяет протокол Docker без daemon:
roundtrip, неверный SHA в jar до сохранения и после загрузки, отсутствие
frontend/receipt, испорченные jar/tar, подмену image ID, отсутствие результата
save, отказ Docker и конфигурацию composite. Это не холодная production-сборка.
Возвраты дефектов в плоских `.scratch/` копиях: снятие сверки SHA, пропуск
проверки перед save, пересборка перед load, снятие хэша tar, повторное
использование старого save и пропуск production build. Каждая живая копия
сначала проходит selftest, затем краснеет на своей подделке.

В исходном run 51963057447 Docker build занимал 66 с, npm ci — 5 с, Maven
warmup — 28 с (свидетельство задачи 0395). setup-java и setup-node уже
кэшируют зависимости: второго Maven/npm cache здесь нет. Это меньший резерв,
чем исполнение тестов, и ускорение общего CI из этих чисел не следует.

Реальный замер требует двух прогонов с одинаковым scope: холодный main,
создавший GHA cache, и следующий тёплый main. Сравнить queue, setup,
Buildx setup/build/cache export, число CACHED в BuildKit progress и cache
hit/miss setup-java/setup-node; runner-minutes считать по всем jobs. Отдельно
проверить новый SHA при неизменных зависимостях. Отсутствие cache или доступа
к реестру не записывается как тёплый успех. Локальный external-cache
эксперимент должен использовать два своих builder: экспорт первого и импорт
во втором, чтобы внутренний cache daemon не выдавался за сохранённый GHA.
Применение GHA cache и эффект на общий путь измеряются в сводном CI 0396;
локальные selftests такого эффекта не доказывают.
