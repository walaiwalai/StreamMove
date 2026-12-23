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

### 2. 配置运行环境

```shell
git clone https://github.com/walaiwalai/StreamMove.git
cd StreamMove
umask 077
```

只在对应机器上执行下列一组命令，再填写实际值。两端使用同一 Redis 库。环境文件保存在仓库外，权限为 `600`，不要提交凭据。

**Driver**

```shell
cp init/driver.env.example /home/admin/stream/driver.env
cp init/init.json /home/admin/stream/config/init.json
```

**Task**

```shell
cp init/task.env.example /home/admin/stream/task.env
export STREAMMOVE_ENV_FILE=/home/admin/stream/task.env
```

Compose 的 `env_file` 默认指向 `/home/admin/stream/driver.env`。Task 或自定义路径部署要在调用 Compose 或部署脚本的环境里设置 `STREAMMOVE_ENV_FILE`，每次操作使用同一路径。文件内的 `STREAMMOVE_MODE` 决定角色，省略时默认为 Driver。Task 无需 MySQL 和 `init.json`。

| 配置声明 | 部署示例 | 用途 |
|---|---|---|
| [application.properties](sh-start/src/main/resources/application.properties) | 两份示例的公共部分 | Redis、OpenList、企业微信通知和 OSS |
| [application-driver.properties](sh-start/src/main/resources/application-driver.properties) | [driver.env.example](init/driver.env.example) | MySQL、业务环境、直播 API 和录制账号 |
| [application-task.properties](sh-start/src/main/resources/application-task.properties) | [task.env.example](init/task.env.example) | OCR、语音识别、多模态模型、封面人像和下载节点 |

Spring 启动时解析 `${变量名:默认值}`。要使用默认值请省略该变量，显式空值会覆盖默认值。直接运行 JAR 时由启动进程提供环境变量。含 `$`、空格或 `#` 的值建议使用 Compose 的单引号语法。避免将展开后的 Compose 配置输出到日志。

升级时先对照上表将旧 `config.properties` 的值迁移到角色环境文件，移除 JVM 参数 `-Dstreammove.config`，将旧文件留在挂载目录外供回退。环境文件改动后须用部署入口重建应用容器，单纯重启不会更新环境变量。修改包内配置需重建镜像。

Driver 交付整场录像和 B 站投稿共用同一账号。优先使用主播的 `certainBiliCookies`，未设置时使用当前环境的 `biliCookies`。同一分 P 上传一次，只有配置了 `BILI_WEB` 才提交稿件。Task 仅接收下载地址和临时授权。

Task 直接将 `P01.mp4`、`P02.mp4` 和弹幕写入 `download/<主播名>/<录制时间>/`。下载中的文件带 `.part` 后缀，重启后可续传。场次的 `fileStatus.json` 保存任务、插件和各平台的进度。全部素材校验通过后才开始本地处理，重复交付会复用已有进度。升级前请先让旧版 Task 完成在途任务。

精剪标题最多改写一次。优先选用有吸引力且事实可靠的标题，改写没有改善时保留通过事实核验的普通文案。没有合格文案时，Task 使用入选片段的战果或片段类型生成标题，继续合成和投稿。模型调用失败或响应协议异常时保留进度供重试。

精剪生成 `highlight.mp4` 并保存插件进度后，或初筛、精剪确认没有精彩片段并写入 `NO_HIGHLIGHT` 后，Task 立即清理下载的原片、弹幕源文件和 `.highlight-work`。保留带弹幕副本、成片和进度记录。加工异常时保留素材供重试，投稿失败时只重试未完成的平台。任务结束后，媒体按场次目录创建时间满 24 小时清理，`fileStatus.json` 从最后写入起保留 24 小时用于去重。

Driver 交付弹幕及 Task 使用云端 ASR 时需要 OSS。使用 Whisper 时设置 `ASR_PROVIDER=whisper` 和 `ASR_WHISPER_URL`，可省略阿里云参数。使用阿里云时设置 `ASR_PROVIDER=aliyun`、`ASR_ALIYUN_API_KEY` 和 OSS 参数。精彩审核和选图需要 `LLM_API_KEY`、`LLM_BASE_URL` 和 `LLM_MODEL_NAME`。人像分割地址 `PERSON_MASK_URL` 可选。

英雄联盟、无畏契约和广告蒙层识别统一使用 FFmpeg 内存 JPEG，不为 OCR
生成中间截图文件。英雄联盟精剪前，每个分 P 均匀抽取 10 帧，只检测战场单位。
所有分 P 抽样均成功且都没有英雄或小兵时，跳过本场精剪。任一帧命中、抽样失败、
分 P 不足 10 秒或已有精扫进度时，按原来的 4 秒时间桶扫描整场。短暂切换游戏可能落在抽样间隔内。
广告遮挡仅在合成 `highlight.mp4` 时应用；`P01.mp4`、`P02.mp4` 等正常录制分片
只作为源素材读取，不会被遮挡或改写。

无畏契约高光只截取右上角击杀栏，每 4 秒生成一张内存 JPEG；单次 OCR
返回的文字框按纵向位置分组为多行，不再逐行截图或落盘。固定容量队列用于
FFmpeg 与两个 OCR 消费线程之间的背压，避免长录像占用无限内存。

仅 Driver 需要填写 `init.json`。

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
