# 客服跨店转接

## 配置入口

总部在 **客服分配 → 跨店转接授权** 按门店查找账号，单独开启/取消授权。该配置由现有的 `chat:routing-config`（总部）管理，不要求额外开放用户、角色管理权限。

- 门店账号默认不开通；不修改 `manager` / `frontdesk` 公共角色。
- 被授权账号须启用、所在门店须启用，且具备 `chat:read`、`chat:reply`。
- 账号授权绑定当时所属门店，换店后不随账号迁移；变更在下一请求即时生效。
- 自定义角色仍可显式授予 `chat:transfer`，自动依赖会话查看、回复。角色授权会在配置区标明，须从角色处取消，不能被账号开关覆盖。
- 内置总部管理员具备转接权限；既有 `chat:route`、`chat:routing-config` 仍为总部专属。

## 接待行为

“客户沟通 → 转接门店”可选择启用的目标门店，并填写最多 500 字内部说明。

- 待接入会话可转接；接待中仅本人或具备总部分流权限的总部主管可转接。
- 已结束、非当前微信咨询路由、回复发送中的会话不能转接。
- 原会话 ID、消息、客户身份、会员归属、预约均不变。目标门店需重新接入后回复。
- 转出门店失去该会话的读取、回复、标记已读权限；可查看与本店有关的转接回执。
- 每次转接创建一条仅后台可见的系统消息，使用新的消息序号提醒目标门店，即使之前已读全部客户消息也会产生提醒。说明不会进入客户消息或消息预览；不会自动发送微信消息，也不重置微信回复额度。
- 目标门店已有同客户同渠道未结束会话时返回 `409`，不合并或覆盖。
- 客户从原入口重新进入仍继续本次转接后的会话；结束后新咨询恢复原始入口规则（通用入口使用当前默认门店）。小程序接口兼容，无需新增客户端操作。

## 接口

| 方法 | 路径 | 权限/用途 |
| --- | --- | --- |
| GET | `/api/admin/chat-routing/operators?storeId=&q=&page=1` | 总部配置；门店账号分页，12 条/页 |
| PUT | `/api/admin/chat-routing/operators/{id}` | 总部配置；`{storeId,enabled}`；按账号授权 |
| GET | `/api/admin/chats/{id}/transfer-targets` | 可转接本店会话；仅目标门店 ID、名称 |
| POST | `/api/admin/chats/{id}/transfer` | `{storeId,reason,requestId,expectedVersion}` |
| GET | `/api/admin/chat-transfers?storeId=&page=1` | 会话查看权限；按本店转入/转出过滤，12 条/页 |

`requestId` 为 8–80 位字母数字、横线或下划线，同一操作重试须保留；`expectedVersion` 取会话的 `routingVersion`。重复请求返回原交接回执；内容变化、版本变化拒绝。响应不包含目标门店会话正文。会话创建、接入和转接通过同一业务锁串行化，读/回复/标记已读在行锁后重新校验门店范围。

Flyway `V30__cross_store_chat_transfers.sql` 为增量迁移：新增转接、账号授权、入口绑定表，以及会话入口/路由版本字段；不取消现有预约或修改会员数据。

## 验证

隔离 H2 测试（不连接业务数据库或真实微信）：

```powershell
mvn -B -ntp '-Dtest=ChatTransferIntegrationTest,StoreChatIntegrationTest,RbacIntegrationTest' test
```

覆盖按账号授权、即时撤销、换店失效、门店范围、发送中保护、接待人限制、幂等并发、目标冲突、内部信息隔离、已读后提醒、原生微信与在线会话连续性及新咨询默认路由。
