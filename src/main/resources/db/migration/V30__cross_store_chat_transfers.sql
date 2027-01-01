ALTER TABLE chat_conversation ADD COLUMN entry_store_id VARCHAR(64);
ALTER TABLE chat_conversation ADD COLUMN routing_version INTEGER NOT NULL DEFAULT 0;

-- A consultation keeps its entry aliases when the receiving store changes.
-- No FK: expired aliases can be ignored/overwritten without affecting chat history.
CREATE TABLE chat_entry_binding (
    openid VARCHAR(160) NOT NULL,
    channel VARCHAR(16) NOT NULL,
    entry_store_id VARCHAR(64) NOT NULL,
    conversation_id VARCHAR(64) NOT NULL,
    PRIMARY KEY(openid,channel,entry_store_id)
);
CREATE INDEX ix_chat_entry_conversation ON chat_entry_binding(conversation_id);

-- Account grants belong to the assigned store, not to every user with the same role.
CREATE TABLE chat_transfer_grant (
    user_id VARCHAR(64) PRIMARY KEY,
    store_id VARCHAR(64) NOT NULL,
    granted_by VARCHAR(64) NOT NULL,
    updated_at VARCHAR(40) NOT NULL
);
CREATE TABLE chat_transfer (
    id VARCHAR(64) PRIMARY KEY,
    request_id VARCHAR(80) NOT NULL,
    conversation_id VARCHAR(64) NOT NULL,
    from_store_id VARCHAR(64) NOT NULL,
    from_store_name VARCHAR(100) NOT NULL,
    to_store_id VARCHAR(64) NOT NULL,
    to_store_name VARCHAR(100) NOT NULL,
    actor_id VARCHAR(64) NOT NULL,
    actor_name VARCHAR(80) NOT NULL,
    customer_name VARCHAR(80) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    routing_version INTEGER NOT NULL,
    created_at VARCHAR(40) NOT NULL,
    UNIQUE(actor_id,request_id)
);
CREATE INDEX ix_chat_transfer_source ON chat_transfer(from_store_id,created_at);
CREATE INDEX ix_chat_transfer_target ON chat_transfer(to_store_id,created_at);
CREATE INDEX ix_chat_transfer_conversation ON chat_transfer(conversation_id,created_at);

INSERT INTO permission(code,name,module)
SELECT 'chat:transfer','跨店转接客户会话','客服分配'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code='chat:transfer');
INSERT INTO role_permission(role_id,permission_code)
SELECT r.id,'chat:transfer' FROM app_role r
WHERE r.id='hq' AND r.builtin=TRUE AND r.data_scope='GLOBAL'
  AND NOT EXISTS (SELECT 1 FROM role_permission rp WHERE rp.role_id=r.id AND rp.permission_code='chat:transfer');
