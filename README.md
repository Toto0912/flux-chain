# FluxChain v1.2.0-rc.1（预发布版）

## 安装面板

支持 x86_64 Linux，使用 MySQL 5.7。请预装 Docker Engine、Docker Compose v2、curl、tar、sha256sum；低内存 VPS 请先启用并持久化 swap。

在当前目录执行，无需编译：

```bash
curl -fL --retry 2 https://raw.githubusercontent.com/Toto0912/flux-chain/main/panel_install.sh -o panel_install.sh && sudo bash panel_install.sh
```

默认前端端口 `6366`、后端端口 `6365`，安装时可修改。全新安装的管理员账号为 `admin_user`，临时口令保存在安装目录的 `.initial-admin-password`（权限 0600）。首次登录只能修改凭据。已初始化的备份保留原账号和密码；仍使用历史默认口令的管理员可在安装主机运行 `bash panel_install.sh init-admin` 领取临时口令。升级后需重新登录。首次改密前迁移安装目录时，请随数据库安全保存匹配的 `.initial-admin-password`（0600）。若文件遗失但仍持有原临时口令，可按脚本提示在安装主机隐藏输入，恢复权限为 0600 的单行文件（末尾换行可选）。此操作可在面板离线时完成。保留原 `.env` 和数据库卷，在原安装目录执行 `bash panel_install.sh update` 续办。已有面板仍在线时也可直接登录改密。仅恢复数据库无法从摘要还原临时口令。

### 使用原项目数据库备份

全新安装前，将备份命名为 `gost.sql`，放在 `panel_install.sh` 同目录。脚本优先使用该文件，恢复后使用原账号密码。**仅在新装面板时导入，执行更新等操作不会导入此数据。**

### 回退到 v1.2.0-rc.1 后再次升级

仅当面板实际回退并运行过 2026 年 12 月 9 日发布的原版 rc.1（提交 `686be96`），再次升级时才需要重建个人提醒基线。备份数据库并停止所有面板后端实例，先完成普通数据库迁移，然后使用 MySQL 客户端在面板数据库中手动执行一次安装目录下的 `springboot-backend/src/main/resources/db/rebaseline_after_rc1.sql`，再启动新版面板。在线和离线包均附带该文件。新装、普通升级及重启会保留当前提醒进度。

## 安装与更新节点

从 v1.1.8 升级时，先更新面板，再逐台更新入口和各跳候选节点。轮询和随机链由出口上报最近一次业务连接选中的目标；旧出口或尚无业务连接时，面板显示“暂无业务目标记录”。节点更新会重启本机服务，请在合适的维护时间执行。

在“节点监控”添加服务器，点击“安装”复制命令，以 root 执行。节点支持 amd64、arm64，需 systemd；必须使用本项目定制节点。面板“网站配置”支持填写 `https://域名`（反向代理自动使用 `wss://` 与 `https://`，默认通过 `X-Node-Secret` 请求头鉴权）。

在线安装（替换面板后端地址或 `https://域名` 与节点密钥）：

```bash
curl -fL --retry 2 https://github.com/Toto0912/flux-chain/releases/download/v1.2.0-rc.1/install.sh -o install.sh && sudo bash ./install.sh -a '面板地址:6365' -s '节点密钥'
```

中国大陆服务器下载较慢时，将同版本 `install.sh` 和 `gost-linux-amd64` 上传至节点同一目录，进入该目录执行；ARM64 改用 `gost-linux-arm64`：

```bash
sudo bash ./install.sh -b ./gost-linux-amd64 -a '面板地址:6365' -s '节点密钥'
```

更新节点（内置更新前备份与健康检查，启动失败或异常重启会自动回滚旧版）：

```bash
# 在线更新：移开脚本同目录中的旧二进制文件
curl -fL --retry 2 https://github.com/Toto0912/flux-chain/releases/download/v1.2.0-rc.1/install.sh -o install.sh && sudo bash ./install.sh -u
# 离线更新：上传同版本脚本和新程序后执行
sudo bash ./install.sh -u -b ./gost-linux-amd64
```

## 更新已有面板

在原安装目录执行，保留 `.env` 和数据库卷（更新后可交互选择清理旧版镜像，或随时执行 `sudo bash panel_install.sh cleanup` / 菜单选项 5 仅清理严格低于当前版本且未在使用的 FluxChain 镜像）：

```bash
sudo bash panel_install.sh backup && curl -fL --retry 2 https://raw.githubusercontent.com/Toto0912/flux-chain/main/panel_install.sh -o panel_install.sh && sudo bash panel_install.sh update
```

## 源码构建

下载完整源码，在仓库根目录执行；构建需联网，已有部署将 `install` 改为 `update`：

```bash
sudo env PANEL_IMAGE_MODE=build bash panel_install.sh install
```

编译节点（需 Go 1.23.4+ 或 Docker，输出至 `artifacts/`）：

```bash
bash build_node.sh amd64 && bash build_node.sh arm64
```

## 离线部署

从 [v1.2.0-rc.1 Release](https://github.com/Toto0912/flux-chain/releases/tag/v1.2.0-rc.1) 下载 `fluxchain-offline-amd64-v1.2.0-rc.1.tar.gz` 和 `SHA256SUMS`，上传至服务器当前目录。预装 Docker 和 Compose 后执行：

```bash
awk '$2 == "fluxchain-offline-amd64-v1.2.0-rc.1.tar.gz"' SHA256SUMS | sha256sum -c - && tar -xzf fluxchain-offline-amd64-v1.2.0-rc.1.tar.gz && sudo env PANEL_IMAGE_MODE=load bash panel_install.sh install
```

离线包包含面板、MySQL 镜像及部署资源，不包含 Docker/Compose。已有部署请保留 `.env`，将 `install` 改为 `update`。

基于 [Flux Panel v1.4.3](https://github.com/bqlpfy/flux-panel) 二次开发。保留 [Apache 2.0](LICENSE)、前端 [MIT 许可证](vite-frontend/LICENSE)、字体 [SIL OFL 1.1](springboot-backend/src/main/resources/fonts/OFL.txt) 及各依赖、素材的原有署名与许可。

## 功能演示

原生 UDP 和 QUIC 转发链可以选用「UDP STUN 到 Google」。系统沿各候选路径测量到 `stun.l.google.com:19302/udp` 的往返时间并据此选路，业务仍发送至配置的目标。启用前请更新入口和所有候选节点程序，并为探测中继预留可用 UDP 端口。

普通转发支持 TCP 和 UDP 诊断。配置多个目标时，可启用目标健康检查，并用「最低延迟」策略自动切换目标。普通转发和转发链均可选用「UDP 回显」，支持自定义回显端口（默认 `19302/udp`）与 HMAC 密钥鉴权，并可从面板复制一键安装与卸载命令。使用新探测方式前请升级参与探测的节点。

转发链与完整路径探测：

![转发链列表与完整路径探测结果](docs/images/forward-chain-overview.png)

创建转发链：

![创建转发链配置界面](docs/images/forward-chain-create.png)
