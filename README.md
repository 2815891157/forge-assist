# forge-assist

作者: [有兽焉_辟邪本尊](https://space.bilibili.com/3546651914406849)

[点击下载](https://github.com/BixieHimself/forge-assist/releases/download/debug-latest/forge-assist-debug.apk)

[![Bilibili](https://img.shields.io/badge/Bilibili-Home-FE7398?logo=bilibili&logoColor=white)](https://space.bilibili.com/3546651914406849)

项目主页与更新: [B 站主页](https://space.bilibili.com/3546651914406849)

蛋仔派对锻造小游戏 Android 屏幕识别实验项目。

通过 MediaProjection 本地取帧,在用户框选的 ROI 内定位判定条与橙色判定区,
识别被柔光照亮的窄条,命中中心时由无障碍服务点击固定十字位置。
取帧,判定,点击,绘制彼此分离,绘制层可随时关闭而不影响判定。

## 功能

- ROI 框选:点击控制栏的「标」进入编辑,拖动手柄框住整条判定条
- 可见性开关:「框开」与「框关」只控制叠加绘制,引擎与点击始终运行
- 刘海屏与横竖屏适配:物理屏坐标统一,华为挖孔与顶扩显示等场景自动校准
- 调试模式:只负责从开始到结束记录录像,不干预判定与点击
- 前台服务与悬浮控制栏:无需 Root

## 判定内核

RoiEngine.kt 先按橙色区域颜色阈值取段,再做水平闭运算补缝,
然后在区域内检测柔光照亮的窄条,以中心命中判定,
最后用边沿触发与冷却控制点击,前 50 秒稳妥,之后灵敏。
纯颜色计算,不依赖图片模板,不依赖网络,不上传任何画面。

## 需要的权限

- 截图授权 MediaProjection:取帧,每次启动需重新确认
- 无障碍服务:注入点击
- 悬浮窗:控制栏与框选层
- 通知 Android 13 及更高:前台服务通知
- 媒体写入:调试录像保存到相册

## 使用

1. 安装 debug-latest 里的 forge-assist-debug.apk
2. 首次启动按提示授予截图,无障碍,悬浮窗,通知权限
3. 点「标」框选 ROI,务必框住完整的黄橙黄判定条
4. 运行,如叠加画面有干扰,点「框关」把绘制全部关掉
5. 需要排查时开启调试模式,录像存相册

升级后坐标基准可能变化,建议重新框选一次 ROI。

## 构建

GitHub Actions 两条工作流。

- build.yml:编译 APK 并发布到 debug-latest Release
- detector-test.yml:离线视频回归测试

## License

本仓库适用 PolyForm Noncommercial License 1.0.0,并附加一条衍生开源条款,
两者共同构成本项目许可,完整文本见 LICENSE。

- 禁止任何商业使用,商用须单独取得作者书面许可
- 允许修改与二次创作
- 分发修改版或衍生作品时,必须以相同许可提供完整对应源码,不允许只发二进制

该组合不是 OSI 认证的开源许可,GitHub 会显示为 Other,属于源码可见许可。

## 声明

本项目仅供学习,自动化测试与个人研究使用。
请遵守所涉游戏的服务条款及适用法律法规,因使用本工具产生的后果由使用者自行承担。
所有画面均在本地处理,不上传,不回传。
