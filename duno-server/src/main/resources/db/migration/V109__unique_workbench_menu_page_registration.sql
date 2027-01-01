-- The current workbench renderer has one registered component per page key.
-- Prevent two menu entries from claiming the same page until a multi-instance
-- page registry is introduced.
CREATE UNIQUE INDEX uq_duno_menu_page_key ON duno_menu_item(page_key);
