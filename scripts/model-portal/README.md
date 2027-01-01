# 模型服务入口与邀请奖励

用户从 [模型 API 控制台](https://api.solnext.app/go/) 登录，或在 Codex Go 内置模型服务里进入同一个看板。模型费率按单位展示，用量和余额以已入账记录为准。

## 下载服务端源码

安卓应用的编译不需要部署服务端。自建模型服务时请使用[与 Build 1129 配套的完整目录](https://github.com/chongyangzhang92-hub/codex-go/tree/4714b3b1d30caca79c8f737f9fb1b50cc6379e5c/scripts/model-portal)，其中包含邀请接口、结算任务、集成测试、数据库脚本和网页。

- 下载 [Build 1129 源码 ZIP](https://github.com/chongyangzhang92-hub/codex-go/archive/refs/tags/v0.3.9-build.1129.zip) 后解压，打开 `scripts/model-portal`。
- 如果已有完整 Git 克隆，在仓库根目录执行以下命令即可离线导出同一份源码。请在导出的目录中执行下文的服务端操作。

```sh
mkdir ../model-portal-1129 &&
  git archive 4714b3b1d30caca79c8f737f9fb1b50cc6379e5c:scripts/model-portal | tar -xf - -C ../model-portal-1129
```

仅构建网页时，在空目录执行 `node /path/to/model-portal/build_web.mjs`。主分支使用 Node.js 打包，生成的七个静态文件与 1129 服务端快照完全相同。

## 接入

- 在空目录执行 `python3 /path/to/model-portal/build_web.py` 生成静态文件。将 start.html 用于 /go/，另外六个文件部署在同一目录下。Sub2 用户前端按顺序加载 credit 和 external-keys 的样式与脚本。页面按站点和路径校验，自建实例需要同步更换站点及 API 地址，并配置 HTTPS、同源登录和控制台的一次性凭证交换。
- 数据库需要 Sub2 用户、充值与订单表。在隔离库核对字段与精度，创建非特权角色 go_ref_api，再由部署角色一次性执行 referral.sql。不要同时开启 Sub2 的另一套返利。为 referral.py 单独设置 PostgreSQL 环境或本地对等认证，使用该非特权角色。服务只监听本地回环地址。由反向代理转发 GET /go/referral 与 POST /go/referral/bind，保留 Host、Origin 和认证头，禁止缓存和记录请求正文。
- 首次充值前可绑定一次，受邀人以邀请列表中的直属关系为准。禁止自邀、换绑、循环关系和停用账号。只有直接邀请人获得奖励。

## 充值与退款核验

1. 经办人先独立核对支付宝到账流水、用户和兑换后本金。只给实付本金单独入账。赠金、补偿和活动余额分开登记，不加支付标记。
2. 在对应的 Sub2 已完成 admin_balance 记录备注中填写 `GO-PAY:<支付宝交易号>`。退款以负数单独记账，使用 `GO-REFUND:<退款交易号>:<原支付宝交易号>`。各交易号为 16 至 40 位数字。仅受信任的经办人能写入这些标记，系统不直接核验支付宝签名。
3. 定时以独立结算身份运行 settle.py。生产每 30 秒检查一次。没有备注字段时，经办人核验后可通过 settle.py --verified 的标准输入传递一行，依次为空格分隔的入账记录 ID、用户 ID、带正负号的精确美元本金、交易号，退款另附原支付交易号。禁止将该入口开放为用户接口。
4. 同一收据和支付流水只结算一次。绑定后每笔合规实付本金的 10% 入邀请人余额。部分退款按累计本金重算差额，全额退款冲回该笔奖励。异常或冲突需人工复核，不要重建收据。余额变更和奖励流水在同一事务提交。Redis 缓存更新失败可重试，配置仅从服务器 /etc/cgmodels/panel.env 读取。测试使用临时库，不调用支付和生产 Redis。

## 测试

在 Linux 上用普通用户执行 `python3 test_referral.py`。需 PostgreSQL 16 的 initdb、pg_ctl、psql 在 PATH 中，且 /usr/bin/psql 可用。测试会创建不监听 TCP 的临时实例并关闭它。
