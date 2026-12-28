# 焦点触控笔助手 v1.6.8（OS 4.0.7.0+ & 后台耗电修复版）

基于社区 MIT 开源发布包 **焦点触控笔助手 v1.6** 修改构建，针对 **小米平板 7S Pro 12.5（`25053RP5CC` / `violin`）+ 小米焦点触控笔 Pro** 在 **Android 17 / HyperOS OS 4.0.7.0+** 上的兼容问题与原版隐藏耗电 Bug 进行了全面修复。

> **免责声明**：本工具为社区实测缓解方案，非小米或联咏官方软件，不修改系统分区或触控芯片固件。使用“离屏修复”需要设备具备 root 权限；系统更新或手写笔固件升级前，请务必先点“停止修复”恢复原厂状态。完整风险说明见 [文档/06_来源与免责声明.md](文档/06_来源与免责声明.md)。

---

## 本次修复内容

### v1.6.8（`stylusfixd` version=7 + 后台轮询/录屏导出/测试提醒修复）

- **修复离屏修复页退后台仍每 1.3 秒拉起 `su` 查状态**（`FixActivity.java`）：改为仅在页面可见时轮询（`onPause` 立即暂停、`onResume` 恢复），消除后台多余的 `su` 进程与 CPU 占用。
- **修复开启离屏修复时进“测试记录”无提示且录到空内核日志**（`MainActivity.java`）：进入模块一时自动检测守护进程状态，若修复正在生效则在顶部醒目提醒用户先停止修复再复现原厂问题。
- **修复 `stylusfixd.c`（`version=7`）悬空拦截态两处细节**：
  - `ST_ENTRY_WAIT` 严格要求 `ABS_DISTANCE == 0` 才放行落笔，杜绝纯悬空（`d=1`）下的单帧高压毛刺误点；
  - `ST_ENTRY_WAIT` 与 `ST_GHOST_LOCK` 合成悬停帧时透传非触摸按键（如焦点触控笔 Pro 笔身侧键 `BTN_STYLUS` / `BTN_STYLUS2`），不再吞侧键。
- **停止记录与诊断报告导出改为异步执行**（`MainActivity.java`）：停录 `getevent`、解析 `session.jsonl` 生成 TXT 与导出下载目录全部移至后台线程，长时间录制停止时不再卡顿主线程。

### v1.6.7（支持横竖屏自由旋转与竖屏自适应布局）

- **解除强制横屏锁定**：将 `HomeActivity`、`MainActivity`、`FixActivity` 的屏幕方向由 `sensorLandscape` 改为 `fullUser`，自动跟随平板旋转方向（同时尊重系统方向锁定开关）。
- **竖屏自适应排版**：
  - 首页模块卡片在竖屏下自动切换为上下堆叠布局，避免双列文字被截断；
  - 离屏修复页的参数标签与 `-10 / -1 / 数值 / +1 / +10` 控件在竖屏自动折行排布，防止拥挤；
  - 测试画布引导提示改为 `StaticLayout` 自动换行，并优化底部按钮宽度比例，横竖屏均完整显示。

### v1.6.6（参数精准调节体验升级）

- **支持点击数字直接键盘输入精确值**：离屏修复页三个参数的蓝色数字改为可点击胶囊（`✎`），点一下即可直接输入目标整数（自动校验合法范围）。
- **新增 `-10` / `-1` / `+1` / `+10` 微调按钮**：不再需要费劲拖动 8191 档超细滑块，粗调拖滑块、精调点按钮或直接输数字，三者实时联动。

### v1.6.5（`stylusfixd` version=6 + App 端稳定性修复）

- **彻底根治守护进程 PID 竞态与脱管（`EVIOCGRAB failed: Device or resource busy`）**：
  - `stylusfixd.c` 改为在 `EVIOCGRAB` 与虚拟设备创建**全部成功后**才写入 `stylusfixd.pid` 与 `status.txt`，并发启动失败时绝不覆盖或误删已运行实例的 PID 文件；
  - `--stop` 与 `--status` 新增 `/proc` 全进程扫描兜底，即使历史遗留导致 `stylusfixd.pid` 丢失也能一键精准停止脱管守护进程，无需重启平板。
- **修复点“确定并应用 / 停止修复”后立刻退出页面导致重启被掐断**：`FixActivity.java` 改用应用级单线程执行器，离开页面后后台切换命令仍会完整执行并保存开关状态。
- **修复模块一 `RawInputCapture.java` 输入节点选取**：优先精确匹配 `NVTCapacitivePenP81c` 且优先选择编号更低的真实硬件节点，避免误录到 `M80p` 或虚拟节点。

### v1.6.4（`stylusfixd` version=5）

- **全状态同步焦点触控笔 Pro 笔身旋转角（`ABS_BRAKE`）**：在 `ST_ENTRY_WAIT`、`ST_GHOST_LOCK` 悬停移动、离屏截断悬停抬笔、合成重新落笔及 `SYN_DROPPED` 恢复路径中全部同步最新 `ABS_BRAKE`（仅在设备支持该轴时上报），绘画软件旋转笔刷在悬停/起笔/截断瞬间不再出现角度停滞或跳变。

### v1.6.3（`stylusfixd` version=4 + App 端修复）

1. **修复原版“模块一：测试记录”遗留僵尸 root `getevent` 进程导致严重掉电（核心耗电修复）**
   - 原版 `RawInputCapture.java` 用 `su -c "exec getevent -lt ..."` 启动 root 权限进程，停止时却用普通 App 权限调用 `process.destroy()`（因 `EPERM` 无法杀掉 root 进程）。当虚拟笔节点重建/销毁后，孤儿 `getevent` 会陷入 100% CPU 死循环空转（实测 4 个残留进程占满 167% CPU，息屏半小时掉电 2%）。
   - 现改为写入精确 PID 文件并通过 `su` 校验 `/proc/<pid>/comm` 后彻底终止 `getevent`；同时在“离屏修复”点击应用/停止时也会自动清理历史残留的 `getevent -lt /dev/input/event*` 僵尸进程。
2. **优化守护进程空闲功耗与零写盘**
   - `stylusfixd.c` 改为仅在计数或状态变化时才写 `status.txt`，空闲时完全不写盘且延长 `poll` 阻塞周期，进一步降低亮屏待机唤醒。
3. **补全竖屏边缘手势保护与 `SYN_DROPPED` 异常恢复**
   - 边缘放行从仅检查 `ABS_X` 扩展为同时检查 `ABS_X` 与 `ABS_Y` 边缘带，兼顾横屏与竖屏系统手势；
   - 增加 `EV_SYN / SYN_DROPPED` 处理，极端高负载丢帧时自动从内核重同步轴与按键状态并复位状态机。

### v1.6-os407fix（`stylusfixd` version=3，已包含在 v1.6.1 中）

1. **修复虚拟笔被误认成手指（第三方笔记落笔变划屏、测试画板无法写字）**
   - `OS4.0.7.0+` 开启了完整的手写笔悬停上报（`BTN_DIGI DOWN` 先于 `BTN_TOUCH DOWN` 到达）。原版 `ST_IDLE` 丢弃所有悬停帧导致丢失 `BTN_DIGI`，Android `InputReader` 将虚拟笔降级为 `TOOL_TYPE_FINGER`。
   - 现改为在 `ST_IDLE` 正常转发悬停帧，并在落笔/重落笔路径确保 `BTN_DIGI=1` 同步，完整保留原生悬停光标。
2. **修复正常帧漏发 `EV_SYN / SYN_REPORT`（书写异常、笔画粘连）**
   - 在 `forward_frame()` 末尾统一补发 `EV_SYN / SYN_REPORT`。
3. **增强纯隔空误触发拦截与悬停抬笔体验**
   - 新增 `ST_ENTRY_WAIT` 状态过滤“起始即离屏且低压”的纯隔空幽灵线；截断尾笔时发送干净的悬停抬笔帧（保留真实坐标与 `BTN_DIGI=1`）。
4. **完善虚拟设备属性克隆**
   - 通过 `EVIOCGPHYS` / `UI_SET_PHYS` 复制设备物理路径（`Location: input/pen_p81c`），通过 `EVIOCGKEY` 初始化 `BTN_DIGI` 状态并清零轴初始值。

---

## 安装与使用

1. 下载并安装 [APP/焦点触控笔助手_v1.6.8_OS407修复版.apk](APP/焦点触控笔助手_v1.6.8_OS407修复版.apk)（若已安装本仓库 v1.6 修复版可直接覆盖升级，无需重新授 Root；若为原版 v1.6 因调试签名不同需先卸载旧版再安装）。
2. 在 **KernelSU / Magisk / APatch** 中为“焦点触控笔助手”授予 root 权限。
3. 打开 **离屏修复**，确认三个滑块参数后点击 **确定并应用**（会自动清理旧僵尸 `getevent` 并启动 `version=7` 守护进程）；点击 **停止修复** 随时恢复原厂。

校验信息见 [APP/SHA256.txt](APP/SHA256.txt)。

---

## 目录说明

- `APP/`：已签名打包的 `v1.6.8` 修复版 APK 与 SHA-256 校验文件
- `源码/native/stylusfixd.c`：修复后的原生 C 守护进程源码（`version=7`）
- `源码/app/`：Android 控制与记录端完整源码（含 `RawInputCapture.java` 耗电修复）及预编译 `libstylusfix.so`
- `源码/tools/`：Python 离线数据分析脚本
- `文档/`：原版 v1.6 用户说明、技术分析、实测证据与免责声明
- `截图/`、`TXT报告样例/`：界面截图与诊断报告格式样例

## 开源许可

本项目沿用原项目 **MIT License**，详见 [LICENSE](LICENSE)。
