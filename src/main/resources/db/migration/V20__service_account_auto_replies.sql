CREATE TABLE wechat_service_reply_config (
    id VARCHAR(32) PRIMARY KEY,
    revision INTEGER NOT NULL,
    config_json LONGTEXT NOT NULL,
    saved_at VARCHAR(40) NOT NULL
);
-- Retain the existing welcome behavior; do not enable unsolicited fallback rules.
INSERT INTO wechat_service_reply_config VALUES ('default',0,'{"enabled":true,"welcome":{"enabled":true,"content":"欢迎关注裕和堂 YU Health。发送“余额”可查询会员余额；首次查询请先在预约小程序的个人资料中完成手机号授权和服务号绑定。"},"fallback":{"enabled":false,"content":""},"rules":[]}','');

CREATE TABLE wechat_service_reply_event (
    receipt_key VARCHAR(64) PRIMARY KEY,
    trigger_type VARCHAR(32) NOT NULL,
    rule_name VARCHAR(80) NOT NULL,
    replied BOOLEAN NOT NULL,
    created_at VARCHAR(40) NOT NULL
);
CREATE INDEX ix_service_reply_event_time ON wechat_service_reply_event(created_at);

INSERT INTO permission(code,name,module) VALUES
('service-replies:read','查看服务号自动回复（总部）','服务号自动回复'),
('service-replies:write','维护服务号自动回复（总部）','服务号自动回复');
-- Grant only the existing built-in HQ role, preserving revoked menu access.
INSERT INTO role_permission(role_id,permission_code)
SELECT id,'service-replies:read' FROM app_role r WHERE id='hq' AND builtin=TRUE AND data_scope='GLOBAL'
AND EXISTS (SELECT 1 FROM role_permission p WHERE p.role_id=r.id AND p.permission_code='wechat-menu:read');
INSERT INTO role_permission(role_id,permission_code)
SELECT id,'service-replies:write' FROM app_role r WHERE id='hq' AND builtin=TRUE AND data_scope='GLOBAL'
AND EXISTS (SELECT 1 FROM role_permission p WHERE p.role_id=r.id AND p.permission_code='service-replies:read')
AND EXISTS (SELECT 1 FROM role_permission p WHERE p.role_id=r.id AND p.permission_code='wechat-menu:write');
