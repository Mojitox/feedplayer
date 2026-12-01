# 刷个视频（FeedPlayer）

自用 Android 视频播放器：竖屏上下滑刷视频，可切宫格同屏；旋转横屏后自动变左右双屏。

## 打开方式

1. Android Studio 直接 Open 这个 `FeedPlayer` 目录
2. 首次同步会自动下载 Gradle 8.9（网络不好就挂代理）
3. 连上手机，Run

要求：Android Studio Ladybug 及以上、JDK 17。minSdk 24（Android 7.0）。

## 已实现

| 场景 | 每页视频数 | 布局 |
| --- | --- | --- |
| 竖屏 · 单列 | 1 | 全屏 |
| 竖屏 · 宫格 | 4 | 2×2 |
| 横屏 · 单列 | 1 | 全屏 |
| 横屏 · 双屏 | 2 | 左右各半 |

- 横屏同样是**上下滑**翻页，不是左右滑
- 转屏时记住当前正在看的那个视频，不会跳回开头
- 播放器固定 4 个实例循环复用，翻页只换素材和 Surface，不新建播放器
- 音频只走「聚焦格」，其余静音

## 操作

- **上下滑**：上一组 / 下一组
- **单击某一格**：把声音切到这一格（其余静音）；再点已聚焦的格子 = 暂停/继续
- **顶栏按钮**：选文件夹 / 全部视频 / 直链 / 宫格⇄单列

## 视频源

- **选文件夹**：走 SAF，`ACTION_OPEN_DOCUMENT_TREE` 选目录，权限持久化，下次启动自动加载上次的目录。递归扫描子目录，按文件名自然排序（1、2、10 而不是 1、10、2）
- **全部视频**：读系统媒体库（`READ_MEDIA_VIDEO`），按加入时间倒序
- **直链**：每行一个 mp4 / m3u8 地址

`content://` 的 Uri 直接喂给 ExoPlayer，不拷贝文件。

## 4 路 1080p 的注意点

- 4 个 SurfaceView + 4 个硬解实例，中端机可能崩在 `MediaCodec.CodecException`。代码里每个格子会监听 `onPlayerError` 并在角上显示错误名，看到 `DECODING_FAILED` / `DECODER_INIT_FAILED` 就是硬解不够用了
- 连续播放十几分钟会明显发热降频，掉帧属正常
- 如果只想要 2 路 1080p，把 `PlayerPool.MAX_PLAYERS` 改成 2、`PageView.setPaneCount` 里 `count >= 4` 改成 `>= 2` 即可

## 代码结构

```
MainActivity.kt   页面骨架、转屏、分页与布局切换
FeedAdapter.kt    一页 = N 个视频，perPage 决定 N
PageView.kt       固定「两行两格」结构，靠显隐拼出 1 / 2 / 4 格
VideoCell.kt      单个格子：SurfaceView + 播放器绑定 + 等比居中
PlayerPool.kt     4 个 ExoPlayer 复用、音频聚焦、暂停恢复
VideoRepo.kt      SAF 遍历 / 媒体库查询 / 自然排序
```

设计要点：`PageView` 内部永远是 4 个格子组成的「两行」，切布局只改显隐，不重建视图。这样切宫格、转横屏时 Surface 都不会被销毁重建，不会黑屏闪一下。

横屏双屏复用的就是第一行（cell0 | cell1），所以不需要两套布局代码。

## 不用 Android Studio：用 GitHub 自动出 APK

工程里已经带好了 `.github/workflows/build-apk.yml`，推上 GitHub 就会自动编译，并把 APK 挂到一个固定的 release 上。

1. 注册/登录 GitHub，新建一个 **Public** 仓库（Private 也能用，但下载 release 要登录）
2. 把 `FeedPlayer` 文件夹**里面的内容**全部拖进仓库页面（注意 `.github` 也要一起，它要在根目录）
3. 提交后进 **Actions** 标签，会看到 `Build APK` 在跑，约 3–5 分钟
4. 跑完后打开 `https://github.com/你的用户名/仓库名/releases/latest`，下载 `app-debug.apk`
5. 手机浏览器打开这个地址，下载后点安装（会提示"未知来源"，允许即可）

以后改了代码再推一次，同一个地址的 APK 会自动更新。

注意：每次构建用的都是 CI 临时生成的调试签名，所以**覆盖安装会失败**，装新版前先卸载旧版。

