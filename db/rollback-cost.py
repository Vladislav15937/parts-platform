#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Цена отката: чем обойдётся возврат схемы вниз — до того, как его сделали.

  ./db/rollback-cost.py                    сторож: у каждой потери названа цена
  ./db/rollback-cost.py --from 138 --to 135   что снимет откат между версиями
  ./db/rollback-cost.py --count 3          то же, но «на три changeset'а вниз»
  ./db/rollback-cost.py --selftest         проверка самого сторожа

ЧЕГО НЕ ЗАКРЫВАЕТ МЕХАНИКА. `db/verify-rollback.py` (задача 0081) отвечает
на вопрос «вернётся ли схема той же». Структурно верный откат при этом может
потерять данные, и потеря невидима: колонка на месте, тип тот же, индекс тот же.

Пример не выдуманный. Откат `064-part-number` снимает `part.number` —
порядковые номера позиций. Повторный накат раздаёт их заново,
`row_number() OVER (ORDER BY id)`, и если между откатом и накатом удалена
хоть одна позиция, номера **сдвинутся**: «посмотри позицию 347» станет другой
деталью, а сверка схемы этого не увидит. Тот же класс у `066-company-settings`:
откат снимает таблицу вместе с заданным владельцем сроком резерва, и повторный
накат вернёт умолчание — три дня. Внешне всё цело, настройка клиента молча
заменена.

ЧТО СДЕЛАНО. Определить потерю проверка не может, но может **потребовать
пометки** у подозрительного отката — того, где стоит `DROP TABLE`,
`DROP COLUMN`, `DELETE` или `UPDATE`. Ненаписанная причина — отказ, как
у разрешённых пар в стороже схем. А собрав пометки по changeset'ам между
двумя версиями, шаг выкладки печатает цену отката сам, а не человек
её вспоминает.

ГДЕ ЖИВЁТ ПОМЕТКА — И ПОЧЕМУ В ДВУХ МЕСТАХ. У нового changeset'а она стоит
рядом с `--rollback`, потому что знает о потере только его автор:

    --rollback-теряет порядковые номера позиций: раздаются заново
    --rollback ALTER TABLE ${tenant.schema}.part DROP COLUMN number;

Liquibase такую строку не читает как откат — проверено прогоном: в выводе
`rollback-count-sql` остаётся ровно настоящая инструкция, а накат и откат
проходят как раньше.

А у 66 выпущенных changeset'ов пометке внутри взяться неоткуда: **их нельзя
трогать вообще**. Текст отката и комментарии входят в чек-сумму, и правка
валит накат у всех уже заведённых арендаторов — это измерено на живых схемах
(db/CLAUDE.md). Поэтому их цена лежит здесь, в `ПОТЕРИ`, — одним списком,
заполненным перебором всех 138 changeset'ов схемы арендатора. Дописывать
сюда новое **нельзя**: новый changeset обязан нести пометку внутри, и сторож
этого требует отдельно.

ОБЩАЯ СХЕМА (0104). Сторож без флагов проверяет оба набора. Печать
отдельной цепочки: --group catalog --from 42 --to 14. Это порядковые
версии из манифеста, не числа в идентификаторах: catalog-050 стоит 15-м.
Справочники названы отдельно от живых сессий, почтовых очередей, реестра
клиентов и кодов входа. Пробел общей схемы нельзя оправдывать словом seed.
Выпущенные SQL остаются неизменными: их цена в ПОТЕРИ. Новые миграции обоих
наборов обязаны нести цену рядом с откатом.
"""
import argparse
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

# Свой каталог — в путь поиска, до импорта соседа. Запущенный скриптом файл
# кладёт туда свой каталог сам, а ЗАГРУЖЕННЫЙ модулем — нет: `tools/deploy-plan.py`
# берёт этот файл через importlib из корня репозитория (ему нужен `read()`,
# чтобы порядок наката считался одним выражением на весь проект), и тогда
# sys.path[0] — это `tools/`, а `rollback_floor` не находится вовсе. Модуль,
# который грузят другие, за свои зависимости отвечает сам: иначе тот же шов
# вернётся у следующего, кто его загрузит.
_HERE = os.path.dirname(os.path.abspath(__file__))
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

import rollback_floor  # noqa: E402  — после правки sys.path, см. выше

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CHANGELOG = os.path.join(ROOT, "db", "changelog")
MANIFEST = "db.changelog-tenant.xml"
MANIFESTS = {"tenant": MANIFEST, "catalog": "db.changelog-catalog.xml"}

# Что считается подозрительным откатом. Список ровно из задачи 0082: операции,
# после которых данных может не стать. Проверка не решает, есть потеря или нет,
# — она требует, чтобы на этот вопрос ответил человек.
РИСК = re.compile(r'\b(DROP\s+TABLE|DROP\s+COLUMN|DROP\s+SCHEMA|DELETE\s+FROM'
                  r'|UPDATE|TRUNCATE)\b', re.IGNORECASE)

МЕТКА = "--rollback-теряет"

# Цена отката выпущенных changeset'ов. Заполнено перебором: 81 откат из 138
# несёт одну из рискованных операций, и у каждого написано, что именно теряет
# ПОЛЬЗОВАТЕЛЬ, а не какой объект исчезает из схемы. «Снимается таблица
# part_stock» человеку не говорит ничего; «раскладка остатка по складам»
# говорит.
#
# Пустая строка не принимается: причина и есть то, что отличает разбор
# от отписки.
ПОТЕРИ = {
    "tenant-001-schema":
        "всю схему арендатора целиком — склад, продажи, журналы, ссылки "
        "на снимки. Этот changeset не откатывают вовсе: и db/verify.sh, "
        "и db/verify-rollback.py останавливаются на нём",
    "tenant-010-branch": "справочник филиалов со всеми заведёнными филиалами",
    "tenant-011-tenant-member":
        "всех сотрудников компании вместе с ролями — после отката в кабинет "
        "не войдёт никто",
    "tenant-012-warehouse": "склады компании; позициям негде будет лежать",
    "tenant-013-storage-cell":
        "ячейки хранения — адреса полок, по которым ищут деталь и печатают "
        "этикетки",
    "tenant-020-donor": "все машины-доноры: VIN, марку, модель, номер кузова",
    "tenant-021-donor-cost":
        "затраты по машине — то, из чего считается её окупаемость",
    "tenant-030-part":
        "весь склад: номенклатуру целиком с ценами, наименованиями "
        "и публичными кодами",
    "tenant-031-part-oem":
        "номера производителя у позиций — по ним ищут деталь и сводят кроссы",
    "tenant-032-part-applicability": "применимость позиций к машинам",
    "tenant-033-part-photo":
        "ссылки на снимки позиций. Сами файлы останутся в хранилище, но какой "
        "чей — будет неизвестно",
    "tenant-040-stock-movement":
        "журнал движений склада — документ, которым отвечают на «кто унёс "
        "деталь»",
    "tenant-045-inventory": "все пересчёты вместе с их листами обхода",
    "tenant-050-customer":
        "справочник покупателей: имена, телефоны, остатки лицевых счетов",
    "tenant-051-deal":
        "все сделки вместе с их номерами. Повторный накат начнёт нумерацию "
        "заново — «сделка №20» станет другой сделкой",
    "tenant-052-deal-item": "состав сделок: что именно продано",
    "tenant-053-payment": "все платежи компании — кассу целиком",
    "tenant-054-deal-return": "возвраты",
    "tenant-055-reservation": "резервы товара под клиентов",
    "tenant-060-marketplace-account":
        "выгрузки на площадки: отбор, ссылки, токены. Ссылку прописывает "
        "у себя техспециалист площадки руками, и новая будет другой",
    "tenant-061-listing": "объявления, связывающие позицию с площадкой",
    "tenant-062-publication-log": "журнал отправок на площадку",
    "tenant-063-price-rule": "правила цены",
    "tenant-070-outbox":
        "неотправленные события: то, что ещё не уехало на площадку, "
        "не уедет вовсе",
    "tenant-071-audit-log":
        "журнал изменений — на «кто уронил цену» отвечать будет нечем",
    "tenant-090-supply": "поставки и партии со своими номерами",
    "tenant-091-donor-logistics":
        "логистические поля машины: комплектацию, цвет, коробку, привод, руль",
    "tenant-092-part-stock":
        "раскладку остатка по складам: сколько чего и где лежит",
    "tenant-093-stock-movement-warehouse":
        "склад отправления и назначения у движений и ссылку на документ — "
        "журнал перестанет отвечать, куда именно уехала деталь",
    "tenant-094-stock-document":
        "складские документы (приёмки, перевозки, списания) с номерами "
        "и составом",
    "tenant-096-part-name":
        "справочник наименований и сопоставления написаний — после переезда "
        "клиента их сотни",
    "tenant-097-part-attributes":
        "стороны позиции, старые данные переезда, автора и момент правки цены",
    "tenant-100-deal-source": "справочник источников сделок",
    "tenant-101-payment-source":
        "справочник способов оплаты. Платежи останутся без записанного "
        "способа, и «сколько прошло наличными» перестанет считаться",
    "tenant-102-customer-account":
        "журнал лицевого счёта клиента и реквизиты покупателя (ИНН, название, "
        "заметки); остаток счёта пересчитывать будет не из чего",
    "tenant-105-deal-fields":
        "срок резерва, внесённую оплату, склад и момент выдачи у сделок; "
        "перечень статусов сужается обратно",
    "tenant-106-deal-item-status": "статус строки сделки и склад выдачи по ней",
    "tenant-107-payment-document":
        "направление платежа (приход или расход), способ оплаты, комментарий "
        "и привязку к клиенту: расходные платежи станут неотличимы "
        "от приходных",
    "tenant-108-return-document":
        "документы возврата — номер, клиента, склад возврата, статус "
        "и состав; возврат снова станет одной строкой в сделке",
    "tenant-109-document-event":
        "историю документа: кто и что делал со сделкой",
    "tenant-110-part-stock-available":
        "ничего: снимается генерируемая колонка свободного остатка, "
        "вычислявшаяся из qty и qty_reserved",
    "tenant-140-member-credentials":
        "логины и пароли сотрудников — после отката вход закрыт для всех",
    "tenant-150-client-request-id":
        "ключи идемпотентности приёмки и запроса ссылки на снимок: повтор "
        "из офлайн-очереди заведёт вторую позицию",
    "tenant-160-processed-event":
        "отметки об уже обработанных событиях — обработчики повторят их",
    "tenant-161-event-dead-letter":
        "разбор недоставленных событий вместе с тем, что ждёт человека",
    "tenant-170-feed-token":
        "токены выгрузок: постоянные ссылки, прописанные у площадки, "
        "перестанут работать",
    "tenant-190-import-run": "журнал переездов и импортов",
    "tenant-200-dead-letter-retry":
        "расписание повторов и отметки о разборе недоставленных событий",
    "tenant-210-donor-legacy-code":
        "старый код машины из прежней системы — то, чем сверяют переехавшее",
    "tenant-230-deal-source-seed":
        "заведённые источники сделок («Дром», «Авито», «Звонок»…). Если "
        "по ним уже есть сделки, откат упрётся во внешний ключ и не пройдёт",
    "tenant-231-deal-external-order":
        "заказы с площадок: номер заказа, площадку, срок ответа — "
        "идемпотентность по номеру заказа пропадёт",
    "tenant-240-service": "справочник услуг",
    "tenant-241-deal-service": "услуги, добавленные в сделки",
    "tenant-260-feed-filters": "отбор выгрузки: цену, состояния, склады",
    "tenant-270-deal-version":
        "счётчик версии сделки — защиту от одновременной правки",
    "tenant-280-feed-lists":
        "списки марок и видов деталей в отборе выгрузки",
    "tenant-290-deal-share":
        "ссылки, которыми сделку показывают покупателю",
    "tenant-300-product-line":
        "линию товара — запчасть это или колесо; вкладка «Шины и диски» "
        "опустеет",
    "tenant-301-part-wheel":
        "шинные и дисковые характеристики позиций и номера комплектов",
    "tenant-310-donor-body-engine": "код кузова и двигателя машины",
    "tenant-033-photo-import":
        "очередь переноса фотографий из прежней системы",
    "tenant-037-inventory-line-applied":
        "отметку о проведении строки пересчёта: проведённый пересчёт станет "
        "неотличим от непроведённого",
    "tenant-039-part-catalog-parity":
        "ссылку на ролик, текстовый блок и автора последней правки позиции",
    "tenant-041-wheel-parity":
        "шинные признаки: шипы, сезон, run-flat, тип протектора, маркировку",
    "tenant-042-wheel-brands": "марку и модель диска",
    "tenant-043-outbox-claim":
        "отметку о взятии события в работу — релей может отправить одно "
        "событие дважды",
    "tenant-044-feed-dirty":
        "очередь отметок об изменении позиций: площадка не узнает о правках, "
        "сделанных до отката",
    "tenant-052-account-product-line":
        "линию товара у выгрузки — колёсный прайс станет обычным",
    "tenant-054-rollback-bridge":
        "ничего: вперёд мост не делает ничего, а его откат возвращает снятое "
        "волной 045–051. Приведённые номера производителя пересчитываются "
        "той же генерируемой колонкой из тех же исходных",
    "tenant-056-deal-item-draft":
        "черновые строки сделки становятся отложенными: набранное в корзину "
        "и не оформленное после отката выглядит обещанным покупателю",
    "tenant-057-feed-column-filters": "отбор выгрузки по колонкам и словам",
    "tenant-058-feed-download-mark":
        "отметку о том, когда площадка последний раз забирала прайс — "
        "на вопрос «уехало ли» отвечать будет нечем",
    "tenant-059-feed-file-name":
        "имя файла прайса: постоянная ссылка, прописанная у площадки, "
        "перестанет работать",
    "tenant-060-inventory-session-note": "комментарии к пересчётам",
    "tenant-061-feed-off-and-deleted":
        "отметку об удалении выгрузки: удалённые прайс-листы вернутся "
        "в список и снова начнут отдаваться площадке. А если название "
        "удалённой уже занято живой, откат упрётся в уникальность",
    "tenant-062-auditor-role":
        "роль «Ревизор» у сотрудников: они станут «Просмотром», доступ "
        "к журналу потеряется и сам обратно не вернётся",
    "tenant-062-audit-log-role":
        "роль автора в журнале изменений — записи останутся без ответа "
        "на «кем он тогда был»",
    "tenant-063-login-session":
        "журнал входов: кто, когда и с какого устройства заходил",
    "tenant-064-part-number":
        "порядковые номера позиций. Повторный накат раздаёт их заново "
        "(row_number по id), и если между откатом и накатом удалена хоть "
        "одна позиция — номера сдвинутся: «посмотри позицию 347» станет "
        "другой деталью",
    "tenant-065-member-settings":
        "память витрины за каждым сотрудником: порядок, отборы, состав "
        "колонок и набранный поиск",
    "tenant-066-company-settings":
        "срок резервирования, заданный владельцем: таблица снимается, "
        "и повторный накат ставит умолчание — три дня. Внешне всё цело, "
        "а настройка клиента молча заменена",
}


# Выпущенный catalog также неизменяем. Имена перечислены по changeset,
# чтобы новый опасный откат не получил разрешение только за имя каталога.
ПОТЕРИ.update({
    "catalog-002-schema": "общий справочник машин и видов деталей целиком; исходное наполнение возвращается повторным накатом, изменения сверх него — нет",
    "catalog-010-brand": "справочник марок; исходное наполнение возвращается повторным накатом",
    "catalog-011-model": "справочник моделей; исходное наполнение возвращается повторным накатом",
    "catalog-012-generation": "справочник поколений машин; исходное наполнение возвращается повторным накатом",
    "catalog-013-body-type": "справочник типов кузова; исходное наполнение возвращается повторным накатом",
    "catalog-014-modification": "справочник модификаций машин; исходное наполнение возвращается повторным накатом",
    "catalog-020-part-category": "разделы деталей; исходное наполнение возвращается повторным накатом",
    "catalog-021-part-kind": "виды деталей и их написания; исходное наполнение возвращается повторным накатом",
    "catalog-030-oem-number": "справочник номеров производителя; данные сверх исходного наполнения повторный накат не восстановит",
    "catalog-031-oem-cross": "сопоставления номеров производителя; данные сверх исходного наполнения повторный накат не восстановит",
    "catalog-040-marketplace-mapping": "сопоставления видов деталей с рубриками площадок; данные сверх исходного наполнения повторный накат не восстановит",
    "catalog-050-tenant-registry": "реестр арендаторов — список клиентов ячейки, их схемы, названия, статусы и версии; в db/seed его нет, повторный накат создаст пустой реестр",
    "catalog-060-shedlock": "текущие замки фоновых заданий; откат допустим только при остановленных процессах, повторный накат создаст пустые замки",
    "catalog-008-tenant-login-code": "коды входа компаний: повторный накат заменит их на c<номер компании>, сотрудники не войдут по прежнему коду",
    "catalog-020-generation-source": "ссылки поколений на источник; исходное наполнение возвращается повторным накатом",
    "catalog-021-brand-alias": "русские написания марок; исходное наполнение возвращается повторным накатом",
    "catalog-022-seed-brands": "наполнение марок; восстановление из db/seed требует повторного наката",
    "catalog-023-seed-models": "наполнение моделей; восстановление из db/seed требует повторного наката",
    "catalog-024-seed-generations": "наполнение поколений; восстановление из db/seed требует повторного наката",
    "catalog-040-seed-part-categories": "наполнение разделов деталей; восстановление из db/seed требует повторного наката",
    "catalog-041-seed-part-kinds": "наполнение видов деталей; восстановление из db/seed требует повторного наката",
    "catalog-012-part-kinds-live": "добавленные виды деталей; повторный накат возвращает исходное наполнение",
    "catalog-013-part-kinds-live2": "добавленные виды деталей; повторный накат возвращает исходное наполнение",
    "catalog-015-part-kinds-live3": "добавленные виды деталей; повторный накат возвращает исходное наполнение",
    "catalog-016-roof-molding-synonym": "ничего: откат возвращает синонимы молдинга, снятые прямым ходом",
    "catalog-018-vehicle-aliases": "сопоставления написаний марок и моделей; повторный накат вернёт исходное наполнение, добавленное сверх него — нет",
    "catalog-019-tyre-brand-aliases": "сопоставления написаний марок шин; повторный накат вернёт исходное наполнение, добавленное сверх него — нет",
    "catalog-020-uncategorized-category": "раздел Прочее; при использовании его позициями откат откажет по внешнему ключу",
    "catalog-021-session-store": "все живые сессии: вошедшие сотрудники выйдут из кабинета и должны будут войти заново; повторный накат сессии не восстановит",
    "catalog-022-mail-message": "очередь писем, состояние отправок и ссылки регистрации; повторный накат письма не восстановит",
    "catalog-023-mail-event-pending": "события, ожидающие отправки писем; повторный накат их не восстановит",
    "catalog-026-bazon-applicability": "справочник применимости Bazon; восстановление из db/seed требует повторного наката",
    "catalog-026-bazon-applicability-seed": "наполнение применимости Bazon; восстановление из db/seed требует повторного наката",
})


# ───────────────────────────── разбор changelog'а ─────────────────────────────

class Changeset:
    def __init__(self, number, path, cid, rollback, mark):
        self.number = number        # порядковый: он же версия схемы
        self.path = path
        self.id = cid
        self.rollback = rollback    # строки --rollback, без приставки
        self.mark = mark            # текст --rollback-теряет, если стоит

    @property
    def risky(self):
        return [l for l in self.rollback if РИСК.search(l)]

    def price(self, registry=None):
        registry = ПОТЕРИ if registry is None else registry
        if self.mark and self.mark.strip():
            return self.mark.strip()
        text = registry.get(self.id)
        return text.strip() if text and text.strip() else None


def includes(manifest):
    tree = ET.parse(os.path.join(CHANGELOG, manifest))
    return [el.get("file") for el in tree.getroot().iter()
            if el.tag.endswith("}include") or el.tag == "include"]


def read(root=CHANGELOG, manifest=MANIFEST):
    """Все changeset'ы набора по порядку наката.

    Порядок — это порядок манифеста, а не имён файлов: `009-views.sql` включён
    последним намеренно. Номер changeset'а в этом порядке и есть версия схемы:
    отметка в реестре арендаторов — «число косая идентификатор»
    (`TenantSchemaMigrator.expectedVersion`), и число там ровно это.
    """
    out = []
    for path in includes(manifest) if root == CHANGELOG else includes_in(root, manifest):
        full = os.path.join(root, path)
        text = open(full, encoding="utf-8").read()
        parts = re.split(r'^(--changeset\s+\S+)', text, flags=re.M)
        for i in range(1, len(parts), 2):
            cid = parts[i].split(":", 1)[1].strip() if ":" in parts[i] else parts[i]
            body = parts[i + 1]
            rollback, mark = [], None
            for line in body.splitlines():
                bare = line.strip()
                if bare.startswith(МЕТКА):
                    mark = bare[len(МЕТКА):].strip()
                elif bare.startswith("--rollback "):
                    rollback.append(bare[len("--rollback"):].strip())
            out.append(Changeset(len(out) + 1, path, cid, rollback, mark))
    return out


def includes_in(root, manifest):
    tree = ET.parse(os.path.join(root, manifest))
    return [el.get("file") for el in tree.getroot().iter()
            if el.tag.endswith("}include") or el.tag == "include"]


def released(paths):
    """Пути, которые уже есть в origin/main, — их пометке внутри взяться неоткуда.

    Без ссылки на origin/main сторож не падает, а считает выпущенным всё:
    требовать пометку внутри выпущенного он права не имеет, а сеть есть
    не всегда.
    """
    code = subprocess.run(["git", "-C", ROOT, "rev-parse", "--verify", "-q",
                           "origin/main"], capture_output=True, text=True).returncode
    if code != 0:
        return set(paths), False
    mb = subprocess.run(["git", "-C", ROOT, "merge-base", "HEAD", "origin/main"],
                        capture_output=True, text=True).stdout.strip()
    out = set()
    for path in paths:
        rel = f"db/changelog/{path}"
        r = subprocess.run(["git", "-C", ROOT, "cat-file", "-e", f"{mb}:{rel}"],
                           capture_output=True)
        if r.returncode == 0:
            out.add(path)
    return out, True


# ──────────────────────────────── сторож ────────────────────────────────

def check(sets, old_paths, registry=None):
    """Что не так с пометками. Пустой список — всё названо."""
    registry = ПОТЕРИ if registry is None else registry
    problems = []
    for cs in sets:
        if not cs.risky:
            if cs.mark is not None:
                problems.append(
                    f"{cs.path}::{cs.id}: пометка «{МЕТКА}» стоит там, где "
                    f"откат ничего не теряет. Либо она лишняя, либо потеря "
                    f"есть, и тогда её надо назвать в самом откате")
            continue
        if cs.mark is not None and not cs.mark.strip():
            problems.append(
                f"{cs.path}::{cs.id}: пометка «{МЕТКА}» пуста. "
                f"Ненаписанная причина — это отказ: пустая пометка станет "
                f"способом отключить проверку, а не разбором")
            continue
        if cs.price(registry):
            if cs.path not in old_paths and cs.mark is None:
                problems.append(
                    f"{cs.path}::{cs.id}: цена отката названа в db/rollback-cost.py, "
                    f"а changeset новый — пометка обязана стоять рядом "
                    f"с `--rollback`, там её и ищет тот, кто её читает")
            continue
        op = РИСК.search(cs.risky[0]).group(1).upper()
        problems.append(
            f"{cs.path}::{cs.id}: откат делает {op}, а чем это обойдётся "
            f"человеку — не сказано. Допишите рядом с `--rollback` строку\n"
            f"      {МЕТКА} что именно теряется и что будет при повторном накате\n"
            f"      Проверка не умеет определять потерю сама — это знает "
            f"только автор changeset'а.")
    return problems


# ─────────────────────────── печать цены отката ───────────────────────────

def parse_version(value, sets):
    """«138», «138/tenant-066-company-settings» или идентификатор changeset'а."""
    value = str(value).strip()
    head = value.split("/")[0]
    if head.isdigit():
        return int(head)
    for cs in sets:
        if cs.id == value:
            return cs.number
    raise SystemExit(f"не разобрал версию «{value}»: нужно число, "
                     f"«число/идентификатор» или идентификатор changeset'а")


def plural(n):
    """«1 changeset», «2 changeset\u0027а», «5 changeset\u0027ов» — счётчик на экране
    человека склоняется, иначе его читают как машинный вывод."""
    tail = "ов"
    if n % 10 == 1 and n % 100 != 11:
        tail = ""
    elif n % 10 in (2, 3, 4) and n % 100 not in (12, 13, 14):
        tail = "а"
    return f"{n} changeset{chr(39)}{tail}" if tail else f"{n} changeset"


def cost(sets, frm, to, out=print, floor=None):
    """Печатает, что снимет откат с версии frm до версии to.

    Ниже объявленной границы отката цена не печатается вовсе, и это не
    строгость ради строгости (задача 0102): напечатанная цена читается как
    «вот чем обойдётся, решайте», то есть как разрешение. Ниже границы решать
    нечего — такой откат не делается, потому что схему он не возвращает.
    """
    if not 0 <= to <= frm <= len(sets):
        raise SystemExit(f"версии вне набора: нужно 0 <= до <= с <= {len(sets)}")
    if floor and to < floor[0]:
        out(rollback_floor.refusal(to, floor[0], floor[1]))
        return None
    steps = [cs for cs in sets if to < cs.number <= frm]
    steps.reverse()                       # откат идёт от новых к старым
    if not steps:
        out(f"Откат с версии {frm} до {to} не снимает ни одного changeset'а.")
        return []
    losing = [cs for cs in steps if cs.risky]
    out(f"Откат с версии {frm} до версии {to}: {plural(len(steps))}, "
        + (f"из них с рискованными операциями {len(losing)}."
           if losing else "рискованных операций в откатах нет."))
    out("")
    unnamed = []
    for cs in steps:
        if not cs.risky:
            continue
        price = cs.price()
        name = f"{cs.path}::{cs.id}"
        if price:
            out(f"  • {name}")
            out(f"      теряется: {price}")
        else:
            unnamed.append(name)
            out(f"  • {name}")
            out(f"      теряется: ЦЕНА НЕ НАЗВАНА — смотрите `--rollback` "
                f"самого changeset'а")
    out("")
    if unnamed:
        out("Цена не названа полностью — решение об откате принимать рано.")
    else:
        out("Решение об откате остаётся за человеком; цена всех шагов названа.")
    out("На ПРОМ откат вниз делается ВОЗВРАТОМ ПАРНОГО СЛЕПКА, а не миграцией "
        "(docs/deployment.md).")
    return unnamed


# ────────────────────────────── самопроверка ──────────────────────────────

def selftest():
    """Проверка самого сторожа: краснеет ли он на дефекте.

    Проверка, которая не краснеет, хуже отсутствующей, и установить это можно
    только попыткой. Здесь она идёт на выдуманном наборе changeset'ов, без базы
    и без Docker: правила все до одного про текст.
    """
    failures = []

    def cs(number, cid, rollback, mark=None, path="tenant/900-x.sql"):
        return Changeset(number, path, cid, rollback, mark)

    old = {"tenant/900-x.sql"}

    # 1. DROP COLUMN без пометки — отказ. Это ровно тот случай, ради которого
    #    проверка написана: откат структурно верен, а данные пропали.
    problems = check([cs(1, "no-mark",
                         ["ALTER TABLE x DROP COLUMN number;"])], old, registry={})
    if not problems:
        failures.append("DROP COLUMN без пометки принят — а это ровно тот "
                        "случай, ради которого проверка написана")
    elif "DROP COLUMN" not in problems[0]:
        failures.append("отказ не называет операцию, из-за которой он вышел")

    # 2. Пометка с причиной — молчит.
    problems = check([cs(1, "marked", ["ALTER TABLE x DROP COLUMN number;"],
                         "порядковые номера: раздаются заново")], old, registry={})
    if problems:
        failures.append("пометка с причиной не принята: " + "; ".join(problems))

    # 3. Пустая пометка — отказ. Иначе она станет способом отключить проверку.
    for empty in ("", "   "):
        problems = check([cs(1, "empty", ["ALTER TABLE x DROP COLUMN number;"],
                             empty)], old, registry={})
        if not problems:
            failures.append(f"пустая пометка («{empty}») принята")

    # 4. Выпущенному changeset'у пометка внутри взяться неоткуда — цену
    #    называет список. Новому так нельзя: пометка обязана стоять рядом
    #    с откатом, там её и читают.
    problems = check([cs(1, "old-one", ["DROP TABLE x;"])], old,
                     registry={"old-one": "весь склад"})
    if problems:
        failures.append("выпущенный changeset с ценой в списке объявлен "
                        "нарушением: " + "; ".join(problems))
    problems = check([cs(1, "new-one", ["DROP TABLE x;"], path="tenant/901-y.sql")],
                     old, registry={"new-one": "весь склад"})
    if not problems:
        failures.append("новый changeset увёл цену в список вместо пометки "
                        "рядом с откатом — и проверка это приняла")

    # 5. Пустая строка в списке — не цена.
    problems = check([cs(1, "old-empty", ["DROP TABLE x;"])], old,
                     registry={"old-empty": "   "})
    if not problems:
        failures.append("пустая строка в списке принята за названную цену")

    # 6. Безобидный откат пометки не требует — и не терпит: сторож, требующий
    #    её везде, приучает писать пометку не думая.
    problems = check([cs(1, "safe", ["DROP INDEX x_ix;"])], old, registry={})
    if problems:
        failures.append("откат без потери объявлен нарушением: "
                        + "; ".join(problems))
    problems = check([cs(1, "extra", ["DROP INDEX x_ix;"], "что-то")], old,
                     registry={})
    if not problems:
        failures.append("пометка на откате, который ничего не теряет, принята")

    # 7. Печать цены называет то, что теряется, и не называет чужого.
    sets = [cs(1, "a", ["DROP TABLE a;"]), cs(2, "b", ["DROP TABLE b;"]),
            cs(3, "c", ["DROP INDEX c_ix;"])]
    for s, text in ((sets[0], "склад"), (sets[1], "кассу")):
        s.mark = text
    lines = []
    cost(sets, 3, 1, out=lines.append)
    text = "\n".join(lines)
    if "кассу" not in text:
        failures.append("цена отката не названа: changeset в промежутке есть, "
                        "а чем он обойдётся — не сказано")
    if "склад" in text:
        failures.append("напечатана цена changeset'а, которого откат "
                        "не касается: человек примет решение по чужой цене")

    # 8. Снятая пометка — цена пропадает из печати. Это и есть доказательство
    #    откатом, встроенное в самопроверку.
    sets[1].mark = None
    lines = []
    unnamed = cost(sets, 3, 1, out=lines.append)
    if "кассу" in "\n".join(lines):
        failures.append("пометку сняли, а цена всё ещё печатается — значит "
                        "печатается не она")
    if not unnamed:
        failures.append("пометку сняли, и печать промолчала о том, что цена "
                        "не названа: молчание читается как «терять нечего»")

    # 9. Ниже границы отката цена не печатается вовсе (задача 0102).
    #    Напечатанная цена читается как «решайте», а решать там нечего:
    #    такой откат схему не возвращает. Проверяется обоими краями — иначе
    #    «отказ всегда» прошёл бы самопроверку и отменил инструмент целиком.
    sets[0].mark, sets[1].mark = "склад", "кассу"
    lines = []
    answer = cost(sets, 3, 1, out=lines.append, floor=(2, "b"))
    text = "\n".join(lines)
    if answer is not None:
        failures.append("откат ниже границы напечатал цену вместо отказа — "
                        "то есть граница ни на что не влияет")
    if "кассу" in text:
        failures.append("отказ всё-таки напечатал цену: человек прочтёт её "
                        "как разрешение откатиться")
    if "2" not in text:
        failures.append("отказ не называет границу — тогда непонятно, "
                        "до какой версии откатиться можно")
    lines = []
    if cost(sets, 3, 1, out=lines.append, floor=(1, "a")) is None:
        failures.append("откат ДО границы объявлен невозможным: граница "
                        "запрещает ровно то, ради чего она и поставлена")
    if "кассу" not in "\n".join(lines):
        failures.append("откат до самой границы прошёл, а цену не назвал — "
                        "значит отказ съел и разрешённый случай")

    # 10. Файл грузят не только скриптом: `tools/deploy-plan.py` берёт его
    #     через importlib из КОРНЯ репозитория, и тогда `db/` в sys.path
    #     не попадает — сосед `rollback_floor` обычным import не находится.
    #     Проверяется подпроцессом из корня, а не здесь: у запущенного
    #     самопроверкой модуля свой каталог в пути уже лежит, и в своей
    #     памяти этот шов не воспроизводится вовсе.
    loader = ("import importlib.util;"
              "spec=importlib.util.spec_from_file_location('rc', %r);"
              "m=importlib.util.module_from_spec(spec);"
              "spec.loader.exec_module(m);"
              "m.rollback_floor.declared()" % os.path.abspath(__file__))
    done = subprocess.run([sys.executable, "-c", loader], cwd=ROOT,
                          capture_output=True, text=True)
    if done.returncode != 0:
        tail = (done.stderr.strip().splitlines() or ["без сообщения"])[-1]
        failures.append("файл не грузится модулем из корня репозитория, "
                        "а план выкладки берёт его именно так: " + tail)

    # Общий набор читается настоящим манифестом: выдуманный tenant-набор
    # не замечал, что catalog вообще не попадал под правило (0104).
    catalog = read(manifest="db.changelog-catalog.xml")
    problems = check(catalog, {s.path for s in catalog})
    if problems:
        failures.append("цена общей схемы не объявлена: " + "; ".join(problems))

    for cid in ("catalog-021-session-store", "catalog-050-tenant-registry",
                "catalog-008-tenant-login-code"):
        item = next(cs for cs in catalog if cs.id == cid)
        without = dict(ПОТЕРИ)
        without.pop(cid, None)
        problems = check([item], {item.path}, registry=without)
        if not problems or cid not in " ".join(problems):
            failures.append(f"снятая цена {cid} не краснит сторожа")
        lines = []
        cost(catalog, item.number, item.number - 1, out=lines.append)
        if not item.price() or item.price() not in "\n".join(lines):
            failures.append(f"цена {cid} не доходит до печати")
    problems = check([cs(1, "catalog-new", ["DROP TABLE public.x;"],
                         path="catalog/999-new.sql")], set(), registry={})
    if not problems:
        failures.append("новый откат catalog без пометки принят")
    # Проверяется точка вызова: read(catalog) внутри самопроверки не
    # доказывает, что обычный запуск сторожа тоже проверяет этот набор.
    done = subprocess.run([sys.executable, os.path.abspath(__file__)],
                          cwd=ROOT, capture_output=True, text=True)
    if done.returncode != 0 or "catalog:" not in done.stdout:
        failures.append("обычный запуск не проверяет общую схему: " + done.stdout[-600:])

    return failures


# ───────────────────────────────── main ─────────────────────────────────

def main():
    ap = argparse.ArgumentParser(add_help=True)
    ap.add_argument("--group", choices=MANIFESTS,
                    help="набор для печати цены; без флагов сторож проверяет оба")
    ap.add_argument("--from", dest="frm", help="версия, с которой откатывают")
    ap.add_argument("--to", help="версия, до которой откатывают")
    ap.add_argument("--count", type=int, help="на сколько changeset'ов вниз")
    ap.add_argument("--selftest", action="store_true")
    args = ap.parse_args()

    if args.selftest:
        broken = selftest()
        if broken:
            print("Самопроверка не прошла:\n")
            for b in broken:
                print("  •", b)
            print("\nСторож, который не краснеет на дефекте, хуже "
                  "отсутствующего.")
            return 1
        print("Самопроверка пройдена: DROP COLUMN без пометки отбит, пометка "
              "с причиной принята,\nпустая — нет, у нового changeset'а цена "
              "обязана стоять рядом с откатом,\nснятая пометка пропадает "
              "из печати цены, а откат ниже границы отбит\nотказом — при том "
              "что откат до самой границы по-прежнему считается.\nСам файл "
              "при этом грузится модулем из корня репозитория: план выкладки "
              "берёт его\nименно так, и свои зависимости он тянет сам.")
        return 0

    sets = read(manifest=MANIFESTS[args.group or "tenant"])

    # Граница отката разбирается здесь же, а не только в verify-rollback:
    # эта задача CI идёт без Docker и за секунды, и разъехавшееся объявление
    # обязано краснеть в ней, а не через две минуты наката.
    try:
        floor = rollback_floor.resolve() if args.group != "catalog" else None
        # Своя нумерация против нумерации границы: два разбора одного
        # манифеста, разойдясь, дали бы границу не на том changeset'е.
        if floor and parse_version(floor[1], sets) != floor[0]:
            raise rollback_floor.FloorMismatch(
                f"граница {floor[0]}/{floor[1]}: этот сторож считает "
                f"«{floor[1]}» {parse_version(floor[1], sets)}-м changeset'ом")
    except rollback_floor.FloorMismatch as e:
        print(f"Объявление границы отката не сходится: {e}")
        print("Граница живёт в db/changelog/rollback-floor.properties, "
              "довод — в db/CLAUDE.md.")
        return 1

    if args.count is not None or args.to is not None or args.frm is not None:
        if args.count is not None and (args.count < 0 or args.to is not None):
            ap.error("--count должен быть неотрицательным и не совмещается с --to")
        if args.count is None and args.to is None:
            ap.error("для печати цены нужен --to либо --count")
        frm = parse_version(args.frm, sets) if args.frm else len(sets)
        to = (frm - args.count) if args.count is not None else parse_version(args.to, sets)
        # None означает отказ: ниже границы у отката нет цены, а есть ответ
        # «так не делается». Код возврата ненулевой — шаг выкладки читает его.
        if args.group == "catalog":
            print("Общая схема ячейки (catalog и public).")
            guard = next((cs for cs in sets if cs.id == "catalog-027-protect-tenant-registry"), None)
            if guard and frm < guard.number:
                print("ВНИМАНИЕ: версия «с» ниже защиты 027 — этот откат "
                      "может потерять реестр и коды входа.")
            if guard and to < guard.number <= frm:
                print("ВНИМАНИЕ: при непустом реестре арендаторов откат остановится "
                      "на защите 027 до снятия реестра и кодов входа. Ниже перечислена цена "
                      "для пустой ячейки при остановленных процессах; старые версии без 027 этой защиты не имеют.")
        answer = cost(sets, frm, to, floor=floor)
        return 1 if answer is None or answer else 0

    groups = [args.group] if args.group else list(MANIFESTS)
    compared = True
    for group in groups:
        sets = read(manifest=MANIFESTS[group])
        old, complete = released({cs.path for cs in sets})
        compared = compared and complete
        problems = check(sets, old)
        if problems:
            print(f"Цена отката {group} названа не везде:\n")
            for p in problems:
                print("  •", p)
            print("Правило — в db/CLAUDE.md: откат, который теряет данные, "
                  "обязан это объявлять.")
            return 1
        risky = [cs for cs in sets if cs.risky]
        inline = [cs for cs in risky if cs.mark]
        print(f"{group}: цена отката названа у всех {len(risky)} "
              f"changeset'ов из {len(sets)} с рискованным откатом "
              f"({len(inline)} пометкой внутри, "
              f"{len(risky) - len(inline)} — списком выпущенных).")
    if floor:
        print(f"Нижняя граница отката арендатора: {floor[0]}/{floor[1]}.")
    if not compared:
        print("origin/main недоступен — новые changeset'ы от выпущенных "
              "не отличались, требование «пометка рядом с откатом» не проверено.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
