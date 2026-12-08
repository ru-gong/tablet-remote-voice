# TLS 中继

平板经常不在 Mac 旁边。两边都主动连出到同一台中继。不需要给平板或 Mac 开入站端口，也不要在这条链路上再加一层必须先拨通的 VPN。

音频只留在内存里。中继不做语音识别，也不把声音写成文件。

## 本机试跑

默认端口是代码里的 **47631/TCP**。只开 TLS。

```sh
export RELAY_TOKEN='…'
export RELAY_HOST="${RELAY_HOST:-127.0.0.1}"
export RELAY_PORT="${RELAY_PORT:-47631}"
sh scripts/run-relay.sh
```

`scripts/run-relay.sh` 在没有 `RELAY_TOKEN` 时直接退出。它加上 `--self-signed`，只适合本机。进程会打印证书 SHA-256。把这个指纹、`RELAY_HOST`、`RELAY_PORT` 和同一个令牌填进平板和 Mac。令牌不要写进仓库、脚本或截图。

然后按住遥控器语音键。Mac 应先收到开始，再收到音频，松开后收到结束。令牌不对或第一帧不是令牌的连接会被拒绝。

## 部署

生产不要长期使用 `--self-signed`。

```sh
export RELAY_HOST=0.0.0.0
export RELAY_PORT=47631
export RELAY_TOKEN='…'
export RELAY_KEYSTORE=/path/to/relay.p12
export RELAY_KEYSTORE_PASSWORD='…'
./gradlew :relay:run
```

- 监听地址和端口用环境变量。安全组或防火墙只额外放行你选的 TCP 端口。
- `RELAY_TOKEN` 放在权限收紧的环境文件里，不要放进本仓库。
- `RELAY_KEYSTORE` 指向 PKCS12。密码只来自 `RELAY_KEYSTORE_PASSWORD`。keystore 文件已被 `.gitignore` 排除。
- 证书若由受信 CA 签给域名，客户端主机填域名，指纹可以留空。若证书签的是 IP 或自签，把启动时打印的 SHA-256 填进两端界面。
- 需要 JDK 17 与 Gradle 8.11.1。内存紧的机器上可以在别处先编出发行方，再只拷运行所需文件，不必在服务器上跑完整的 Android 构建。服务器只需要 `:relay`（它依赖 `:protocol`），不要在那台机器上编 APK。
- 不要占用或改动机器上已有的 WireGuard 或其他组网。

客户端主机和端口填你这台中继，不要把某一次的现网地址写进文档后再当默认值。界面里若出现示例地址，那只是输入框提示，不是令牌，也不是必须连那一台。

Mac 侧若写阻塞超过约 12 秒，或发送失败，会显示「中继没有响应，正在重连。」并重连。见 [runtime.zh.md](runtime.zh.md)。
