--liquibase formatted sql

--changeset partsflow:tenant-119-service-admin-checks
--comment Участник администратора сервиса не даёт постоянного входа в обход отзыва доступа (0266).

--сужение tenant_member_admin_link_ck: с релиза 3e478ef2609e277941fc0779c0a068d9bc3fde94 AdminVisits пишет ADMIN вместе с service_admin_id, сотрудники ссылки не получают
ALTER TABLE ${tenant.schema}.tenant_member
    ADD CONSTRAINT tenant_member_admin_link_ck
    CHECK ((role = 'ADMIN') = (service_admin_id IS NOT NULL));

--сужение tenant_member_admin_credentials_ck: с релиза 3e478ef2609e277941fc0779c0a068d9bc3fde94 AdminVisits оставляет login и password_hash пустыми, MemberService не меняет пароль ADMIN
ALTER TABLE ${tenant.schema}.tenant_member
    ADD CONSTRAINT tenant_member_admin_credentials_ck
    CHECK (role <> 'ADMIN' OR (login IS NULL AND password_hash IS NULL));

--rollback ALTER TABLE ${tenant.schema}.tenant_member DROP CONSTRAINT tenant_member_admin_credentials_ck;
--rollback ALTER TABLE ${tenant.schema}.tenant_member DROP CONSTRAINT tenant_member_admin_link_ck;
