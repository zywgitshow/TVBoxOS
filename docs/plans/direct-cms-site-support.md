# 方案：让 App 支持「直连 CMS 站」（不依赖 spider jar）

- 状态：**待评审，未实施**
- 日期：2026-12-30
- 影响范围：`app` 模块（Java flavor 与 python flavor 均受影响，但只在“直连站”上生效）
- 参考实现：`FongMi/TV`（GPL-3.0）`app/src/main/java/com/fongmi/android/tv/api/SiteApi.java` + `bean/Result.java`

---

## 1. 要解决什么问题

用户当前配置 `https://j.zywos.top/tv.json` 里的站点形如：

```json
{ "key": "wujin", "name": "无尽", "type": 3, "api": "https://api.wujinapi.me/api.php/provide/vod/" }
```

即 **`type:3` + `api` 是一个 CMS 接口 URL**（不是 `csp_Xxx` 类名，也没有 `jar`）。

本地实测该包的行为：**能加载配置，但首页无数据、搜索无结果**。根因链路（已逐行确认）：

1. `ApiConfig.getCSP()` → 走 `jarLoader.getSpider(...)`
2. `JarLoader.getSpider()` → `className(api)`（`JarLoader.java:416`）只在字符串含 `csp_` 时切片，URL 原样返回
3. `loader.loadClass("com.github.catvod.spider.https://api.wujinapi.me/api.php/provide/vod/")` → `ClassNotFoundException`
4. 捕获后返回 `SpiderNull` → `homeContent()` / `searchContent()` 返回空串 → 首页空、搜索空

同源问题还有一处：配置里 `lives: []` 空数组会让 `ApiConfig.java:827/1107` 出现 `IndexOutOfBounds`，上层 catch 直接弹“配置解析失败”。（本方案不含此项，见 §10）

**结论**：TVBoxOSC 这一支代码库里**没有任何内置的 CMS 直连实现**（全库 `grep "extends Spider"` 只有 `SpiderNull` 与 `JsSpider`；`grep provide/vod`、`ac=detail` 零命中）。必须补一层。

---

## 2. 目标与非目标

### 目标
- 配置里 `api` 是 `http(s)://` 的站点，**无需 jar** 即可：首页分类、首页推荐、分类列表、详情、搜索。
- 现有 `csp_Xxx`（jar）、`.js`、`.py` 三类站点**行为完全不变**。
- 最小改动面：不新增依赖，不改 `SourceViewModel` / UI 层。

### 非目标
- 不做 `type 4`（php api / `ext` 编码）支持。
- 不做筛选 `filters` 的高级实现（先返回空，见 §7）。
- 不动直播、弹幕、播放解析（`parses`）逻辑。
- 不引入任何第三方 spider jar。

---

## 3. 方案总览

实际落地按「**内置标准 spider**」形态实现，而不是在 ViewModel 里做分流：

新增一个 `Spider` 子类 `com.github.catvod.spider.Cms`，直接编进 APK（等价于把 jar 塞进 `app/libs` 被 Gradle 合并进 `classes.dex`，运行时 `Class.forName` 直接可取，**不需要下载 jar、不需要托管**）。

配置两种写法都能命中它：

```json
// 写法一（标准 spider 形态，将来打成真 jar 也不用改代码）
{ "key":"wujin", "name":"无尽", "type":3, "api":"csp_Cms", "ext":"https://api.wujinapi.me/api.php/provide/vod/" }

// 写法二（原配置不动）
{ "key":"wujin", "name":"无尽", "type":3, "api":"https://api.wujinapi.me/api.php/provide/vod/" }
```

**为什么这个判定是安全的**：jar 站点的 `api` 一律是 `csp_Xxx` 这种类名片段，不会以 `http` 开头；js/py 已在前面被拦下。因此“http(s) 开头”等价于“直连站”，不会误伤存量站点。

**为什么改动面这么小**：`SourceViewModel` 里所有 `type == 3` 的地方都是同一个模式——

```java
Spider sp = ApiConfig.get().getCSP(sourceBean);
String json = sp.homeContent(true);   // 或 categoryContent / detailContent / searchContent
AbsSortXml sortXml = sortJson(result, json);
```

即 App 层只认 **一个 String（标准 TVBox JSON）**，再交给 `AbsSortJson` 解析。所以只要 `DirectCmsSpider` 按要求吐 JSON，**UI 层、缓存、上拉加载、搜索列表全部零改动**。

**额外利好**：本仓库 `bean/AbsJson.AbsJsonVod` 的字段名（`vod_id / vod_name / vod_pic / vod_remarks / vod_content / vod_play_from / vod_play_url / vod_year / vod_area / vod_actor / vod_director` 等）**与 CMS `ac=detail` 返回的字段名完全一致**；`AbsSortJson` 只认 `{"class":[...], "list":[...]}` 两个键。因此直连站返回的原始 JSON **几乎可以原样透传**，只需补 `class` 这一层，不需要像 FongMi 那样自建一套 `Vod/Result` bean。这也是本方案比“照抄 FongMi”更省的地方。

---

## 4. 新增 / 修改文件清单

### 新增
| 文件 | 内容 |
|---|---|
| `app/src/main/java/com/github/catvod/spider/Cms.java` | 直连实现，`extends Spider`，约 300 行 |

### 修改
| 文件 | 改什么 | 风险 |
|---|---|---|
| `app/src/main/java/com/github/tvbox/osc/api/ApiConfig.java` | `getCSP()` 增加 `isDirectApi()` 分支：`api` 以 http(s) 开头 → 返回并缓存 `Cms` 实例 | 低，纯新增分支 |
| `app/src/main/java/com/github/catvod/crawler/JarLoader.java` | jar 里找不到类时回退到 App 自身 classloader（让 `csp_Cms` 这种内置写法生效；jar 优先，老站点行为不变） | 低 |

不改：`SourceViewModel`、`HomeActivity`、`AbsJson`、`AbsSortJson`。

> 说明：本仓库 `app/build.gradle:145` 是 `api fileTree(dir: "libs", include: ["*.jar","*.aar"])`，所以外置 jar 丢进 `app/libs` 会被 Gradle 合并进 `classes.dex`——**"jar 打进包里"和"源码放包里"对运行时是一回事**，都不需要 `JarLoader` 下载。区别只在于前者多维护一个 jar 文件。

---

## 5. 类设计

```java
public class DirectCmsSpider extends Spider {

    private final String api;      // 站点 api（已确保以 http(s) 开头）
    private final String ext;      // 配置里的 ext，原样透传为 extend 参数
    private final Map<String,String> header; // 站点的 header 配置（若有）

    public DirectCmsSpider(String siteKey, String api, String ext, Map<String,String> header);

    @Override public String homeContent(boolean filter);
    @Override public String homeVideoContent();                       // 可选，返回 ""
    @Override public String categoryContent(String tid, String pg, boolean filter, HashMap<String,String> extend);
    @Override public String detailContent(List<String> ids);
    @Override public String searchContent(String key, boolean quick);
}
```

### 5.1 请求参数规范（对齐 CMS 通用约定，也对齐 FongMi 的用法）

| 方法 | 请求 | 说明 |
|---|---|---|
| `homeContent` | `GET api?ac=list` | 取分类；CMS 把分类放在 `list` 数组里，元素只有 `type_id` / `type_name` |
| `homeContent`（推荐位） | `GET api?ac=videolist&pg=1` | 最新更新，作为首页“最近”列表 |
| `categoryContent` | `GET api?ac=videolist&t=<tid>&pg=<pg>` | 部分 CMS 对 `ac=detail` 也支持 `t/pg`，见 §7 探测逻辑 |
| `detailContent` | `GET api?ac=detail&ids=<id>` | `ids` 多值用 `,` 拼接 |
| `searchContent` | `GET api?ac=videolist&wd=<key>&pg=1` | 部分站只支持 `ac=detail&wd=`，见 §7 |

补充规则：
- `ext` 非空时追加 `&extend=<ext>`（URL 编码）。
- 站点 `header`/`ua` 配置存在时透传给 `OkHttp.newCall(url, header, params)`（`com.github.catvod.net.OkHttp` 已支持）。
- 超时沿用 `OkHttp` 默认；`SourceViewModel` 外层已有 30s `future.get` 兜底。
- 复用 App 现成的 trust-all 连接（`OkGoHelper.setOkHttpSsl`），直连站常见自签证书，无需额外处理。

### 5.2 返回结构

`homeContent`：

```json
{
  "class": [ {"type_id": "1", "type_name": "电影"}, {"type_id": "2", "type_name": "电视剧"} ],
  "list":  [ {"vod_id": 71930, "vod_name": "…", "vod_pic": "https://…jpg", "vod_remarks": "更新至12集"} ]
}
```

`categoryContent` / `searchContent`：同样的 `{"list":[...]}`（`class` 可省）。
`detailContent`：`{"list":[ <完整 vod 对象，含 vod_content / vod_play_from / vod_play_url> ]}`。

转换要点（`CmsUrl` 工具类负责）：
1. `ac=list` 返回的 `list` 元素是分类 → 映射为 `class`（`type_id`/`type_name`），**并从 `list` 里移除**。
2. `vod_id` 可能是数字 → `AbsJsonVod` 里是 `String`，Gson 会做宽松转换，但要确认（若报错则统一 `String.valueOf`）。
3. 封面 `vod_pic` 若是相对路径，按 `api` 的 host/base 补全（对应 FongMi 的 `resolvePic`），否则 Glide 加载失败。
4. `code != 1` 或 `list` 为空 → 返回 `{"list":[]}`（不能返回空串，否则 `sortJson` 走 `AbsSortJson` 空分支）。

---

## 6. 页面/交互表现（改完后预期）

| 场景 | 现在 | 改完后 |
|---|---|---|
| 首页选该站 | 空白，无分类 | 出现分类栏 + 最新更新列表 |
| 进分类 | 空白 | 有列表，可上拉翻页 |
| 搜索 | 一直“无结果” | 正常返回结果 |
| 点开详情 | 打不开 | 有简介、线路、剧集 |
| `csp_Xxx` jar 站 | 正常 | 不变 |
| `.js` / `.py` 站 | 正常 | 不变 |

---

## 7. 边界与坑（实施时必须处理）

1. **`ac` 不一致**：不同 CMS 对“分类列表”用 `ac=videolist` 还是 `ac=detail` 不统一。处理：以 `ac=videolist` 为主；若返回 `list` 为空，自动用 `ac=detail` 重试一次（只重试一次，结果缓存到内存，避免每次翻页都试两遍）。
2. **`lives: []` 崩溃**（另一个独立 bug，`ApiConfig.java:827`/`1107`）：`if (infoJson.has("lives"))` 没判空数组 → `live_group_index=0` 后越界 → 弹“配置解析失败”。本方案**不改**它，但如果要一起修，是 2 行改动（`has` 改成 `has && size()>0`）。需要用户单独点头。
3. **筛选 `filters`**：CMS 的筛选要靠 `{"key":"area","name":"地区","value":[{"n":"全部","v":""}]}` 这种结构 + 请求时带 `&area=xxx`。第一阶段统一返回空 `filters`（即不做筛选），不阻塞主流程。
4. **分页终止**：CMS 返回 `pagecount` / `total`。App 层靠“返回条数 < limit 即到底”判断，直连层只要保证 `list` 原样长度即可。
5. **Gzip / 编码**：CMS 常见 `Content-Encoding: gzip`（OkHttp 自动解）+ `GBK` 编码（少见）。若遇到乱码，按 `Content-Type` 的 charset 解码，别硬写 UTF-8。
6. **`type` 语义冲突**：FongMi 里 `0=xml直连 / 1=json直连 / 3=spider / 4=php`，本仓库里 `type` 只当元数据、能不能跑全看 `api` 形态。本方案**不引入 FongMi 的 type 语义**，只看 `api` 形态，因此**存量配置不会因为 type 值不同而变行为**。
7. **`ext` 极长的站点**：超过 URL 长度上限时改 POST（`OkHttp.toBody`），与 FongMi 一致。
8. **被墙/挂掉的站**：`endpoint` 不可达时返回 `{"list":[]}` 而不是抛异常，否则 30s 超时会让首页转圈很久。

---

## 8. 测试与验收

实施完成后在真机（Android TV / 手机均可）逐项跑：

| # | 用例 | 通过标准 |
|---|---|---|
| 1 | 配置里保留 `https://api.wujinapi.me/api.php/provide/vod/`（`type:3`） | 首页出现分类 + 有内容；搜索“庆余年”有结果；详情能进、能播 |
| 2 | 同上换 `https://api.guangsuapi.com/api.php/provide/vod/` | 同上 |
| 3 | 挂掉的站 `iqiyizyapi.com` | 首页不卡死（≤33s 内出空列表），不崩 |
| 4 | 一个 `csp_Xxx` + jar 的老站（若有） | 与改动前表现一致 |
| 5 | 一个 `.js` 站点（若有） | 与改动前表现一致 |
| 6 | 搜索一个必然无结果的词 | 显示“无结果”，不崩、不无限转圈 |
| 7 | 分类翻到最后一页 | 正常显示“没有更多”，不重复加载 |

命令行验收（不进 App 也能验协议层）：

```bash
curl -s "https://api.wujinapi.me/api.php/provide/vod/?ac=list" | head -c 300
curl -s "https://api.wujinapi.me/api.php/provide/vod/?ac=videolist&pg=1" | head -c 300
curl -s "https://api.wujinapi.me/api.php/provide/vod/?ac=detail&ids=1" | head -c 300
```

---

## 9. 工作量与分阶段

| 阶段 | 内容 | 预估 |
|---|---|---|
| P0 | `DirectCmsSpider` 四方法（JSON）+ `getCSP` 分流 + 封面补全 | 半天（350 行左右） |
| P1 | `ac` 自动降级、`ext`/POST、header 透传、异常兜底 | 半天 |
| P2（可选） | `filters` 筛选、XML（`ac=list` 返回 xml 的老站） | 1 天 |
| 顺带（可选） | `lives:[]` 越界修复（2 行） | 10 分钟 |

打包沿用现有 `.github/workflows/build-apk.yml`（已能成功出包，不动）。

---

## 10. 回滚

- 全部改动集中在 1 个新增类 + `getCSP` 里 1 个分支，`git revert` 单个提交即可完全恢复。
- 不改 `build.gradle`、不加依赖、不动 flavor，任何 flavor 的构建产物形状不变（APK 体积增量 < 20 KB）。

---

## 11. 许可证

- 参考实现 `FongMi/TV` 为 **GPL-3.0**；本仓库 `LICENSE` 为 **AGPL-3.0**。
- GPL-3.0 → AGPL-3.0 方向兼容。若直接借鉴其结构/代码片段，需在新文件头注明来源与协议（`Derived from FongMi/TV (GPL-3.0)`），并保持整体 AGPL-3.0 分发。
- 本方案的实现主要依赖本仓库已有的 `AbsJson` 字段约定，与 FongMi 的重叠度有限，可视为“同协议思路、独立实现”。

---

## 12. 待确认

1. `lives: []` 的越界崩溃是否一起修（`ApiConfig.java:827/1107`，2 行）。
2. `filters` 筛选放 P2 还是直接不做。

---

## 13. 实施记录（2026-12-30）

已按本方案 P0 落地，形态是「内置标准 spider」：

- 新增 `app/src/main/java/com/github/catvod/spider/Cms.java`
  - `homeContent`：`ac=videolist&pg=1` 取列表；分类表优先 `ac=list`，拿不到就用列表里每条自带的 `type_id/type_name` 反推（实测 `api.wujinapi.me` 的 `ac=list` 返回的是视频而不是分类，必须走反推）
  - `categoryContent`：`ac=videolist&t=&pg=`，空结果自动换 `ac=detail` 重试一次并记住
  - `detailContent`：`ac=detail&ids=`，空则换 `ac=videolist`
  - `searchContent`：`ac=…&wd=`
  - `playerContent`：CMS 的 `vod_play_url` 本身是直链，返回 `{"parse":0,"url":...}`（type 3 站点 App 必调此方法，返回空串会导致播放失败）
  - 请求默认带浏览器 UA（部分 CMS 前置 Cloudflare）
- `ApiConfig.getCSP()`：`api` 以 http(s) 开头直接路由到 `Cms`（原配置不用改）
- `JarLoader.getSpider()`：jar 里找不到类时回退 App classloader（`csp_Cms` 写法生效）

实测接口侧数据（`api.wujinapi.me`）：
- `ac=videolist&pg=1` → 20 条，带 `type_id`/`type_name`
- `ac=detail&ids=179298` → 完整详情，`vod_play_from=wjm3u8`，`vod_play_url` 是 m3u8 直链
- `ac=list` → **同样返回视频**（不带分类表）
- 裸接口（无 `ac`）→ 同样返回视频列表
- `ac=xxx&wd=庆余年` → 触发 Cloudflare 质询（自动化请求被拦，客户端正常 UA 不受影响，待真机验证）


---

## 14. 第二轮修订（2026-12-30，针对 Run 8 实测反馈）

Run 8 装上后暴露三个问题，逐一定位并修掉。

### 14.1 第三方配置报 `jar load error`（最重要）

- **现象**：换成第三方配置 `https://qist.wyfc.qzz.io/0821.json`（77 站，`spider=./jar/fan.txt`），改之前的包能用，改之后的包提示 jar 加载失败。
- **排查**：jar 文件本身没问题（HTTP 200、1,407,551 B、md5 与配置里写的一致），是加固 jar（`classes.dex` + `assets/ftyshinidie.guard` + `ftyguard_v7/v8.so`），走 App 的 `ProtectedInitJar` 解壳（`DexNative.getLoader` 必须返回 DexClassLoader）。
- **根因**：第一轮把内置直连 spider 放在 `com.github.catvod.spider.Cms`，而 `JarLoader` 建的是
  `DexClassLoader(..., App.getClassLoader())` —— **parent-first**，外置 jar 里的类名会先命中 App 内的同名类。
  `com.github.catvod.spider` 正是所有外置 jar 共用的命名空间，于是第三方 jar 的加载/解壳绑定被打乱 → 报 jar 加载失败。
- **改法**：
  1. 类挪出公共命名空间：`com.github.catvod.spider.Cms` → **`com.github.tvbox.osc.cms.DirectCms`**，旧类删除。
  2. `JarLoader.getSpider()` 不再把任何外置 jar 的查找回退到 App classloader；只在类名恰为 `DirectCms`/`Cms`（即配置里写的 `csp_DirectCms`）时显式取内置类，其余情况照旧抛 `ClassNotFoundException` → `SpiderNull`，行为与改动前完全一致。
  3. 缓存容器 `HashMap` → `ConcurrentHashMap`（首屏多线程会同时取同一个站的 spider）。

### 14.2 首页 loading「一直转到按返回」

- **现象**：首次进入首页一直转圈；按返回回到首页、数据没加载出来；进设置切换资源站后又能加载（说明请求本身能成功，是首次结果没被消费）。
- **定位**：`HomeActivity` 里 loading 只由 `sortResult` 回调里的 `showSuccess()` 收掉，而回调有两处 early return 会直接丢结果、不还 loading，且**全链路没有任何兜底**——请求卡住或结果被丢弃就是永久转圈。
- **改法**：
  1. `loadHomeSort()` 发起时挂 35s 兜底 `Runnable`（`HOME_SORT_TIMEOUT`）；
  2. 结果属于上一次请求（`sourceKey` 不匹配）时先清 `homeSortLoading`/`loadingSourceKey` 再 `showSuccess()`，不再静默 return；
  3. 正常成功、切站重建时都 `removeCallbacks` 掉兜底。

### 14.3 分类只显示零星几个

- **现象**：Run 8 首页分类只有几个。实测该站 `ac=list` 顶层 `class` 有 **63 项**，而第一轮只从 `list` 的 20 条视频反推。
- **改法（A2：全显示，但自动剔除点进去必然空白的父分类）**：
  1. `homeContent` 把 `ac=list` 与 3 页采样列表放同一个线程池**并发**发出，不再串行；
  2. 分类表优先用 `ac=list` 的 `class` 全表，缺了才退回列表反推；
  3. 采样里收集「谁被当父（`type_id_1`）、谁自己当过子（`type_id`）」，找出**只被当父、自己一条都没出现**的候选，再逐个 `t=<id>` 探测确认（6 线程并发）；
  4. 只剔除「确认 0 条」的；采样/探测失败一律按有内容保留，结果少于 2 个时退回全表，避免误删。
- **实测**（`api.wujinapi.me`）：`ac=list` class=63、采样 60 条；候选 7 个，探测确认空的是 电影/连续剧/综艺/动漫/体育赛事（伦理片、短剧有内容，被正确保留）→ **最终 58 个 tab（少采一页时会漏掉 1 个空父类，故固定 3 页）**，不再只有几个。

---

## 15. 第三轮修订：首屏性能（2026-12-30）

反馈：build-9 首页还是慢，一直转、不打断出不来。定位到上一轮把首屏做重了。

### 15.1 慢在哪

- 原生对 type0/1 站只发 **1 个 GET**（`OkGo.get(api)`），所以快。
- 我为了「分类显示全 + 剔除空父类」，首屏在同一台小服务器上打了 **6~11 个请求**：
  `ac=list` 1 个 + 采样 3 页 3 个 + 分类探测 5~7 个。请求排队，电视端直接卡死。
- 连带问题：首页推荐是豆瓣（`HOME_REC=1`），本可很快出，但被 `homeContent` 卡住，所以打断/切站后才出现。

### 15.2 改法

1. **首屏只发 1 个请求**：`ac=list` 一次拿到 `class` 全表（63 项）+ 最新 20 条，直接返回。
   采样、探测全部从 `homeContent` 里摘掉（实测该请求 0.77s）。
2. **分类精修挪到后台**：单线程 `REFINE_POOL` 里跑 3 页采样 + 分类探测，算完写内存并落盘（Hawk，`dcms_cls_<md5>`，24 小时有效）。
3. **三级取用零等待**：内存缓存（10 分钟）→ 落盘缓存（24 小时，含精修结果）→ 本次请求的 `class` 全表。
   冷启动直接读本地，不再联网；只有第一次安装后第一屏会拿到那 5 个空父类，之后自动变准。
4. **保底 35s → 6s**：`HOME_SORT_TIMEOUT = 6000L`，站点卡住 6 秒也一定退出 loading，先让版面出内容。
   并修正兜底副作用：兜底**不清 `loadingSourceKey`**，否则迟到的结果会被 observer 首行直接丢弃、页面永远空。

### 15.3 验收

- 首屏请求数：1（原 6~11）
- 首次安装第一屏：63 个分类；后台精修完成后（约 5~10 秒）落盘，下次进首页为 58 个
- 冷启动：直接读落盘缓存，0 请求出分类


## 首屏推荐位封面（2027-01-02 补）

`homeContent` 原先只发 `?ac=list`，这个接口在多数 CMS 不返回 `vod_pic`，导致首页推荐位全是文字占位块（分类页走 `ac=videolist` 才有封面）。

现改为并发两个请求：`ac=list` 拿分类（上限 3 秒）、`ac=videolist&pg=1` 拿带封面的列表（上限 3.1 秒），同时把首页自动切站时间从 2 秒放宽到 3.5 秒，保证 `list 3.0 < videolist 3.1 < 切站 3.5`；若 `ac=list` 自带 `vod_pic` 则直接用它走单请求快路径；`videolist` 超时/为空时退回 `ac=list` 的列表。

这条推翻了此前「首屏只发一个请求」的口径，新的口径是「首屏最多两个并发请求，各自硬上限，有快路径」。测试记录见 `docs/tests/2027-01-02-home-cover.md`。
