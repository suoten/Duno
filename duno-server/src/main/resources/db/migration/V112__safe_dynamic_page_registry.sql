-- Safe database-backed page registry. Only bundled, explicitly allowlisted
-- component keys can be registered; route paths are internal application paths.
CREATE TABLE duno_page_registry (
    page_key VARCHAR(64) PRIMARY KEY,
    route_path VARCHAR(160) NOT NULL UNIQUE,
    component_key VARCHAR(32) NOT NULL,
    page_label VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    row_version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_duno_page_registry_key CHECK (page_key ~ '^[a-z][a-z0-9_-]{1,63}$'),
    CONSTRAINT ck_duno_page_registry_route CHECK (
        route_path ~ '^/app/[a-z][a-z0-9/_-]{1,140}$'
        AND route_path !~ '//'
        AND route_path !~ '/(\.\.?)(/|$)'
    ),
    CONSTRAINT ck_duno_page_registry_component CHECK (
        component_key IN ('overview', 'identity', 'security', 'developer', 'backups', 'audit')
    ),
    CONSTRAINT ck_duno_page_registry_label CHECK (length(trim(page_label)) > 0),
    CONSTRAINT ck_duno_page_registry_status CHECK (status IN ('ACTIVE', 'DISABLED')),
    CONSTRAINT ck_duno_page_registry_version CHECK (row_version >= 0)
);

INSERT INTO duno_page_registry(page_key, route_path, component_key, page_label)
VALUES
    ('overview', '/app/overview', 'overview', '总览'),
    ('identity', '/app/identity', 'identity', '身份与组织'),
    ('security', '/app/security', 'security', '安全策略'),
    ('developer', '/app/developer', 'developer', '开发工具'),
    ('backups', '/app/backups', 'backups', '备份与恢复'),
    ('audit', '/app/audit', 'audit', '审计中心');

-- Replace the hard-coded six-value menu constraint with a registry FK.
ALTER TABLE duno_menu_item DROP CONSTRAINT ck_duno_menu_page_key;
DROP INDEX uq_duno_menu_page_key;
ALTER TABLE duno_menu_item
    ADD CONSTRAINT fk_duno_menu_page_registry
    FOREIGN KEY (page_key) REFERENCES duno_page_registry(page_key) ON DELETE RESTRICT;
CREATE INDEX ix_duno_menu_page_key ON duno_menu_item(page_key);
