# WebRTC 服务部署

## 用公网 IP 部署

在有**固定公网 IPv4** 的 Linux 云主机安装 Docker Engine、Docker Compose 插件和 Python 3.8 或以上版本（自检仅用标准库）。安全组与主机防火墙放行下面的入站端口。

| 入站端口 | 用途 |
| --- | --- |
| TCP 80、443 | 签发和续期 IP 证书、HTTPS 接口、WSS 信令 |
| UDP 3478、TCP 3478 | STUN/TURN，TCP 可作为手机侧备用连接 |
| UDP 49180–49219 | TURN 中继媒体端口 |

把本目录复制到云主机。进入目录运行下面的命令，把示例地址换成云主机的公网 IPv4。

```sh
bash setup.sh 你的公网IPv4
```

脚本生成独立密钥并用一个 Compose 项目启动 Caddy、WebRTC 信令和 coturn。Caddy 自动申请和续期 Let’s Encrypt 公网 IP 证书。启动后会等待 HTTPS 就绪并自动运行自检。请保留 `.env` 和 Caddy 数据卷，重启可用 `docker compose up -d`。

| 生成的文件 | 用途 |
| --- | --- |
| `setup-output/android-link.txt` | 在 Android App 的「设置」粘贴并保存。也可手动填写公网 IP |
| `setup-output/config.local.h` | 默认小车的私有配置。安全下载后直接导入 [Windows 烧录工具](../flasher/README.md)，或复制到 `firmware/src/config.local.h` 后[自行编译](../firmware/README.md) |

在 Android App「设置」中填写公网 IPv4 或粘贴生成的地址。默认固件先走 TURN 中继，可在 App 中选择仅直连。每辆小车同一时间允许一个控制会话。设备端用 `DEVICE_KEY` 鉴权，App 的观看会话没有用户级登录。请仅向有权限遥控车辆的网络或用户开放控制入口。开启环境探测后，同一入口也能发起会计费的分析请求。

## 自动自检

新部署会在 `docker compose up` 后自动等待 HTTPS 健康接口，最多等 90 秒再检查。已部署的服务器可以直接把下面这句话发给有服务器访问权限的 AI。

> 请检查我的小车服务器。按 server/AGENTS.md 执行，告诉我哪些项目通过、哪些异常、小车是否在线，以及下一步怎么处理。只做检查。

### AI 执行方式

在本目录选择符合当前环境的方式。远程方式使用已验证的 SSH 主机和现有密钥，不交互输入密码。用真实的部署路径和公网 IPv4 替换示例参数。

```sh
# 外部电脑，Windows 也可用 python 代替 python3
python3 -B check_remote.py --ssh SSH别名 --dir /opt/p4/server --ip 公网IPv4

# 已在目标主机的 Compose 部署目录
bash check.sh --json
```

远程方式将两份检查代码经 SSH 送入服务器内存，无需上传项目、更新镜像或安装脚本。需要指定服务端 Docker CLI 配置时可追加 `--docker-config /绝对路径`。AI 在外部电脑上会再检查公网 TCP 80、HTTPS 443 证书和接口、WSS 路由、TCP 3478 和 UDP STUN。结果中 `public_` 开头的检查来自外部电脑。主机与电脑都需 Python 3.8+。

服务器本机检查适用于本项目的公网 IPv4 Compose 部署。需要当前账号能读取部署配置、访问本机 Docker 和系统信任的 CA 证书。若 Compose 覆盖配置关闭了 `turn` 服务，则检查独立容器 `p4-webrtc-turn`。

| 检查 | 如何理解结果 |
| --- | --- |
| 配置、容器和资源 | 比较运行中信令服务与 `.env` 的地址、车辆和密钥，核对容器运行状态、健康检查、重启次数、磁盘、可用内存、负载。每个容器抽样近十分钟最后 100 行日志，只报告匹配数量 |
| 证书与信令 | 本机连接 127.0.0.1，按公网 IP 校验证书信任链和有效期。确认 `/healthz`、车辆列表及两个 WSS 路由对无凭据请求的拒绝响应。不会接管真实会话或发送指令 |
| 车辆状态 | `vehicles.online` 和 `vehicles.total` 给出在线数与登记数。小车断电、未烧录或 4G 未联网时，服务器自检仍可能全部通过 |
| 中继 | 真实验证 STUN 响应和 TURN 临时凭据，申请一个中继端口，核对映射的公网地址和 UDP 端口范围后立即释放。不占用车辆，不发送媒体 |
| 边界 | 仅识别简单的 iptables INPUT 策略。无法确认的规则会提示复核。仍需实车验证跨网图传、对讲、控制和中继端口可达性。环境探测仅检查密钥配置，不产生付费请求 |

`bash check.sh` 默认给出中文报告。`--json` 仅输出一份报告，包含 `status`、`counts`、`checks` 和 `unverified`。退出码 0 表示通过或有提醒，1 表示有检查失败，2 表示自检无法完成。排查时看失败项的 `hint`。若首次签发超过等待时间，可在证书就绪后单独复检，无需重新部署。单独检查不重启容器、不改服务配置、不开放额外端口。

## 手机连接与配置

### 退出后重新连接

从 Android 1.1.26 起，控制页进入后台后会释放信令连接。小车断电时允许多个客户端等待上线，等候期间没有控制权。小车上线后，服务器只允许一条连接控制，其他客户端收到 `4001` 并等待重试。

新版 App 按服务器生成随机恢复凭据，在 HTTPS 升级到 WebSocket 时通过 `X-P4-Resume` 发送。反向代理应保留这个请求头，避免将其写入日志。只有同一辆车且凭据匹配时，新连接才能替换自己的旧连接。服务器先停止旧会话，再分配新会话，旧连接收到 `4002` 后停止自动重试。其他设备和旧版 App 不能凭相同 IP 地址接管会话。

若客户端收到 `ready` 后 12 秒内没有发起协商，或发起后 35 秒内没有提交应答，服务器会以 `4003` 释放未完成的会话。完成协商后，单纯观看而不动摇杆不会被清退。

在 `server/` 目录安装依赖后，运行 `npm test` 验证信令接口、连接交接、旧消息隔离及控制指令。用 `python3 -B -m unittest discover -s test` 测试部署与自检。排查时使用 `docker compose logs --since 10m signaling` 查看连接事件。日志中的客户端类别只用于排查，无法确认具体操作者身份。

### 启用环境探测

在服务器的 `.env` 中设置 `DEEPSEEK_API_KEY`，限制该文件的读取权限，然后运行 `docker compose up -d --build signaling`。Android 的录制模式只会发送小车视角的一帧。

每次点击「环境探测」，App 会把当前小车画面的一帧作为 JPEG 上传到 `POST /p4-intercom/rtc/environment`。接口同一时间处理一次请求，单张照片最大 512 KiB。服务器把本次照片交给 DeepSeek 的 `deepseek-flash` 图像接口，并返回中文描述。 [DeepSeek 图像接口说明](https://api-docs.deepseek.com/guides/vision/)

环境探测结果中的 `text` 可直接显示。`report` 提供概况 `scene`、人员 `people`、物体与障碍 `objects` 和前方通路 `path`。人员和物体列表的每项均包含名称 `name` 和描述 `detail`。只有可用的纯文字结果时，接口返回 `text`。

「请求帮助」随当前小车的 WebRTC 信令会话发送。车端声明支持后，服务器才会转发按钮请求，并把车端受理确认返回给 App。同一会话的两次请求至少间隔 5 秒。

### 添加其他小车

默认的「小车 1」使用原有的 DEVICE_KEY，现有固件可继续使用。为新车分别运行 `openssl rand -hex 32` 生成设备密钥，再在服务器的 `.env` 增加 P4_CARS 配置。把示例中的 key 换成实际生成的值，如需更多车辆，在数组中添加对应条目。

```dotenv
P4_CARS='[{"id":"car-2","name":"小车 2","key":"用新生成的64位十六进制密钥替换"}]'
```

在每辆新车的 `firmware/src/config.local.h` 中填写同一个 `INTERCOM_HOST` 和各自的 `DEVICE_KEY`，按[板型和 ESP-IDF 版本](../firmware/README.md)编译烧录。运行 `docker compose up -d signaling` 应用配置，再从 Android 控制页选择「切换小车」。同一辆车同一时间只接受一个控制端。

脚本会从 Linux 默认路由读取 TURN 的本机网卡地址。多网卡或云网络使用其他地址时，第二个参数可指定 TURN 绑定的本机 IPv4，例如 `bash setup.sh 你的公网IPv4 10.0.1.5`。公网地址经云平台映射时，TURN 的监听和中继端口需要保持原端口号。

证书签发失败时优先检查公网 IP、入站端口和端口占用。更换公网 IP 时，在 `.env` 中更新 `PUBLIC_IP`，重新运行脚本生成连接地址和固件配置，再更新 App 和固件。设备密钥和 TURN 密钥会保留。

## 现有域名部署

当前入口为 `webrtc.mjs`。Node.js 服务只在本机 `127.0.0.1:18128` 监听。Nginx 对外提供 HTTPS 和 WSS，coturn 提供公网媒体转发。

### 服务配置

安装 Node.js 24，进入服务器上的 `server/` 目录并安装依赖。

```sh
npm install --omit=dev
```

`DEVICE_KEY` 和 `TURN_SECRET` 是两个独立的 64 位十六进制值，可分别用 `openssl rand -hex 32` 生成。示例 systemd 单元从 `/etc/esp32-p4-intercom.env` 和 `/etc/p4-webrtc.env` 读配置。将这些文件放在服务器上，仅授权服务管理员读取。

| 变量 | 用途 |
| --- | --- |
| `DEVICE_KEY` | 固件的设备密钥 |
| `P4_CARS` | 可选的额外小车 JSON 数组，包含独立的 id、name 和 key |
| `PUBLIC_ORIGIN` | Android App 使用的 HTTPS 源，例如 `https://公网IPv4`，不带结尾斜杠 |
| `TURN_HOST` | 客户端可访问的 TURN 域名或公网地址，不带协议和端口 |
| `TURN_SECRET` | 与 coturn 的 `static-auth-secret` 一致的密钥 |
| `DEEPSEEK_API_KEY` | 服务器调用 DeepSeek 的密钥，启用环境探测时设置 |

手动试运行时，在环境变量已设置的终端执行 `node webrtc.mjs`。持续运行可以用 [p4-webrtc.service](p4-webrtc.service)，并按实际安装位置检查 `WorkingDirectory` 和 Node 路径。

### HTTPS 和 TURN

1. 使用 [nginx-webrtc.conf](nginx-webrtc.conf) 中的两个 location 块接入自己的 HTTPS 虚拟主机。车端可使用匹配证书的域名，Android 仍需匹配公网 IPv4 的可信证书。
2. 在 coturn 启用 `use-auth-secret`，将 `static-auth-secret` 设置为 `TURN_SECRET`，监听端口设为 3478。云主机在公网地址映射之后，需要按实际网络设置 coturn 的监听、转发及公网映射地址。
3. 放行 HTTPS 的 TCP 443，以及 TURN 的 UDP 3478。需要 TURN 的 TCP 备用链路时同时放行 TCP 3478。再放行与 coturn `min-port` 和 `max-port` 一致的 UDP 中继端口范围，本项目联调使用 49180–49219。
4. 在 Android App 的「设置」中保存服务器公网 IPv4。点「声音」和「对讲」分别开启收听与说话。

默认固件优先使用 TURN，失败后同时检查直连和中继。画面仅显示连接状态。在 Android「设置」开启「仅 P2P 直连」后，服务器继续承担信令及 STUN 探测。

Compose 配置预留 40 个 UDP 中继端口，总分配上限为 32，每个临时用户名最多分配 4 个。一次观看可能使用多个分配。排查连续重连时无法出图的问题，可以核对 coturn 的分配数量和配额。测试时用「结束通讯」释放连接，强制终止 App 可能让旧的 UDP 分配在服务器上保留到过期。
