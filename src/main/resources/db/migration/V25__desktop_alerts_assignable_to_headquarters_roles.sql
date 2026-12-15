INSERT INTO permission(code,name,module)
SELECT 'desktop-notifications:volume','调整 PC 提示音音量（总部）','PC 消息提醒'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code='desktop-notifications:volume');
