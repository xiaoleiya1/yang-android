# YANG 安卓被控端

纯被控端：通知、来电、短信同步到 iPhone，屏幕共享与 ADB 控制由
iPhone 发起。包名 `com.yang.controller`（沿用合并版，保证覆盖安装），
纯 Java、程序化 UI，依赖仅 libadb + Conscrypt（ADB 配对）。

## 结构

- `MainActivity` — 设置界面（全 App 只有两个界面：它和被控悬浮窗）：
  状态（在线 / 配对 / 通知同步 / 推送模式 / 备份 / 被控状态）、ADB（无线调试 / 配对 / 连接 / 免弹窗投屏，通知栏
  配对、重新连接、关闭）、权限逐项结果、版本与检查更新。
  只需要一个 ADB：配对后其余权限（通知监听、无障碍、悬浮窗、
  电池、安装、系统设置、电话短信、位置、相机、麦克风、通知）
  全部经 ADB 静默自动授予并回读验证，全程无任何弹窗界面，
  状态页只显示结果；自启动 / 后台弹出 / 风控解除为荣耀手动项，
  只显示状态、点按直达系统页。通知不在本机留列表。
  推送模式（自动 / 仅软件 / 仅 Bark）与备份（存储目标 / 已备份 /
  队列）为只读状态：模式在服务器 / iPhone 设置，本机读服务器配置
  接口（android config / settings / capsule，如有下发）镜像显示，
  未下发时显示最近一次推送的实际通道（/api/push/send 应答）；
  备份读 `/api/drive/backup/status`（安卓 token 读本机条目）。
  两者都不在本机提供编辑入口，不加控制功能。
- `Ui` — 设计令牌：蓝绿黄液态玻璃（白底淡蓝绿黄渐变、半透明
  玻璃卡片、无阴影）、跟随系统深色，与 iOS 一致。
- `UpdateChecker` — 启动静默查更新（版本行提示），点按下载安装；
  通道 `/api/update/android-controller`，文件名沿用 YangController.apk。
- `controlled/` — 被控核心：通知监听转发、来电/短信、图标同步、
  屏幕共享待命（中继 + 局域网直连）、ADB 模式（通知栏配对、免弹窗
  共享、ADB 注入控制）、软件配对（未配对/失效时自动请求四位码，
  行内小字显示，过期自动刷新，在 iPhone 远程点 + 输入；与 ADB
  配对状态相互独立）、权限自动
  授予（PermissionAutoGrant）、被控悬浮窗（OverlayStatus：被控时
  显示谁在控制/干什么/开始时间/时长，可拖动，非被控隐藏）、
  远程配置。配对 token 存 `yang` preferences。

## 离线语音模型（按需下载）
模型不进安装包：输入法内「设置」页二选一下载到
`filesDir/voice_models/`，主页输入法卡显示状态。
- SenseVoiceSmall INT8 约 230 MB：准确率最高，中英日韩粤，
  非流式带标点；官方 SHA-256 强制校验。
- Zipformer Small CTC 中文 INT8 约 27 MB：流式边说边出字；
  首次下载记录大小+SHA-256 清单，之后校验比对清单。
下载前查可用空间（模型×1.15+50 MB），逐文件 .part 落盘、
校验通过才改名，可取消/校验/删除/切换。未下载时语音键
走系统 SpeechRecognizer 兜底并如实标注。推理运行时
（sherpa-onnx AAR/.so）接入点在
`ime/VoiceModelManager.RUNTIME_LINKED`，未接入前不假装
离线识别。

## 6.2 (602)
- 输入法按微信输入法截图重做：浅灰底白键灰侧键；默认九宫格
  T9（数字串匹配拼音词典、拼写筛选、左列标点、右列删除/
  重输/表情、底行符号/123/空格/中英/换行），键盘选择可切
  九宫格/26键/英文并持久化。
- 左上展开 4x2 大卡功能面板；圆形工具栏默认只显示展开+Y+
  语音+表情+剪贴板+收起，定制工具栏可勾选增减并持久化。
- 长按空格（麦克风图标）语音录音、松手结束上屏，短按空格/
  选首候选。
- 修“键盘输入不了”：拼音/T9 缓冲改为内部状态（不再依赖
  composing 区）、上屏校验 commitText 返回值并按键事件兜底、
  输入视图原地刷新不再整页重建丢监听、切输入框清残留缓冲。
- 修语音：查 RECORD_AUDIO 运行时权限、Manifest 加
  RecognitionService queries（Android 11+ 可见性）、每次新建
  识别器并在结果/错误后销毁、错误码中文提示；离线引擎仍
  未接入，系统语音兜底如实标注。

## 6.1 (601)
- 离线语音模型下载管理（见上节）：SenseVoiceSmall INT8
  约 230 MB 高质量 / Zipformer 约 27 MB 极速二选一，
  按需下载不塞包、SHA-256 校验、未下载系统语音兜底。
- 含 6.0：地球（状态球）卡顿优化、去顶部 YANG 标题、
  按钮实时状态美化、去 6 位码只四位配对码低调显示、
  实时状态框、智能配对步骤、输入法（拼音/表情/剪贴板/
  常用语/手写/语音/单手悬浮/专属跳转）。

## 构建

GitHub Actions（`.github/workflows/build.yml`）：JDK 17 + Gradle 8.7，
用 secret `YANG_DEBUG_KEYSTORE_B64` 恢复签名（固定钥匙，保证覆盖
安装），`assembleDebug`，产物 artifact `YangController-apk`。
本地：`gradle assembleDebug`（compileSdk 34 / minSdk 26 / Java 17）。

## 5.0 (500)
- 首页动态液态玻璃球/环形实时状态 + 权限红绿圆点（点红直达/一键授权）、局域网 IP/客户端、流量远程中继、当前控制通道、屏幕状态实时显示；诊断卡（通道/唤醒/权限/码率，可复制）。
- 熄屏唤醒：WakeLock(ACQUIRE_CAUSES_WAKEUP) → ADB keyevent 224 → 仍熄屏才 26 → turn-screen-on 窗；远程连接/会话/输入/智能体指令自动唤醒并保持亮屏，锁屏走原解锁流程；Doze 健康闹钟保活。
- 通道自动切换：局域网走 ADB 控制，非局域网走 relay 中继画面 + 无障碍操作（无障碍不可用时 ADB 兜底），首页/悬浮小字/诊断显示当前通道。
- ADB 开启/连接后自动授予无障碍等全部可授权限；云端 config 可下发 permission_grant_requested_at/auto_grant 触发白名单授权。
- 被控提示改左上角透明小字（不可触摸，不挡点击）；投屏码率/帧间隔按丢帧、编码耗时、帧大小自适应。
- 智能体新增 wake / diagnostics / list_apps（全部软件）/ get_config；open_app 可按软件名打开并验证到前台。纯被控不变。
