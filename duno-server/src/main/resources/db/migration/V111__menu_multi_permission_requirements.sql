-- Allow a menu entry to require one or more permissions.
-- ANY is the default for intuitive navigation; ALL is available for stricter gates.
ALTER TABLE duno_menu_item
    ADD COLUMN permission_match_mode VARCHAR(8) NOT NULL DEFAULT 'ANY',
    ADD CONSTRAINT ck_duno_menu_permission_match_mode
        CHECK (permission_match_mode IN ('ANY', 'ALL'));

CREATE TABLE duno_menu_permission_requirement (
    menu_id BIGINT NOT NULL REFERENCES duno_menu_item(id) ON DELETE CASCADE,
    permission_code VARCHAR(128) NOT NULL REFERENCES duno_permission(permission_code) ON DELETE RESTRICT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (menu_id, permission_code)
);

CREATE INDEX ix_duno_menu_permission_requirement_code
    ON duno_menu_permission_requirement(permission_code, menu_id);

-- Preserve every existing single-permission menu as a one-element ANY rule.
INSERT INTO duno_menu_permission_requirement(menu_id, permission_code)
SELECT id, required_permission_code
  FROM duno_menu_item
 WHERE required_permission_code IS NOT NULL
ON CONFLICT DO NOTHING;

-- Keep the legacy column as a compatibility projection of the first requirement.
COMMENT ON COLUMN duno_menu_item.required_permission_code IS
    'Legacy single-permission projection; authoritative requirements are in duno_menu_permission_requirement.';
