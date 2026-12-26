# 在 OriginOS 7 真机上确认/补齐锚点

本模块刻意不引用任何 `com.android.systemui.*` 的类名（唯一的可选 hook 用 `findClassIfExists`，找不到就跳过）。所以「适配」不是改类名，而是用探测日志回答四个问题：

1. 通知行是否被识别到（`rows > 0`，`probe row ...`）？
2. 大时钟是否找到（`clock=` 不是 `none`）？
3. 通知栏打开后是否认为已展开（`alpha > 0.85`）？
4. 时钟右侧放得下图标吗（`cap > 0`）？

## 步骤

1. 安装 APK，在 LSPosed 中只勾选「系统界面」，重启 SystemUI。
2. 设置页打开「探测模式」。
3. 打开通知栏并停在完全展开状态（等 3 秒以上），让后台 5 秒一次的探测写入日志。
4. 看日志：

   ```bash
   adb logcat -s OriginDock:V
   # 或直接看 LSPosed 日志页面
   ```

   应能看到：

   ```
   OriginDock 0.2.8 loading in com.android.systemui
   OriginDock started 0.2.8
   OriginDock probe roots=N rows=N clock=... id=... WxH alpha=1.00 cap=N active=true slots=... opened=... err=none
   OriginDock probe row <行类名> id=<资源名> <宽>x<高>
   OriginDock probe view <类名> id=<资源名> textSize=... WxH alpha=...
   ```

5. 收好日志，对照下表处理。设置页关闭探测模式后日志即停止。

## 判断表

| 现象 | 说明 | 处理 |
| --- | --- | --- |
| 没有 `probe` 行 | tick 没跑 | 确认模块作用域包含系统界面、SystemUI 已重启；`state()` 的 `rows/clock` 是否一直是 0。 |
| `roots=0` | 窗口 hook 未触发 | 确认系统版本是否真的走了 `ViewRootImpl.setView`；可增加 `ViewRootImpl.performTraversals` 兜底，或在 `DockHook.hookWindows` 里 hook `ViewRootImpl` 的构造器拿 `mView`。 |
| `rows=0` | 通知行类不匹配，或 `SbnAccessor` 链表没解出 `StatusBarNotification` | 用 jadx 打开 SystemUI APK，找通知列表里行的类（`ExpandableNotificationRow` 一类）。若行类名不含 `Notif/Notification/Row`，扩 `Dock.looksLikeRow`；若 SBN 访问器不是 `getSbn/mSbn/getEntry/mEntry`，扩 `SbnAccessor` 的名字表。 |
| `rows>0` 但没有 `probe row` | 行类的 SBN 读到了但类名不在前 6 个去重里，或行没在视图树里 | 看 `rows` 数是否合理；不行就把探测的 `rowClasses` 去重放宽到更多。 |
| `clock=none` | 大时钟既不是 `HH:MM` 文本，也不带 clock id | 用 `uiautomator dump` 找大时钟节点：若是 `TextView`，确认文本形态（是否带日期/秒），必要时扩 `Dock.TIME_TEXT`；若是自定义 View，给 `id` 或类名加 `clock` 关键字判断，并把最小尺寸放宽。 |
| `clock` 找错（例如找到状态栏小钟或日期） | 文本匹配太宽 | 提高字号下限（当前 20dp），或在 `findClock` 里排除状态栏高度区域。 |
| `alpha` 远低于 1 | 时钟被父容器/动画隐藏 | 打开通知栏完全展开再取日志；若始终很低，说明时钟不是通过 alpha 显示，改用 `isShown()` 或 `getGlobalVisibleRect` 判断可见。 |
| `cap=0` 或 `room` 为负 | 大时钟居中/太宽，右侧无空间 | 在 `DockBar.measureNow` 里改为在时钟下方或右侧另找锚点；也可缩小 `dp(12)/dp(10)` 边距，但根本上要看 OriginOS 的时钟实际位置。 |
| 图标出现但行不隐藏 | `Rules.target` 没命中，或 summary 的 group 判断挡住 | 用 `adb shell dumpsys notification --noredact` 找该通知的 pkg/id/channel/flags；把 channel/id 加进 `Rules.java` 并补 `tests/RulesTest.java`。 |
| 图标点不开/点不开两次 | `opened` 的判定或行隐藏未恢复 | 看 `state()` 的 `slots/opened`；确认点击事件没有被子 View 拦截（`DockBar.icon` 里 ImageView 可点击）。 |
| 关闭通知栏后行仍隐藏 | `wasOpen && !open` 没触发或没有 tick | 确认 `clock` 在关闭后 `alpha` 降到 0.85 以下（logcat 可临时加日志）；可选 hook `ShadeExpansionStateManager` 失败不影响兜底。 |

## 和 NotifDock / K40 开发包的锚点对照

| 原实现 | OriginDock 的位置 | 备注 |
| --- | --- | --- |
| Hook `ShadeListBuilder.filterNotifs` | 不 hook，`Dock.step()` 轮询视图树并用 `Rules.target` 判定 | 原实现能改写过滤链；这里只隐藏行，不改 SystemUI 内部状态 |
| `takes()` / `groupsWithChildren` | `Dock.classify()` 的 summary 特判 | 组内全部子行都被选中时才隐藏 summary |
| `NotificationEntry.getSbn()` | `SbnAccessor` 反射链 | 兼容接口返回类型（运行时再解析） |
| `ShadeExpansionStateManager.onPanelExpansionChanged` | 可选 hook（`DockHook.hookShade`），主要靠大时钟 alpha 兜底 | 失败不致命 |
| `ShadeHeaderController` / `big_time` / 时钟父容器 | `Dock.findClock` 的文本/id 发现 + `clock.getRootView()` 定位 | 无硬编码 id |
| `DockBar` 直接加到 header | 加到窗口根（DecorView）的最后一个子 View | `onPreDraw` 逐帧跟随时钟坐标、缩放、透明度 |
| `Rules`（ColorOS ids） | 保留 ColorOS 的 10004/10005，另加 vivo/`android` 的 channel 规则 | 默认目标仍是 USB 与 LSPosed |
| 签名权限 + 有序广播 | 同名协议（包名换成 `io.github.tom123do.origindock`） | 设置页与模块进程各存一份 prefs |

## 收尾

改完规则后运行 `build.ps1`（默认会先跑 `RulesTest`），再安装验证。更新 Module 后需要重启系统界面；若长时间未重启而行为异常，先停用模块、重启 SystemUI，再考虑重新启用。
