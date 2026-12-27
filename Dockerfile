# Значения из ops/images.yml передаёт .github/actions/build-image.
# Для локальной сборки см. docs/deployment.md, «Зеркало образов».
ARG NODE_IMAGE
ARG MAVEN_IMAGE
ARG ECLIPSE_TEMURIN_IMAGE

# Сборка фронтенда.
#
# Отдельным этапом, а не рядом с бэкендом: node нужен только здесь, и тащить
# его в рабочий образ незачем.
FROM ${NODE_IMAGE} AS frontend
WORKDIR /frontend

# Зависимости отдельным слоем: package.json меняется редко, исходники — каждый
# коммит, и без этого разделения npm ci перезапускается на каждой сборке.
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci

COPY frontend/ ./
RUN npm run build


# Сборка бэкенда.
FROM ${MAVEN_IMAGE} AS backend
WORKDIR /build

COPY pom.xml ./
COPY .mvn .mvn
COPY mvnw ./
# Прогреваем локальный репозиторий тем же слоем, что и pom: иначе каждая правка
# кода тянет полсотни мегабайт зависимостей заново.
RUN mvn -B -ntp dependency:go-offline

COPY src src
COPY db db

# PWA собирается в статику приложения: в бою фронтенд и API живут на одном
# домене — сессия в cookie и CSRF-токен из cookie иначе не работают.
COPY --from=frontend /frontend/dist src/main/resources/static

# SHA коммита, из которого собирают образ (задача 0130). Пустое умолчание —
# это не «забыли»: местная сборка образом не является, и приложение обязано
# отвечать «версия не названа», а не выдавать за версию номер из pom.
#
# Аргументом сборки, потому что больше взять его негде: в pom версия
# не меняется от сборки к сборке, а .git в контекст сборки не копируется
# (и в рабочей копии git его вовсе нет — там файл-указатель).
#
# ПОСЛЕ прогрева зависимостей намеренно: ARG перед `dependency:go-offline`
# ломал бы его слой на каждом коммите — полсотни мегабайт заново.
ARG APP_VERSION=""

# Тесты здесь не гоняются: они поднимают Postgres через Testcontainers,
# то есть требуют доступа к докеру изнутри сборки образа. Их место в CI,
# и там они уже есть.
#
# SHA уезжает в META-INF/build-info.properties внутрь jar (цель build-info
# у spring-boot-maven-plugin, см. pom.xml): подменить его в работающем
# контейнере нечем, а переменную окружения — можно.
# Форма `${APP_VERSION:+…}` — не украшение: при пустом аргументе флаг
# не подставляется вовсе, и действует умолчание-заглушка из pom. Передать
# пустое значение нельзя — цель build-info отвергает пустое свойство
# («Additional property 'sha' is illegal as its value is null»), то есть
# `docker build` без --build-arg падал бы на сборке артефакта.
RUN mvn -B -ntp -DskipTests ${APP_VERSION:+-Dapp.build.sha=$APP_VERSION} package


FROM ${ECLIPSE_TEMURIN_IMAGE} AS runtime
WORKDIR /app

# Не от root: приложению не нужны права ни на что, кроме своего каталога.
RUN addgroup -S partsflow && adduser -S partsflow -G partsflow
USER partsflow

COPY --from=backend /build/target/*.jar app.jar

EXPOSE 8080

# Проверка живости: балансировщик и docker compose ждут её до выпуска трафика.
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=5 \
    CMD wget -qO- http://localhost:8080/actuator/health | grep -q '"status":"UP"'

# MaxRAMPercentage вместо фиксированного Xmx: предел памяти задаётся
# контейнеру, и JVM обязана считать кучу от него, а не от памяти хоста —
# иначе она увидит всю машину и её убьёт OOM killer.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"

# Аргументы доезжают до приложения, а не теряются. Без "$@" (и без "--",
# который занимает место $0) `docker compose run --rm app-green --schema-sync`
# (так зовёт ops/schema-sync.sh) отдал бы флаг оболочке, та бы его молча
# проглотила — и одноразовый контейнер миграций поднялся бы обычным
# приложением, заняв порт у работающего.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar \"$@\"", "--"]
