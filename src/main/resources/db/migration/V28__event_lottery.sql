-- Event check-in and prize draw. Names, avatars and rules are entered by headquarters
-- at runtime; this migration contains no participant data.
CREATE TABLE lottery_event (
    id VARCHAR(64) PRIMARY KEY,
    scene VARCHAR(32) NOT NULL UNIQUE,
    title VARCHAR(80) NOT NULL,
    enabled BOOLEAN NOT NULL,
    revision INTEGER NOT NULL,
    sign_seq INTEGER NOT NULL,
    config_json LONGTEXT NOT NULL,
    rules_json LONGTEXT NOT NULL,
    created_at VARCHAR(40) NOT NULL,
    updated_at VARCHAR(40) NOT NULL
);

CREATE TABLE lottery_participant (
    id VARCHAR(64) PRIMARY KEY,
    event_id VARCHAR(64) NOT NULL,
    dept VARCHAR(80) NOT NULL,
    name VARCHAR(80) NOT NULL,
    alias VARCHAR(80) NOT NULL,
    label VARCHAR(40) NOT NULL,
    nick VARCHAR(80) NOT NULL,
    tags VARCHAR(300) NOT NULL,
    hire_date VARCHAR(10) NOT NULL,
    drawable BOOLEAN NOT NULL,
    enabled BOOLEAN NOT NULL,
    weight INTEGER NOT NULL,
    customer_id VARCHAR(64),
    signed_at VARCHAR(40),
    sign_seq INTEGER NOT NULL,
    sign_method VARCHAR(20) NOT NULL,
    UNIQUE(event_id,dept,name),
    -- NULL until check-in, so one WeChat identity can check in one person per event.
    UNIQUE(event_id,customer_id),
    FOREIGN KEY(event_id) REFERENCES lottery_event(id)
);
CREATE INDEX ix_lottery_participant_sign ON lottery_participant(event_id,sign_seq);

CREATE TABLE lottery_avatar (
    participant_id VARCHAR(64) PRIMARY KEY,
    mime VARCHAR(40) NOT NULL,
    content_base64 LONGTEXT NOT NULL,
    FOREIGN KEY(participant_id) REFERENCES lottery_participant(id)
);

CREATE TABLE lottery_prize (
    id VARCHAR(64) PRIMARY KEY,
    event_id VARCHAR(64) NOT NULL,
    code VARCHAR(40) NOT NULL,
    name VARCHAR(80) NOT NULL,
    round_name VARCHAR(80) NOT NULL,
    image VARCHAR(300) NOT NULL,
    total INTEGER NOT NULL,
    batch INTEGER NOT NULL,
    sort_order INTEGER NOT NULL,
    enabled BOOLEAN NOT NULL,
    rule_json LONGTEXT NOT NULL,
    UNIQUE(event_id,code),
    FOREIGN KEY(event_id) REFERENCES lottery_event(id)
);

CREATE TABLE lottery_draw (
    id VARCHAR(64) PRIMARY KEY,
    event_id VARCHAR(64) NOT NULL,
    prize_id VARCHAR(64) NOT NULL,
    request_id VARCHAR(80) NOT NULL,
    operator_name VARCHAR(100) NOT NULL,
    created_at VARCHAR(40) NOT NULL,
    UNIQUE(event_id,request_id),
    FOREIGN KEY(event_id) REFERENCES lottery_event(id),
    FOREIGN KEY(prize_id) REFERENCES lottery_prize(id)
);

CREATE TABLE lottery_win (
    id VARCHAR(64) PRIMARY KEY,
    event_id VARCHAR(64) NOT NULL,
    prize_id VARCHAR(64) NOT NULL,
    participant_id VARCHAR(64) NOT NULL,
    draw_id VARCHAR(64) NOT NULL,
    position_no INTEGER NOT NULL,
    voided BOOLEAN NOT NULL,
    created_at VARCHAR(40) NOT NULL,
    FOREIGN KEY(event_id) REFERENCES lottery_event(id),
    FOREIGN KEY(prize_id) REFERENCES lottery_prize(id),
    FOREIGN KEY(participant_id) REFERENCES lottery_participant(id),
    FOREIGN KEY(draw_id) REFERENCES lottery_draw(id)
);
CREATE INDEX ix_lottery_win_event ON lottery_win(event_id,voided,created_at);

-- People who scanned but could not find themselves on the list.
CREATE TABLE lottery_walkin (
    id VARCHAR(64) PRIMARY KEY,
    event_id VARCHAR(64) NOT NULL,
    customer_id VARCHAR(64) NOT NULL,
    name VARCHAR(80) NOT NULL,
    dept VARCHAR(80) NOT NULL,
    status VARCHAR(20) NOT NULL,
    created_at VARCHAR(40) NOT NULL,
    UNIQUE(event_id,customer_id),
    FOREIGN KEY(event_id) REFERENCES lottery_event(id)
);

INSERT INTO permission(code,name,module) VALUES
('lottery:read','查看活动抽奖与签到（总部）','活动抽奖'),
('lottery:write','操作签到、奖项与抽奖（总部）','活动抽奖'),
('lottery:rules','配置抽奖规则（总部）','活动抽奖');
-- Built-in headquarters role only. Custom and branch roles must be granted explicitly.
INSERT INTO role_permission(role_id,permission_code)
SELECT r.id,p.code FROM app_role r JOIN permission p ON p.code IN ('lottery:read','lottery:write','lottery:rules')
WHERE r.id='hq' AND r.builtin=TRUE AND r.data_scope='GLOBAL';
