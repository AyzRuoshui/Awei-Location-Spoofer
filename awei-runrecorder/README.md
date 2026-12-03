# AweiRunRecorder · 阿伟运动基线采集

独立 App：**无 Root 手机**采集真实运动定位与传感器数据（真人基线），供满血版
AweiSpoofer 的「真人基线回放」功能消费。自满血版 1.1.42 运动录制能力剥离。

## 与满血版的关系

| | 满血版（awei-spoofer） | 本 App（awei-runrecorder） |
|---|---|---|
| 用途 | 位置/摄像头/传感器伪装（需 Root+LSPosed） | 采集真人基线数据（无 Root） |
| 数据格式 | `runrec_*.jsonl.gz`（1.1.42 定稿） | **完全一致** |
| 采集规格 | GPS 三源 + 传感器 7 路 | **完全一致** |
| 校验 | 无独立校验 | 内置与回放引擎**同源解析器**当场校验 |
| 上传 | POST /upload_rec | **同一端点** |

录制规格（与满血版逐项一致，保证基线可比）：
- GPS：`gps` 500ms 主源 + `network` 2s + `fused` 1s（若可用）
- 传感器：加速度/重力/线性加速度/陀螺仪 50Hz；磁场 10Hz；步频检测/计步器事件型
- 落盘：`records/runrec_yyyyMMdd_HHmmss.jsonl.gz`（gzip JSONL，每行一个 JSON）
- 上传：`http://<your-host>:<port>/upload_rec`（成功落 `.uploaded` 标记，失败可重试不丢数据）

## 使用流程

1. 装好 App，首次点「开始录制」按提示授予定位/通知/活动识别权限
2. 贴身佩戴手机（建议臂包/腰包，跑步姿态），点「开始录制」，锁屏开跑
3. 跑完点「停止录制」（通知栏也可停），会话列表点「校验」确认文件可被回放引擎解析
4. 联网点「上传到服务器」——数据落到服务器 `/opt/download/rec/`，满血版即可装配

## 基线录制建议（来自真人实跑经验）

- 配速与目标配速一致（如目标 12.5km/h → 按 4'48"~5'00"/km 配速实录），回放 factor=1.0 原速
- 时长 ≥5 分钟 / 距离 ≥1km（圈回放单圈数据足够）
- 全程连贯跑动，避免长停（头尾静止帧会被回放引擎自动裁剪）

## 工程

- `applicationId`: `com.awei.runrecorder`（可与满血版/免Root版并存）
- `namespace`: `com.awei.runrecorder`
- 构建：`powershell -NoProfile -ExecutionPolicy Bypass -File _tmp\build_recorder.ps1`
  （加 `-Publish` 一键构建+scp 推送 `/opt/download/` + 本地留存）
- 签名：与 awei 系全部 App 共用 `G:\tools\keystore\release.jks`

## 源码结构

```
app/src/main/java/com/awei/runrecorder/
├── App.kt                     # Application：崩溃日志 + SpLogger
├── data/SpLogger.kt           # 运行日志（noroot 工程同源移植）
├── rec/RunRecorderService.kt  # 录制前台服务（满血版 1.1.42 同源剥离）
├── rec/RecValidator.kt        # 回放同源校验器（ReplayData.load 同源移植）
├── ui/MainActivity.kt         # 单页 UI：录制控制 + 会话列表 + 日志
└── util/RecUploader.kt        # 上传器（满血版 RecUploader 同源剥离）
```
