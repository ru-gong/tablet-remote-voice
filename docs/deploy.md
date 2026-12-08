# 把中继跑起来

这份说明只描述如何用本仓库的 `:relay` 模块启动 TLS 中继。它不包含令牌、证书指纹或某台机器的地址。那些值由操作者放在服务器本地。

- 监听 `RELAY_HOST`（部署时通常是 `0.0.0.0`）上的 `RELAY_PORT`（未设置时代码默认 47631/TCP）。只开 TLS。
- 防火墙只放行这个 TCP 端口。不要改机器上已有的 VPN 或组网规则。
- `export RELAY_TOKEN=…`，把令牌放在权限收紧的环境文件里。
- 生产设置 `RELAY_KEYSTORE` 与 `RELAY_KEYSTORE_PASSWORD`。不要长期使用 `scripts/run-relay.sh` 里的 `--self-signed`。
- 启动：`./gradlew :relay:run`，并且不要加 `--self-signed`。工具链是 Gradle 8.11.1 与 JDK 17。
- 平板和 Mac 的主机、端口、令牌、指纹在各自界面填写，与服务器环境一致。
- 音频不得落盘。中继上不要做语音识别。

更细的本地试跑步骤在 [relay.md](relay.md)。
