CREATE TABLE desktop_notification_config (
    id VARCHAR(32) PRIMARY KEY,
    revision INTEGER NOT NULL,
    config_json LONGTEXT NOT NULL,
    saved_at VARCHAR(40) NOT NULL
);
INSERT INTO desktop_notification_config VALUES ('default',0,
'{"enabled":true,"desktopEnabled":true,"soundEnabled":true,"speechEnabled":true,"sound":"dingdong","volume":60,"speechText":"叮咚，您有一条新的顾客预约消息，请尽快查看！","events":["appointment.created"]}','');

INSERT INTO permission(code,name,module)
SELECT 'desktop-notifications:write','配置 PC 消息提醒（仅超管）','PC 消息提醒'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code='desktop-notifications:write');
INSERT INTO role_permission(role_id,permission_code)
SELECT id,'desktop-notifications:write' FROM app_role
WHERE id='hq' AND builtin=TRUE AND data_scope='GLOBAL'
AND NOT EXISTS (SELECT 1 FROM role_permission WHERE role_id='hq' AND permission_code='desktop-notifications:write');
