INSERT INTO permission(code,name,module)
SELECT 'chat:routing-config','配置总部默认接待门店','客服分配'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code='chat:routing-config');

INSERT INTO role_permission(role_id,permission_code)
SELECT r.id,'chat:routing-config'
FROM app_role r
WHERE r.id='hq' AND r.builtin=TRUE AND r.data_scope='GLOBAL'
  AND NOT EXISTS (
      SELECT 1 FROM role_permission rp
      WHERE rp.role_id=r.id AND rp.permission_code='chat:routing-config'
  );

INSERT INTO app_setting(setting_key,setting_value)
SELECT 'customerChatDefaultStoreId','changde'
WHERE NOT EXISTS (SELECT 1 FROM app_setting WHERE setting_key='customerChatDefaultStoreId');
