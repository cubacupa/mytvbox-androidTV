# myTVBox

Android 电视 / 手机双端影视播放器。同一个 APK，装到电视上自动切成遥控器界面，装到手机上自动切成触屏界面。

## 功能

### 点播
- 支持 macCMS 接口站、spider 站点（TVBox 的 jar / js 接口）、Kazumi 规则站
- 分类浏览、筛选、排序
- 多站聚合搜索，结果按站点分组
- 豆瓣评分、海报与简介补全
- 详情页线路与剧集、按集记录观看进度
- 收藏、观看记录
- 网盘分享站播放：百度 / 夸克 / UC / 阿里云盘扫码登录，转存后直接起播，网盘满时自动清理旧片

### 直播
- 频道分类、台标、频道搜索
- 节目单与「今天接下来」预告
- 多线路显示与换线
- 收藏频道、全屏播放

### 电台
- 分类浏览与搜索
- 台标、节目单
- 后台播放，底部迷你播放条

### 通用
- 家长锁（电视端）：4 位 PIN + 分类关键词屏蔽，点播与直播分别解锁
- 中英双语
- 手机端三档主题：浅色 / 深色 / 跟随系统
- 电视端纯遥控器操作，海报墙焦点导航
- 播放器支持手势快进退（手机）、长按预览、字幕与音轨切换
- 磁力链接直接播放：内置 BT 引擎边下边播，支持快进，退出播放页自动清理缓存

## 安装

到 [Releases](https://github.com/cubacupa/mytvbox-atv-releases/releases) 下载 APK 安装，要求 Android 6.0（API 23）及以上。安装包发布在独立仓库，本仓库只放源码。

电视上安装：

```
adb install -r mytvbox-1.1.0.apk
```

## 使用

- **点播**：在「设置 → 资源站」填入接口地址（macCMS 接口与 spider 接口都填在这里），「规则站」里导入 Kazumi 规则；站点可加入收藏、随时切换
- **直播 / 电台**：直接使用
- **家长锁（电视端）**：设置里开启，设置 4 位 PIN 后勾选需要屏蔽的分类

## 构建

```
./gradlew assembleDebug
```

需要 JDK 17 与 Android SDK 34。

## 说明

播放内容均来自第三方接口，本应用不提供、不存储任何影视资源，仅供个人学习与研究使用。

## 许可

本项目以 [GNU General Public License v3.0](LICENSE) 发布。

Copyright (C) 2026 myTVBox contributors

用到的第三方组件及其许可全文见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，同时随 APK 打包在 `assets/third_party_notices.txt`。
