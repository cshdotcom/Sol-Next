# solnext APK 差分工具

在仓库根目录用 JDK 17 运行以下命令。工具只读取本地文件，既不签名，也不安装或发布。

## 基包已知时生成定向差分

离线工具和手机端通过 [ApkDelta.java](../../sol-core/src/main/java/ai/sol/next/core/net/ApkDelta.java) 共用同一套校验和还原逻辑。

```bash
bash scripts/apk-delta/delta.sh test
bash scripts/apk-delta/delta.sh make old.apk new.apk update.snd.gz > measurement.json
bash scripts/apk-delta/delta.sh apply old.apk update.snd.gz rebuilt.apk \
    "$OLD_SHA256" "$NEW_SHA256" "$PATCH_SHA256" "$NEW_BYTES"
cmp new.apk rebuilt.apk
apksigner verify --verbose --print-certs rebuilt.apk
```

- `old.apk` 必须与用户已安装的 APK 逐字节一致。使用同一渠道、包名、签名体系、ABI 的已签名成品，直接从每个旧版生成到最新版的补丁。不同的旧包应分别生成和验证。
- `make` 输出 JSON。发布前将 `old_sha256`、`new_sha256`、`patch_sha256` 和 `new_bytes` 与可信发布记录核对，再设置上述变量。三个 SHA-256 均为 64 位十六进制字符串，目标大小为十进制字节数。客户端需从可信更新清单获取这些字段，不能直接信任补丁头。
- 输出文件必须不存在。命令成功后才能使用产物。还原时需有足够空间存下完整 APK。单文件上限为 2 GiB。补丁大小取决于两次签名成品之间的实际变化。缺少匹配的基包或补丁收益较低时提供完整 APK。
- `apply` 按 128 KiB 分段校验和写入。手机端还要核对包名、版本和签名，再交给系统安装器。取消会抛出 `InterruptedIOException` 并清理本次生成的临时文件。

`test` 使用临时合成数据覆盖错位分块、文件保护、取消、错误摘要、容器损坏、越界指令和还原结果不符。Gradle 的 `sol-core` 测试也包含独立构造格式的 `ApkDeltaTest`。

## 多个版本共用一个目标索引

```bash
bash scripts/apk-delta/delta.sh index test
bash scripts/apk-delta/delta.sh index make new.apk new.sidx
bash scripts/apk-delta/delta.sh index plan old.apk new.apk new.sidx
bash scripts/apk-delta/delta.sh index verify old.apk new.apk new.sidx
```

[ApkChunkIndex.java](../../sol-core/src/main/java/ai/sol/next/core/net/ApkChunkIndex.java) 在手机本地查找可以直接复用的旧包片段。新包需要支持 HTTP 范围请求，每次合成最多获取 192 个范围。目标索引只需生成一次，发布前应分别用可用的历史包验证。旧客户端需要内置合成逻辑或使用配套更新助手。

`index plan` 只预估流量和请求数，不写出目标包。`index verify` 从本地新包模拟取片，校验还原结果并报告 `total_download_bytes`。该数值包含索引和待下载片段，不包含 HTTP 开销、重试或首次下载助手的流量。新旧版本差异较大时可能接近完整下载。
