## 1. 介绍

本项目用 Java 串联 streamlink 直播与录像下载、ffmpeg 剪辑、OpenList 网盘上传和 Playwright 网页投稿。

**支持录播平台**：streamlink支持的所有平台，目前包括：

- Huya
- Afreecatv
- Bilibili
- Twitch
- Chzzk
- PandaLive
- 抖音
- 小红书
- 淘宝直播

**支持视频上传平台**：

- 通过 OpenList 复制任务将共享录像目录的文件上传到百度、夸克等网盘
- Bilibili
- 抖音（页面自动化与 Java HTTP 两种方式）

**后续计划**：

- AI自动标题、封面生成
- AI自动精彩剪辑

## 2. 启动

采用docker部署，目前在Ubuntu上测试过，其他平台没有测试过。
服务分为三个：

- stream-move：整体的调度框架，包括下载、合并、视频上传
- stream-detect：独立部署的轻量 HTTP 识别服务，提供 RapidOCR ONNX 与游戏 YOLO ONNX 推理；代码位于同级独立项目 `stream-detect`
- OpenList 提供网盘传输服务，沿用 Compose 服务名 `alist` 和 `alist.server.*` 配置

`StreamerRecord` 不再包含 Paddle/FastDeploy/PicoDet 模型和识别容器。先单独启动
`stream-detect`，再把下面的 `ocr.server.*` 指向该服务；现有 Java 调用接口保持兼容。

### 1. 创建路径

```shell
mkdir -p /home/admin/stream/{download,config,logs,dump,account,thumbnail}
```

### 2. 创建项目参数 & 初始化配置文件

```shell
git clone https://github.com/walaiwalai/StreamMove.git
cd StreamMove

# 复制一些基本配置文件
cp init/config.properties /home/admin/stream/config/config.properties
cp init/init.json /home/admin/stream/config/init.json
```

填写config.properties：

```properties
# redis配置（根据自身的redis配置调整）
spring.redis.host=localhost
spring.redis.port=6379
spring.redis.password=123456
spring.redis.database=0

# mysql配置
spring.datasource.url=jdbc:mysql://localhost/stream_move?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai
spring.datasource.username=root
spring.datasource.password=123456

# 独立 stream-detect HTTP 服务
ocr.server.host=127.0.0.1
ocr.server.port=5000
ocr.server.token=xxx

# OpenList 网盘服务
alist.server.host=alist
alist.server.username=admin
alist.server.password=123456
alist.server.port=5244

# 企业微信的配置
wecom.corp.id=wwxx
wecom.agent.id=1000000
wecom.agent.secret=xx
wecom.event.token=xx
wecom.event.encoding-aes-key=xx
wecom.webhook.secret=xx
message.receive.secret=xxx

# 系统表示
system.env.flag=default

```

### 飞书多维表开播监控

该监控使用飞书自建应用的 `app_id` 和 `app_secret` 获取 `tenant_access_token`。在权限管理中开通**应用身份**的 `bitable:app` 多维表读写权限，并在目标多维表的“添加文档应用”中添加该应用、授予可编辑权限；若启用高级权限，还需允许它在“直播记录表”新增记录。仅开通用户身份权限不会授权该令牌。创建两个数据表：

- 主播表：文本字段 `主播名称`、文本或超链接字段 `直播地址`。
- 直播记录表：文本字段 `主播名称`、日期时间字段 `开始时间` 和 `结束时间`。

在 `/home/admin/stream/config/config.properties` 中添加：

```properties
feishu.app-id=cli_xxx
feishu.app-secret=xxx
```

在现有主播配置中新增一条记录，把 `room_url` 填为多维表链接（例如 `https://xxx.feishu.cn/base/basxxx`，知识库中的多维表也可用 `https://xxx.feishu.cn/wiki/xxx`）。现有 `MainWorker` 和状态机按 `roomCheckCron` 调用飞书表格 RoomChecker；Checker 从链接解析 Base token，按表名 `主播表`、`直播记录表` 查找表 ID，再用 `live.api.server.host` 和 `live.api.server.port` 的 `/stream_info` 接口检查主播表中的每个直播地址。字段名固定为上文所列。第一次检测到开播的时间作为开始时间；此前已开播的主播首次检测到下播后，须连续 5 次检查都未开播才写入记录，结束时间仍采用首次检测到下播的时间。复检期间重新开播会取消下播判定。时间精度受检查间隔影响。待写记录保存在 Redis 中，飞书写入失败后下次检查重试，不生成录像文件。未填写应用凭证时，监控自动跳过，不影响服务启动。

英雄联盟、无畏契约和广告蒙层识别统一使用 FFmpeg 内存 JPEG，不为 OCR
生成中间截图文件。英雄联盟保留 8 分钟粗锚点和 4 秒最小粒度的递归区间细化，
利用单局 K/D/A 单调不减特征减少随机取帧与 OCR 请求；无畏契约仍使用固定容量
内存队列和两个 OCR 消费线程。
广告遮挡仅在合成 `highlight.mp4` 时应用；`P01.mp4`、`P02.mp4` 等正常录制分片
只作为源素材读取，不会被遮挡或改写。

无畏契约高光只截取右上角击杀栏，每 4 秒生成一张内存 JPEG；单次 OCR
返回的文字框按纵向位置分组为多行，不再逐行截图或落盘。固定容量队列用于
FFmpeg 与两个 OCR 消费线程之间的背压，避免长录像占用无限内存。

填写init.json配置：

```json
{
  "roomCheckCron": "20 2/5 * * * ?",
  "fileCleanCron": "0 5/15 * * * ?",
  "webUploaderLoginCheckCron": "0 0 0/6 * * ?",
  "configRefreshCron": "0 0/30 * * * ?"
}
```

基础配置：

- **roomCheckCron**     必填，主播是否在线的检测corn表达式，最好不要太频繁
- **fileCleanCron**     必填，针对上传完的视频进行定时清理的cron表达式
- **webUploaderLoginCheckCron** 非必填，抖音、微信视频号和美团网页上传登录态主动检查与保活cron表达式，默认每6小时；旧配置名 `wechatVideoLoginCheckCron` 仍兼容
- **configRefreshCron** 必填，刷新从数据库刷新主播配置的cron表达式

录制twitch相关：

- **twitchAuthorization**：twitch的authorization（录制twitch直播最好有）

录制小红书相关：

- **xhsCookies**：小红书的cookies（录制小红书直播最好有）

录制youtube相关：

- **youtubeCookies**：youtube的cookies（录制youtube直播最好有）

录制淘宝直播相关：

- **taobaoCookies**：淘宝的cookies（录制taobaoCookies直播必须有）

录制Soop（原来的AfreecaTV）相关：

- **soopCookies**：Soop的cookies（录制Soop直播最好有）
- **soopUserName**：Soop的账号（录制Soop直播最好有，某些特殊直播必须有）
- **soopPassword**：Soop的密码（录制Soop直播最好有，某些特殊直播必须有）

上传B站（网页端）相关：

- **biliCookies**      B站网页端的cookies值

### 3. 数据库配置

执行init/init-sql.sql创建录播信息表， 字段解释

- name：主播名称
- room_url：直播间地址
- record_type：录制类型, vod为录像，living为直播
- template_title：视频标题模板，支持名称和时间占位符，如：【${name}直播回放】 ${time}
- upload_platforms：上传的平台名称（多平台","分割）
    - BILI_CLIENT：B站客户端上传
    - BILI_WEB：B站网页端上传
    - DOU_YIN：抖音页面自动化上传
    - DOU_YIN_WEB：抖音创作者中心网页链路上传（仅上传 `highlight.mp4`）
    - WECHAT_VIDEO_WEB：微信视频号助手网页链路上传（仅上传 `highlight.mp4`）
    - ALI_PAN: 阿里云盘上传
    - BAIDU_PAN: 百度云盘上传
    - QUARK_PAN: 夸克云盘上传
    - UC_PAN: UC云盘上传
- process_plugins：视频处理插件
    - LOL_HL_VOD_CUT_V2: 英雄联盟直播精彩自动剪辑（保留旧配置值）
    - VALORANT_HL_VOD_CUT: 无畏契约直播精彩自动剪辑
    - DELTA_HL_VOD_CUT: 三角洲行动直播精彩自动剪辑
    - DAMAKU_MERGE: Task 本地生成带弹幕的录播副本
- tags：视频标签，支持多个，用逗号隔开
- env：环境标识，默认default
- record_mode：按大小/时间录制视频，t表示时间，s表示大小，如t_3600表示单个录制视频时长1小时，s_4094表示单个录制视频大小4G

抖音网页链路上传（`DOU_YIN_WEB`）：

- 账号登录态文件为 `${sh.account-save.path}/douyin-cookies.json`，格式是 Playwright `storageState` JSON，不是单独复制出来的 Cookie 请求头。
- 首次部署会把旧 JSON 一次性迁移到服务器固定浏览器目录 `${sh.account-save.path}/douyin-browser-profile`。之后登录态以该目录为主，并持续回写 `douyin-cookies.json` 作为备份。
- 登录失效时，服务器会把抖音创作者中心实际生成的二维码单独发送到企业微信，并等待最多 10 分钟；扫码成功后自动更新服务器登录态并继续上传。登录态有效时不会重复要求扫码。
- 上传器只处理录制目录下精彩剪辑生成的 `highlight.mp4`，封面固定使用该视频的第一帧截图，不读取 `cover_file_path` 或 `work-thumbnail.jpg`。
- Java 负责 AWS4 签名、视频分片和封面文件字节传输；无界面浏览器承载创作者中心安全脚本，以及与浏览器会话绑定的 VOD/ImageX 小型控制面请求和最终 `create_v2` 提交。这里没有页面点击自动化，但并非完全脱离浏览器。
- 作品按本次抓包确认的参数公开发布。标题来自 `template_title`（创作者中心限制 30 字），描述来自 `desc`，话题来自 `tags`；描述和话题合计按页面限制控制在 1000 字以内。
- 相同视频再次提交时，抖音可能返回 `517 / 视频已发布`；上传器将其作为幂等成功处理，避免反复重试。该网页协议不是抖音开放平台的稳定公开 API，网页升级后可能需要重新抓包适配。

微信视频号网页链路上传（`WECHAT_VIDEO_WEB`）：

- 账号登录态文件为 `${sh.account-save.path}/wechat-video-cookies.json`，格式是 Playwright `storageState` JSON。旧 JSON 首次迁移到 `${sh.account-save.path}/wechat-video-browser-profile` 后，登录态由服务器固定浏览器目录持续保存。
- 登录失效时，服务器会单独发送官网二维码并等待扫码，成功后自动更新登录态；有效时不会重复扫码。
- 上传器只处理录制目录下的 `highlight.mp4`；封面固定从该视频第一帧生成 JPEG，不读取 `cover_file_path` 或默认缩略图。
- Java/OkHttp 按创作者中心当前协议执行 8 MiB 分片、视频和首帧封面上传；无界面浏览器只维持登录与创作者中心安全上下文，并提交定位、裁剪、预检查和发布等小型控制请求。
- 作品按抓包确认的默认新建作品链路公开发布。`template_title` 映射到 `objectDesc.mpTitle`，`desc` 映射到描述，`tags` 同时映射到描述中的 `#话题`、顶层 `topics` 和 `finderTopicInfo`。默认位置使用创作者中心定位接口返回值。
- 本地上传完成标识使用本次请求的 `clientid`，因为创作者中心前端只根据 `errCode == 0` 判断发表成功，并不依赖返回作品 ID。该网页协议不是微信开放平台的稳定公开 API，页面升级后可能需要重新抓包适配。

美团网页链路上传（`MEI_TUAN_VIDEO`）：

- 旧 `${sh.account-save.path}/meituan-cookies.json` 会一次性迁移到服务器固定浏览器目录 `${sh.account-save.path}/meituan-browser-profile`，后续访问和登录态刷新都使用该目录。
- 当前实际抓取到的美团创作者官方登录页只有手机号和短信验证码，没有二维码。登录失效时系统会发送明确告警；需要用桌面的 Cookies 维护工具完成短信登录，再把 `meituan-cookies.json` 更新到服务器。系统不会把整个登录页截图冒充二维码。
- 抖音、微信视频号和美团是否启用，会由 `webUploaderLoginCheckCron` 定时检查；未配置到任何主播的平台会自动跳过，并与实际上传共用平台信号量，避免同时打开同一浏览器目录。

### 4. OpenList 配置

使用 Compose 锁定的官方 OpenList v4.2.10。将本地存储挂载为 `/本地存储`，根目录指向 StreamMove 的 `sh.video-save.path`。两个容器必须能读到同一份录像。应用账号需要源目录读取、复制、目标目录写入、刷新列表和查询自身任务权限。启用后缀修改时还要有重命名权限。

目标网盘挂载路径如下。

- 百度云盘：/百度网盘
- 阿里云盘：/阿里云盘
- 夸克云盘：/夸克云盘
- UC网盘：/UC网盘
- 天翼云盘：/天翼云盘

#### 查看上传进度

在运行日志中搜索 `OpenList upload` 查看实时进度。每个文件单独提交，约每 10 秒查询一次任务。`POST /api/sys/statusInfo` 的上传列表只显示当前投稿平台和录像目录。

- 夸克的 `preparing` 包含计算哈希。进入 `uploading` 后，`confirmedBytes` 和 `confirmedParts` 是依据当前版本本地源的驱动进度换算的已确认分片字节和占比。连续两次采样都在上传时，`speed=5.5M/s` 表示这段时间平均每秒确认 5.5 MiB。期间没有新分片确认会显示 `0.0M/s`，重试或进度回退时不显示速度。
- 百度的 `taskProgress` 是驱动上报的本轮分片与提交步骤进度，不能推算已上传字节。排队、重试、收尾和刷新核验单独标明阶段。
- 任务成功后强制刷新网盘目录，同名文件大小与本地一致才记录 `stage=verified progress=100%`。已存在的同名同大小文件可复用，同名异大小文件不覆盖。该检查不比对文件哈希。
- 升级网关时核对[复制接口](https://openlistteam.github.io/docs/guide/api/fs.html)、[任务接口](https://openlistteam.github.io/docs/guide/api/task.html)、[夸克进度](https://github.com/OpenListTeam/OpenList/blob/v4.2.10/drivers/quark_uc/driver.go)和[百度进度](https://github.com/OpenListTeam/OpenList/blob/v4.2.10/drivers/baidu_netdisk/driver.go)，用临时文件复核任务名称、状态码和进度口径。

### 5. 本地编译

```shell
# 没有maven安装以下：apt install maven
mvn package

# 创建镜像（比较耗时）
docker build -t stream-base:latest -f Dockerfile-base .
docker build -t stream-move:latest -f Dockerfile .

# 启动docker
docker-compose up -d
```

## 参考项目：

https://github.com/ZhangMingZhao1/StreamerHelper

https://github.com/ihmily/DouyinLiveRecorder

https://github.com/AsaChiri/DDRecorder

https://github.com/KLordy/auto_publish_videos

https://github.com/dreammis/social-auto-upload
