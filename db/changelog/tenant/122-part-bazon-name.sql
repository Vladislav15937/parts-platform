--liquibase formatted sql

--changeset partsflow:tenant-122-part-bazon-name
--comment В справочнике написания сводятся к общему имени, поэтому значение «Запчасть» из Bazon храним у самой позиции.
ALTER TABLE ${tenant.schema}.part ADD COLUMN bazon_part_name text;

--rollback-теряет исходное написание «Запчасть» у перенесённых из Bazon позиций, включая регистр букв
--rollback ALTER TABLE ${tenant.schema}.part DROP COLUMN bazon_part_name;
