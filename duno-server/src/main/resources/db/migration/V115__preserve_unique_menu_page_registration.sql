-- Each registered route has at most one menu entry. Multiple page registrations
-- may still reuse the same bundled component through distinct page keys.
CREATE UNIQUE INDEX uq_duno_menu_page_key ON duno_menu_item(page_key);
