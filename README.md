<div align="center">

<img src="kotlin-tv/docs/app图标-i.webp" width="112" alt="红果TV">

# 红果TV

### 手机与电视，局域网互联。

**一套红果TV · 两种原生体验 · 一张家庭局域网**

手机与电视各自独立使用，也能通过局域网建立连接、互相协作。  
让手机成为电视身边的内容搭档，让电视成为手机观影体验的大屏延伸。

<p>
  <a href="https://github.com/xycvip/AppDownload/releases/download/hongguotv-v2.3.7/HongguoTV-2.3.7.apk">📥 下载正式版</a>
  &nbsp;·&nbsp;
  <a href="https://github.com/xycvip/AppDownload/releases/tag/hongguotv-v2.3.7">查看更新说明</a>
  &nbsp;·&nbsp;
  <a href="https://github.com/xycvip/HongGuoTV/issues">问题反馈</a>
</p>

![Android](https://img.shields.io/badge/Android-6.0%2B-3DDC84?logo=android&logoColor=white)
![设备](https://img.shields.io/badge/设备-手机%20%7C%20平板%20%7C%20电视-4776D0)
![License](https://img.shields.io/badge/License-GPL--3.0-orange)

</div>

---

## 核心特色：手机与电视局域网互联

红果TV 是一款面向 Android 手机、平板、智能电视和电视盒子的红果短剧第三方客户端。

**局域网互联是手机端与电视端之间最直接的连接方式，也是红果TV区别于单纯手机播放器或电视播放器的核心体验。**

在支持的网络环境下，手机与电视接入同一局域网后，可以通过「互联」功能建立设备连接，进行内容发送、手机辅助输入等协作。两端仍然保持独立的页面、操作方式和播放体验，不需要把手机变成电视的遥控器，也不是简单地把手机画面投到电视上。

<table>
<tr>
<td width="50%" align="center">

### MOBILE

**手机端 · 随身内容中心**

触屏浏览、搜索发现、个人内容管理，以及随时随地的观看体验。

</td>
<td width="50%" align="center">

### TV

**电视端 · 家庭观影中心**

大屏浏览、遥控器操作、沉浸播放，以及更适合客厅的观看体验。

</td>
</tr>
</table>

### 局域网连接，协作更直接

- **同网互联**：手机与电视在同一局域网环境下建立连接，按电视端「互联」页面提示完成配对。
- **内容发送**：手机端与电视端协作，将支持识别的分享文案或内容发送到电视继续处理。
- **手机辅助输入**：在电视操作场景中，使用手机完成更方便的文字输入与互动。
- **双端独立**：手机照常触屏浏览，电视照常遥控器操作；互联是能力补充，不改变两端各自的使用方式。

局域网互联需要设备处于可互相访问的网络环境。访客 Wi-Fi、AP 隔离、不同网段或路由器策略可能阻止设备发现与连接，具体以应用页面提示为准。

### 账号同步是补充能力

登录同一账号后，收藏、观看记录与进度等支持的数据可按账号同步。云端同步不依赖两台设备处于同一 Wi-Fi，但它与局域网互联是两套不同能力：**互联负责设备之间的即时协作，账号同步负责个人数据在设备间延续。**

---

## 两种体验，各自出色

<table>
<tr>
<td width="50%" valign="top">

### 手机端

**为触屏与移动场景而设计**

- 竖屏首页与内容发现
- 分类浏览、搜索与排行榜
- 剧集详情、选集与连续播放
- 收藏、历史、预约与个人管理
- 分享文案或链接识别
- 离线缓存与下载任务管理
- 后台播放与画中画
- 与电视进行局域网配对、内容协作及手机辅助输入
- 账号登录后的个人数据同步

</td>
<td width="50%" valign="top">

### 电视端

**为大屏与遥控器而设计**

- 适合远距离观看的内容布局
- 清晰的焦点反馈与方向键导航
- 遥控器搜索与剧集选择
- 连续播放与双播放器无缝接续
- 收藏、历史、预约与观看统计
- 局域网设备配对、手机互动与内容协作
- 常用电视应用直达
- 首页及常用入口布局自定义

</td>
</tr>
</table>

手机端 UI 的视觉风格与交互设计参考了我们欣赏的开源项目 [OOIUa/hongguo-android](https://github.com/OOIUa/hongguo-android)，并结合红果TV自身功能与产品方向独立调整和实现。

---

## 把看剧这件事，做得顺一点

### 连续播放

支持自动连播与双播放器无缝接续。提前准备下一集画面，尽量减少切集时的等待与黑屏。

### 清晰度与线路

支持播放清晰度选择与线路切换。遇到线路异常时，会尝试切换可用线路；部分场景也会根据网络状况调整播放策略。

### 弹幕与播放控制

支持弹幕显示及相关效果设置，并提供倍速播放、选集和播放手势等常用控制。手机触屏与电视遥控器均有对应操作方式。

### 个人观影记录

通过收藏、观看历史、预约和观看统计等功能，整理自己的观影内容与观看轨迹。不同设备可使用各自适合的页面查看和管理。

---

## 功能一览

| 模块 | 功能 |
|---|---|
| 内容发现 | 首页推荐、分类、剧场、排行榜 |
| 搜索 | 剧名搜索、分享内容识别、电视端手机辅助输入 |
| 观看 | 连续播放、选集、清晰度与线路切换 |
| 个人中心 | 收藏、历史、预约、消息 |
| 观影统计 | 观看记录与统计分析 |
| **局域网互联** | **手机与电视同网配对、内容发送、手机辅助输入** |
| 账号同步 | 收藏、观看记录与进度等支持的数据跨设备延续 |
| 离线功能 | 缓存任务管理、已缓存内容管理、符合条件的 MP4 合并 |

部分功能会因设备类型、账号状态、当前版本或相关服务接口情况而有所不同。

---

## 界面一览

以下为电视端界面。手机端采用独立的竖屏交互布局，并非电视界面的简单缩放。

<table>
<tr>
<td width="50%"><strong>首页 · 内容推荐</strong><br><img src="kotlin-tv/docs/首页.jpg" alt="红果TV电视端首页" width="100%"></td>
<td width="50%"><strong>剧场 · 分类浏览</strong><br><img src="kotlin-tv/docs/剧场.jpg" alt="红果TV电视端剧场" width="100%"></td>
</tr>
<tr>
<td><strong>排行榜 · 热门榜单</strong><br><img src="kotlin-tv/docs/排行榜.jpg" alt="红果TV电视端排行榜" width="100%"></td>
<td><strong>搜索 · 便捷查找</strong><br><img src="kotlin-tv/docs/搜索.jpg" alt="红果TV电视端搜索" width="100%"></td>
</tr>
<tr>
<td><strong>设置 · 个性化体验</strong><br><img src="kotlin-tv/docs/设置.jpg" alt="红果TV电视端设置" width="100%"></td>
<td><strong>互联 · 手机与电视协作</strong><br><img src="kotlin-tv/docs/投播.jpg" alt="红果TV电视端互联入口" width="100%"></td>
</tr>
</table>

---

## 下载与安装

### 正式版

<!-- OFFICIAL_RELEASE_INFO_START -->
- **当前版本：2.3.7**（versionCode：2027010101）
- **适用系统：Android 6.0 及以上**
- **安装包：约 7.3 MB**
- **包名：** `com.x.hongguotv`
- [下载正式版 APK](https://github.com/xycvip/AppDownload/releases/download/hongguotv-v2.3.7/HongguoTV-2.3.7.apk)
- [查看正式版 2.3.7 发布说明](https://github.com/xycvip/AppDownload/releases/tag/hongguotv-v2.3.7)
<!-- OFFICIAL_RELEASE_INFO_END -->

### 测试版

<!-- TEST_RELEASE_INFO_START -->
- **当前版本：0.0.168**（versionCode：168）
- **包名：** `com.x.hongguotv.bate`
- [下载测试版 APK](https://github.com/xycvip/HongGuoTV/releases/download/hongguotv-bate-v0.0.168/HongguoTV-0.0.168.apk)
- [查看测试版 0.0.168 发布说明](https://github.com/xycvip/HongGuoTV/releases/tag/hongguotv-bate-v0.0.168)
<!-- TEST_RELEASE_INFO_END -->

测试版用于提前体验和问题排查，功能或稳定性可能与正式版不同，也可能出现异常。日常使用建议安装正式版。

**安装提示：** 如果系统提示无法安装，请先确认设备系统版本是否符合要求，以及设备上是否存在签名或包名不同的旧版本。正式版与测试版包名不同，可以并存安装。

---

## 项目与许可

红果TV 是由个人开发和维护的非官方客户端，与红果短剧及其运营主体不存在隶属、合作、代言或官方授权关系。

本项目以 **GPL-3.0** 许可证开源，详见 [LICENSE](LICENSE)。

**项目参考与来源**

- 本项目派生自 [N3urda/hongguoTV](https://github.com/N3urda/hongguoTV)。
- 部分媒体处理与签名算法移植自 [woshishiq1/drpys](https://github.com/woshishiq1/drpys)。
- 手机端 UI 设计参考 [OOIUa/hongguo-android](https://github.com/OOIUa/hongguo-android)。

感谢相关项目作者的开源分享与设计启发。具体代码及其许可仍以各自项目的声明为准。

## 问题反馈

遇到无法播放、页面异常、安装失败或数据同步问题，可以前往 [GitHub Issues](https://github.com/xycvip/HongGuoTV/issues) 反馈。

建议提供设备型号、Android 版本、应用版本和问题出现时的操作步骤。请勿公开提交账号密码、验证码等个人敏感信息。

## 免责声明

本项目仅供学习研究与个人技术交流。项目名称及文中涉及的第三方名称、商标，仅用于说明适配对象，不代表官方认可。

- **内容与权利：** 视频、图片、文字等内容的权利归各自权利人所有。本项目的开源许可证仅适用于相应代码，不授予第三方内容或服务的使用权。
- **合法使用：** 使用者应遵守适用法律法规、平台服务条款及权利人的授权要求。不得利用本项目绕过付费、访问权限或其他保护措施，也不得将其用于未经授权的下载、复制、传播或商业经营。
- **第三方服务：** 相关接口和服务由第三方提供，可能发生调整、限制或停止。本项目不保证其长期可用，也不保证账号、内容和数据服务始终正常。
- **使用风险：** 非官方客户端可能出现播放失败、数据同步异常或账号访问受限等情况，请在了解风险后自行决定是否使用。
- **权利反馈：** 如权利人认为项目存在侵权或不当使用，请通过 [Issue](https://github.com/xycvip/HongGuoTV/issues) 联系维护者，并提供必要的权属说明。核实后将及时处理。

---

<div align="center">

### 红果TV

**同一局域网，手机与电视自然连接。**

</div>
