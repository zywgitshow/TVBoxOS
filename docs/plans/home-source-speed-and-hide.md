# 首页数据源：测速排序、隐藏失效站、加载兜底切换

状态：第一部分（测速 / 排序 / 隐藏）与第二部分（首页无结果自动换站）均已实现。

## 1. 问题

- 首页只按 `HawkConfig.HOME_API` 里选中的站加载，失败或超时都**不换站**；现有 6 秒兜底只把 loading 收掉、先出推荐位，站点还是原来那个坏的。
- 数据源列表（`showSiteSwitch`）只是纯列表：没有速度参考、不能调整顺序、不能把失效站从视野里去掉。
- 站点列表完全由远程配置重建（`resetConfigData()` 会 `sourceBeanList.clear()`），本地没有任何顺序或删除记忆，所以顺序调整必须有本地持久层，否则一次配置刷新就还原。

## 2. 已定口径

| 决策点 | 结论 |
|---|---|
| “测速最慢的站” | 测速后整体按延迟升序重排；**测速失败的一律排在所有成功站之后** |
| 排序/隐藏是否持久 | 是。存 Hawk：`SITE_ORDER_KEYS`（key 顺序）、`SITE_HIDDEN_KEYS`（隐藏黑名单）；配置刷新后按本地覆盖 |
| “删除”的语义 | **本地隐藏**（配置在远程，App 无权改）。带二次确认，并提供“恢复全部”入口 |
| 测速口径 | 每个站测 `?ac=list` 的完整往返耗时（不是首字节），全部站并发，单站 2 秒超时 |
| 入口 | “请选择首页数据源”弹窗顶部两个按钮：`测速` / `编辑` |
| 首页兜底 | 异常立即切下一个；2 秒没结果也切；最多试 3 个；**不写回 Hawk**，只在本次运行内记住 |

## 3. 第一部分实施（本次）

### 3.1 数据与持久化

- `SourceBean` 增加 `speedMs`：`-1` 未测/不支持、`-2`（`SiteSpeedTester.FAIL`）失败、`>=0` 毫秒数。运行时字段，不随配置持久化。
- `HawkConfig` 增加 `SITE_ORDER_KEYS`、`SITE_HIDDEN_KEYS`。
- `ApiConfig`：
  - `getSwitchSourceBeanList()` 改为「按本地顺序 → 顺序表里没有的按配置顺序追加 → 过滤隐藏」。
  - 新增 `getSiteOrderKeys()` / `saveSiteOrder()` / `getHiddenSiteKeys()` / `saveHiddenSiteKeys()` / `hideSite()` / `restoreHiddenSites()` / `restoreDefaultSiteOrder()`。
  - 配置构建完成后若当前首页站已被隐藏，自动回退到第一个可见站。

### 3.2 测速

新增 `com.github.tvbox.osc.api.SiteSpeedTester`：全部站并发 `enqueue`，`OkHttp.client(2000)` 控超时，结果与完成回调都在主线程；`type==3` 的站测 `api?ac=list`，其它站直接打配置地址，`csp_`/非 http 的站直接记失败。

### 3.3 界面

- 新布局 `dialog_site_select.xml`：标题行右侧 `测速` / `编辑`，下方站点列表（`SelectDialog` 支持传入自定义布局，不影响其它用 `dialog_select.xml` 的弹窗）。
- 站点名右侧直接显示 `123ms` / `失败`（复用 `getDisplay`，不改列表项布局）。
- `测速`：标题变「测速中…」，完成后保存顺序、重开弹窗（焦点回到当前站）。
- `编辑`：进入隐藏模式（标题变「按 OK 隐藏该站点，按返回退出」），点站点弹确认框；再点同一按钮 = `恢复全部`。
- 至少保留一个可见站，隐藏最后一个时提示「至少保留一个数据源」，避免列表为空后无法恢复。
- `SelectDialog` / `SelectDialogAdapter` 增加 `setNotifyOnSameSelect`：编辑态下点**当前选中项**也要回调，否则当前首页站永远点不到。默认关闭，不影响其它弹窗。

### 3.4 两个入口共用一个组件

首页站源有两个入口，各自维护一份列表代码：首页菜单键（`HomeActivity.showSiteSwitch`）和设置页「首页站源」（`ModelSettingFragment` 的 `llHomeApi`）。第一版只改了前者，从设置页进入看不到测速按钮。

现抽出 `com.github.tvbox.osc.ui.dialog.SiteSelectDialog`，两个入口共用：选站、测速排序、隐藏/恢复全部全部收敛在这个类里；调用方只实现 `Callback.onSiteSelected`（自己 `setSourceBean` 以便先记录旧站）和 `Callback.onHomeSourceForceChanged`（当前站被隐藏后刷新界面）。


## 4. 第二部分实施（首页无结果自动换站）

- `HomeActivity`：`loadHomeSort()` 拆出 `loadHomeSortFor(SourceBean, boolean)`，每次加载同时挂 2 秒兜底（`homeSortFallback`）与 6 秒总超时。
- 失败判定：分类结果为空（`classes == null` 或 `sortList` 为空）→ 立即切；2 秒计时器到点 → 也切。
- `switchToNextHomeSource(key)`：按 `getSwitchSourceBeanList()` 往后取一个，跳过隐藏站、不回头；首发算第 1 个，最多试 3 个，到上限或已到末尾则 `finishHomeSortGivingUp()`。
- `finishHomeSortGivingUp()`：收起 loading；首屏仍空则挂推荐位，避免纯空白。
- 运行站存 `ApiConfig.runtimeHomeSource`（`setRuntimeHomeSource` / `clearRuntimeHomeSource` / `getRuntimeHomeSource`），不写 Hawk；配置重建时该站不存在则自动失效。
- `SourceViewModel.getList()` 改用 `getRuntimeHomeSource()`，保证首页切到哪站、分类列表就查哪站。
- 起始站：`loadHomeSort()` 用 `getRuntimeHomeSource()`；用户手动选站、兜底放弃时清运行时站回到配置站。
- 过期结果：`sourceKey` 与当前 `loadingSourceKey` 不一致直接丢弃，不再用 `showSuccess` 收 loading（改由 2 秒兜底推进）。

## 5. 验证状态

- 本机无 Android SDK / javac：仅做 javalang 语法解析、XML 解析、资源引用交叉校验（新增 id / layout / drawable / dimen / string 全部命中）。
- 编译、真机行为由 CI 构建 + 用户实机确认。
- 逐轮冒烟 + 回归结果：
  - `docs/tests/2027-01-02-site-select-dialog.md`（测速并发无限制、jar 站误标失败、隐藏确认框不关闭、测速回调宿主已销毁）
  - `docs/tests/2027-01-02-home-fallback.md`（首页兜底换站 13 条决策用例）
