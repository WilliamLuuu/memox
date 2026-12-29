![memoX](./doc/memox.jpg)

# memoX

一款简约的 Android 笔记应用。

Fork 自 [NotallyX](https://github.com/PhilKas/NotallyX)，进行了大量 UI 重构和功能重塑。

### memoX 网页版

您可以使用 [memoX 网页版](https://memox.hin.cool)进行体验。

## 安全

应用无广告。启用同步后，笔记和附件会发送到你选择的 WebDAV、OneDrive 或 GitHub 私有仓库。链接预览也会访问相应网址。

*目前已知：*

*1.有短、彩信权限，但本应用和引入的库均为发现相关权限要求，猜测可能是分享功能所需。*

*2.旧版锁定只限制访问。需要保护正文、清单和附件时，请启用内容加密并保管恢复密码。标题、标签等元数据仍然可见。Git 历史可能保留删除前的内容。*

## 功能特性

- **笔记与清单** — 创建文本笔记，支持内联可交互复选框，支持富文本
- **图片与附件** — 在笔记中插入图片、录音和文件附件
- **标签** — 使用标签分类管理笔记
- **提醒** — 为笔记设置提醒
- **搜索** — 可展开的搜索框，支持搜索正文
- **自选同步** — 可在 WebDAV、OneDrive 和 GitHub 私有仓库中选择一项双向同步笔记和附件
  - 打开自动同步后，启动、笔记修改和下拉刷新都会请求同步。后台检查间隔根据变化在 5 到 60 分钟之间调整，实际时间由 Android 调度。
  - **同步管理**显示最近一次同步的笔记数、流量和失败原因，可手动重试，也可选择打开笔记时再下载普通附件。
  - WebDAV 和 OneDrive 支持增量读取笔记目录，服务不支持时读取完整目录，并可手动上传或下载。
  - GitHub 默认关闭，需使用已有分支和具有 Contents 读写权限的令牌。每轮有变更时合并为一次提交，可查看历史版本并恢复为副本。[配置与限制](docs/user-guide.md#4-同步)
  - 标签的显示/隐藏状态随同步在设备间保持一致（采用三方合并，取消隐藏也会传播）
- **灵动岛同步状态指示** — 顶部工具栏中以"灵动岛"药丸样式实时显示同步状态
- **导入/导出** — 支持 JSON、HTML、纯文本和 Evernote 格式
- **生物识别锁** — 使用指纹或系统锁屏 PIN 保护笔记

## 截图

![memoX首页](./doc/memox_home.jpg)

![memoX编辑器](./doc/memox_editor.jpg)

![memoX设置](./doc/memox_setting.jpg)

## ToDo

1.一些细小的使用体验优化，并加强笔记加密；

2.考虑开发一个用于剪藏网页内容保存到 memoX 的项目；

## 构建

环境要求：

- Android Studio
- JDK 17+
- Android SDK 35

```bash
./gradlew assembleDebug
```

调试版 APK 输出路径：`app/build/outputs/apk/debug/`

> 注：项目的 `settings.gradle.kts` 已配置国内 Maven 镜像（腾讯云 + 阿里云 Gradle Plugin Portal），在中国大陆网络环境下可稳定解析依赖。若自行克隆构建遇到插件/依赖解析失败，请确认镜像配置未被移除。

## 使用文档

完整功能说明、导入/导出的文件结构与字段定义见 [docs/user-guide.md](docs/user-guide.md)。

功能名称、界面位置与代码组件的对应关系见 [docs/architecture.md](docs/architecture.md)。

本地/局域网 AI Agent 读写接口（鉴权、地址配置、端点、MCP 配置）见 [docs/agent-api.md](docs/agent-api.md)。

## 开源许可

[GPL-3.0](LICENSE)
