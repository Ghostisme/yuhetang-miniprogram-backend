# 会员卡余额与消费定时同步

Java 负责客户归属、同步队列及数据库事务；独立 Python 定时任务使用已授权的酷鼠登录会话，直接读取营业台「会员查询」和报表「会员消费明细／订单详情」使用的只读接口，不启动浏览器或逐页点击。每批客户复用一个请求上下文与连接，按客户串行读取并保留请求间隔，不查询充值记录和无关卡类。查询是只读的，不充值、不扣款，不重放历史消费为余额流水。

服务器每分钟自动发现已有手机号、尚未入队的客户，包含从未登录小程序或打开后台页面的导入客户。首次自动排队同步，成功后下一次安排在北京时间次日 03:00。任务和到期时间持久化，重启后补跑到期任务；无需点击同步按钮。普通错误默认 5 分钟后重试，登录失效延迟重试，未匹配的客户次日复查。正在首次查询的客户优先于未查询的每日初始化任务；打开已成功同步的客户不会重置每日计划或错误重试等待。管理员主动刷新同样优先，但保留 30 秒冷却和运行中租约保护。管理后台和小程序读取同一份结果；管理后台在排队或查询中每 2 秒查看进度，完成后恢复每 15 秒；小程序可见页面每 15 秒读取一次后台最新结果，日期和门店只过滤已同步记录。

逐卡核对会员详情中的完整手机号、卡数量和总余额。搜索列表可以显示掩码手机号，身份以详情的完整手机号为准。若仅有一张储值卡且逐卡接口金额与会员详情账户余额不一致，采用会员详情账户余额更新该卡，避免卡接口旧值被继续展示；多张卡金额合计冲突时无法可靠分配差额，本次同步失败并保留上次成功快照，后台标记待核对。每张卡按卡号和所属门店展示；当前生产 KU52 模式仅展示酷鼠卡，不展示或相加本地账本；本地记录继续保留但资金操作返回 409。独立维护仅为未来预留，必须完成切换核对后再启用。

营业台手机号搜索会同时返回历史上带 `!` 的号码等模糊候选。同步逐一读取候选详情，只采集完整手机号精确一致、会员 ID 也一致的档案；其他号码（包括带 `!` 的赠送卡档案）在读取卡和消费前跳过，不会阻断后面的正常匹配，也不会自动去除标记合并。所有候选均不符合时仍报 `SOURCE_IDENTITY_MISMATCH` 并保留旧结果，不写入空卡或零余额。带标记档案的卡归属需另行核实，不能仅凭搜索同屏认定属于当前授权号码。

除近期消费外，历史查询按已核实的完整手机号、会员 ID 和卡号读取正常会员消费报表（仅消费类型 30），再逐单读取详情。每笔必须同时核对卡扣款前后金额、实际消费门店、订单号、正常状态、项目和该会员全部已知卡的支付合计；混合支付订单不把整单金额当成该会员扣款。不会用累计消费金额编造明细，也不会合并其他手机号的档案。

单会员每次最多读取 20 张卡、每卡 20 条报表记录、40 个订单详情，历史阶段设 180 秒预算；超过边界会明确保留待核对提示，不宣称取得完整历史。旧订单字段缺失、未知订单状态或个别详情不一致时，仅发布独立核实成功的记录并保留警告；同凭证冲突的记录隔离，不按后读覆盖。登录失效、访问拒绝仍中止整个采集，不绕过验证。Java 只在显式部分成功标记与完整行校验都通过后接收部分明细，已有历史不会因本次缺失而删除。当前 KU52 模式不开放本地历史补录。

未匹配、登录过期、部分卡缺失或多卡总额冲突时保留上次成功数据；余额同步失败或快照过期时，各余额页面标明显示的是上次成功结果，服务号不返回未经确认的具体金额。

## 首次安装

本目录由整体发布包补齐 `ku52_export.py`、`ku52_data.py` 和 `stores.json`。本包不包含登录 Cookie、密码和生产数据。

1. 将本机已经登录酷鼠后的源系统专用 `browser-state.json` 私下上传至 `/home/ubuntu/yuhetang-ku52-browser-state.json`。文件包含登录会话，不要贴到聊天里，也不要放在网站目录。本机原文件路径为（有效性须重新验证，不能按文件存在判定登录有效） `D:\github_code\裕和堂相关项目\ku52-member-exporter\data\browser-state.json`。
2. 在整体包目录执行：

```bash
sudo python3 -B member-sync/configure.py --session /home/ubuntu/yuhetang-ku52-browser-state.json
sudo bash update.sh --check
sudo bash update.sh --reload-env
sudo bash member-sync/install.sh
```

配置脚本明确设置 `MEMBER_DATA_SOURCE=KU52`，保留 `KU52_SYNC_TOKEN`，并设置 `KU52_SYNC_DAILY_TIME=03:00`、`KU52_SYNC_RETRY_SECONDS=300`，移除旧的高频同步间隔配置。原配置先备份到权限为 0700 的 `/etc/yuhetang-ku52-sync`。Java 必须通过更新入口重新创建容器加载配置，`docker restart` 不会重新读取 env 文件。首次安装脚本准备独立 Python 虚拟环境和 Playwright；兼容安装保留 Chromium（新查询链路不使用浏览器），不修改 OpenResty 站点和 MySQL 安装。

3. 无需打开管理后台或小程序页面，直接执行：

```bash
sudo systemctl start yuhetang-ku52-sync.service
sudo journalctl -u yuhetang-ku52-sync.service -n 30 --no-pager
```

成功日志形如 `SYNC state=READY cards=4 orders=20`。`IDLE` 表示当前没有到期任务。确认后启用定时任务：

```bash
sudo systemctl enable --now yuhetang-ku52-sync.timer
sudo systemctl list-timers --all yuhetang-ku52-sync.timer
```

定时器每批结束后约 5 秒检查队列（1 秒调度精度）；空队列不加载 Playwright 或启动浏览器，只有轻量队列检查。每批最多 10 个客户且领取新任务的时间窗口最多 10 分钟，避免多个采集进程重叠。每日 03:00 是到期任务开始处理的时间，不代表所有客户同时完成；实际进度取决于人数及源系统响应。可用 `configure.py --daily-time 03:00 --retry-seconds 300` 修改，之后通过整体更新入口 `--reload-env` 生效。旧参数 `--interval-seconds` 只兼容旧命令，不再控制成功任务的每日频率。

## 已安装环境升级

使用累计更新包内的 `sudo bash update-daily.sh --check` 和 `sudo bash update-daily.sh`。入口会备份并更新 Java、管理后台和现有采集代码，启用定时器；保留虚拟环境、浏览器、登录会话和 systemd 浏览器路径配置，不需要再次下载浏览器。不要为这次升级重复运行首次安装脚本。

只读核对计划及队列数量（不显示客户资料，也不领取采集任务）：

```bash
sudo /opt/yuhetang-ku52-sync/.venv/bin/python -B /opt/yuhetang-ku52-sync/worker.py --config /etc/yuhetang-ku52-sync/config.json --status
```

每日排队功能使用既有同步任务表，不新增或改写已发布数据库迁移。所有既有客户、余额和消费记录保留。

## 登录会话过期

推荐启用服务器自动续登（仅配置一次账号；不影响记账来源、每日计划、会员或小程序版本）：

```bash
sudo /opt/yuhetang-ku52-sync/.venv/bin/python -B /opt/yuhetang-ku52-sync/authctl.py configure
sudo /opt/yuhetang-ku52-sync/.venv/bin/python -B /opt/yuhetang-ku52-sync/authctl.py status
```

前提：先通过独立自动续登更新包安装 `authctl.py`、`session_auth.py` 和配套 worker。没有配置自动续登时保留旧的手工会话模式。密码只在服务器终端隐藏输入，保存至私有目录 `auto-login.json`，权限 0600；不进入 Java 环境、前端、代码仓库或日志。

普通登录过期：自动使用正常登录表单重新登录，然后重试同一客户。`SESSION_SAVED` 只表示已保存新会话，必须后续会员查询成功才记 `READY`。网络错误按 5/15/60 分钟退避；验证码、设备确认或未完成登录会记为 `ACTION_REQUIRED`，停止自动提交密码。管理员完成正常验证、更新私有会话后会自动重新检查；也可显式运行 `authctl.py retry` 进行一次受控重试。

浏览器仅在需要续登时短暂启动，日常仍为快速 HTTP 查询。不需要保持本地电脑或浏览器开启，也不需要更新小程序。查看状态和日志：

```bash
sudo /opt/yuhetang-ku52-sync/.venv/bin/python -B /opt/yuhetang-ku52-sync/authctl.py status
sudo journalctl -u yuhetang-ku52-sync.service -n 40 --no-pager
```

一次性安全确认不能由重启服务代替。不使用验证码绕过，保留已有成功数据，不把失效查询显示为 0 元。手工更新会话使用专用恢复脚本，不再重复运行会改动业务配置的首次 `configure.py`。

## 数据与服务位置

- 新表：`ku52_sync_job`、`ku52_member_card`、`ku52_consumption_record`，位于现有独立 `yuwatang_reservation` 库。
- 采集代码：`/opt/yuhetang-ku52-sync`；私有配置和会话：`/etc/yuhetang-ku52-sync`。
- 查看状态：`systemctl status yuhetang-ku52-sync.timer`，`journalctl -u yuhetang-ku52-sync.service`。
- 暂停采集：`sudo systemctl disable --now yuhetang-ku52-sync.timer`。上次成功数据仍可查询。
- 部署前完整备份由整体更新脚本执行；原会员归属门店、本地余额流水及现有消费记录保留。

## 性能与验证边界

服务器日志新增 `mode=MEMBER_QUERY duration_ms=...`，用于核对实际单客户采集时间；不输出手机号、卡号、余额、Cookie 或请求 URL。首次查询仍受源系统响应、登录有效性及正在执行的单个任务影响，不承诺固定秒数。每日 03:00 的自动同步和快照先读机制保留。

登录失效、访问限制、接口结构变化或卡数/金额不一致时不返回伪造的 0 元，也不清空上次成功结果。新旧代码不会自动切换金额来源，仍以酷鼠为准，不在酷鼠写入余额。
