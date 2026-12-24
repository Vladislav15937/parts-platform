# Структура проекта

Точные исходные фрагменты: даты, отмены и поздние поправки сохраняют смысл.

<!-- CLAUDE.md:735-757 -->

## Структура

```
src/main/java/ru/partsflow/
├── PartsPlatformApplication.java
├── platform/
│   ├── tenant/     — контекст арендатора, маршрутизация соединений
│   ├── outbox/     — DomainEventPublisher, EventTransport, релей
│   └── config/
├── catalog/        — справочники (общая схема catalog)
├── intake/         — доноры, приёмка
├── inventory/      — запчасти, склад, движения
├── sales/          — сделки, оплаты, возвраты
├── reports/        — отчёты владельца: продажи по менеджерам, окупаемость машин
├── publishing/     — выгрузки: Авито (pull-фид), Дром (pull-фид + API-дельты)
└── shared/
db/                 — миграции Liquibase (см. db/README.md)
docs/               — архитектура, доменная модель
frontend/           — PWA приёмки: React + TS + Vite (см. frontend/README.md)
```

---


<!-- Конец исходных фрагментов. -->
