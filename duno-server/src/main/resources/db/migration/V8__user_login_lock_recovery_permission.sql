INSERT INTO duno_permission (permission_code, permission_name, resource_code, action_code, description)
VALUES ('identity.user.unlock', '解除登录临时锁定', 'identity.user', 'unlock', '解除账号登录失败触发的临时锁定')
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO duno_role_permission (role_id, permission_id)
SELECT r.id, p.id
  FROM duno_role r
  JOIN duno_permission p ON p.permission_code = 'identity.user.unlock'
 WHERE r.role_code = 'sys_admin'
ON CONFLICT (role_id, permission_id) DO NOTHING;
