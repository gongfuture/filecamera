此仓库为 [zjywchenhui](https://gitee.com/zjywchenhui)的[巡查相机](https://gitee.com/zjywchenhui/filecamera) 在Github的镜像。

本镜像库由 [洛初](https://github.com/gongfuture) 负责维护。

本镜像库仅对Readme此部分进行修改，并且原样再分发其源代码和APK文件。

---

# 巡查相机 FileCamera

一款面向公路巡查、桥梁检查、管线巡检等现场工作的开源水印相机。

无广告、无付费、无隐藏条款。照片和视频保存在应用私有目录中，按文件夹管理，不混入个人相册。

## 下载与版本

| 版本 | 适用场景 | 下载 |
| --- | --- | --- |
| **v20261202-01（当前版）** | 拍摄中断恢复增强：照片快门预注册、照片/视频防丢失；视频长水印自动换行 | [FileCamera-v20261202-01.apk](https://gitee.com/zjywchenhui/filecamera/releases/download/v20261202-01/FileCamera-v20261202-01.apk) |
| v20260825-02（稳定旧版） | 仅需拍照和照片水印，长期现场验证稳定 | [巡查相机v20260825-02.apk](https://gitee.com/zjywchenhui/filecamera/releases/download/v20260825-02/%E5%B7%A1%E6%9F%A5%E7%9B%B8%E6%9C%BAv20260825-02.apk) |

- 当前 `master` 为重构版；不需要视频水印时，优先使用稳定旧版。
- 重构版改动较大，建议先小范围验证，再批量部署。
- APK 显示版本为 **1.0**（versionCode `1`）；如果手机已安装更高 versionCode 的版本，请使用 `adb install -r -d` 强制安装。
- [历史版本](https://gitee.com/zjywchenhui/filecamera/releases) · [当前源码 v20261202-01.zip](https://gitee.com/zjywchenhui/filecamera/archive/refs/tags/v20261202-01.zip)

## 核心功能

- **水印**：页眉、主体、页脚三区独立配置，文字、颜色、字号、图标可调；支持路线名称、桩号、坐标、时间、天气、地址等动态字段；配置可导出 ZIP 批量部署。
- **文件管理**：以文件夹树管理照片和视频，支持新建、重命名、移动、复制、删除、排序、导入导出、缩略图与浏览器。
- **路线与桩号**：配合[路线管理](https://gitee.com/zjywchenhui/road_manage)导入 GeoJSON，拍照时自动匹配最近路线并计算桩号。
- **现场信息**：配置高德 Web 服务 API Key 后获取天气和逆地理编码地址，支持 adcode 一键获取。
- **二维码导航**：照片生成包含经纬度的高德导航二维码，分享后扫码直达拍摄位置。
- **相机**：16:9 / 4:3 / 1:1 画幅，触摸对焦、闪光灯、前后摄、变焦档位、快门声、无水印原图（保留 EXIF/GPS）、同步系统相册；录像为标准 MP4 + 音频 + 水印。

## 重构版主要变化

- 相机管线由 CameraX 迁移到 **Camera2**，录像使用 **MediaCodec + Media3 Muxer** 直接输出标准 MP4，支持音频、方向元数据和中断恢复。
- **视频水印在录制时烧进画面**，新增视频浏览器，支持播放、翻页、删除、分享和导出。
- 拍照会话支持连续拍摄，退出相机时统一交付新增照片；照片水印尺寸按整屏长边换算。
- **文件导入重构**：流式落盘 + 多线程并行 + 目录一次性预建，17G / 3.7 万文件级别的目录可一次导入；导入过程有原生进度遮罩，意外中断后下次启动自动修复。
- 相机 UI 重做，图片/视频浏览器拆分，按钮、文件行、菜单、弹窗和相机控件统一震动反馈。

## 快速开始

### 安装 APK

1. 从上方下载当前版或稳定旧版。
2. 在 Android 10（API 29）及以上设备安装。

### 从源码构建

```bash
git clone https://gitee.com/zjywchenhui/filecamera.git
cd filecamera/source/filecamera
./gradlew assembleDebug
```

Windows：

```powershell
.\gradlew.bat assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

环境要求：Android Studio（支持 AGP 9.x）| SDK 34 | JDK 17+

## 使用指南

### 配置天气与地址

1. 在[高德开放平台](https://lbs.amap.com/)申请 **Web 服务** API Key。
2. App 内进入 **设置 → 密钥管理**，填入 **高德Web服务秘钥**。
3. 在天气字段的 adcode 输入框旁点击 **获取**，通过 GPS 自动获取城市编码。

### 配置路线与桩号

1. 使用[路线管理](https://gitee.com/zjywchenhui/road_manage)导出 GeoJSON 路线。
2. App 内进入 **路线管理**，导入 GeoJSON。
3. 拍照时自动匹配最近路线并计算桩号。

### 路线数据自动更新

密钥管理页的 **路线数据服务地址** 和 **路线数据服务密钥** 用于从路线数据服务更新路线数据，不填写不影响本地路线导入和使用。

### 批量部署水印配置

1. 在一台设备上配置好水印。
2. **设置 → 导出设置包**，保存 ZIP。
3. 在目标设备 **设置 → 导入设置包**，选择 ZIP。

## 技术栈与架构

WebView + Java 混合架构：H5 负责文件列表、设置、路线管理和图片/视频浏览器；Java 负责相机、录像、水印合成、文件索引、定位、天气和路线计算。前后端通过统一 JS 桥（`task_id + JSON`）通信。

| 类别 | 技术 |
| --- | --- |
| 最低支持 | Android 10（API 29） |
| 编译/目标 SDK | 34 |
| 相机 | Camera2 |
| 视频编码 | MediaCodec + Media3 Muxer |
| 二维码 | ZXing 3.5.3 |
| 前端 | WebView（HTML5 / CSS3 / JavaScript） |
| 原生 | Java 17 |
| 构建 | AGP 9.x / Gradle 9.x |
| 主要依赖 | AppCompat 1.6.1、Material 1.11.0、ExifInterface 1.3.7、WebKit 1.11.0 |

## 版本说明

- **v20261202-01**：拍摄中断恢复增强——照片在按下快门时即写入 pending（主图和可选原图分别注册），JPEG 处理改为同目录临时文件、`fsync` 后原子替换；启动恢复同时识别临时文件与已搬入 `app_data` 的照片/视频，入库失败保留任务和文件，临时目录清理跳过 pending 引用；录像收尾伴随错误时仍优先保存可播放内容。视频水印单行宽度与预览/照片统一为 `260dp × scale`，超长文本自动换行。公开发行包不包含 `custom_config.json` 或 `custom_icon.png`。
- **v20261114-01**：闪光灯策略全面对齐 CameraX——自动闪光时预览常驻 `AUTO_FLASH`，拍照直接读预览帧的 `FLASH_REQUIRED` 判断要不要闪，不再为判断单独跑预闪；需要闪光时只跑一遍功率预闪再拍，亮光和中间态均无额外等待；快门声改为传感器开始曝光时播放，与闪光同步，不再等 JPEG 落盘。
- **v20261113-01**：修复极暗场景闪光灯白屏/过曝——去掉 `AE_MODE_ON + FLASH_MODE_SINGLE` 的强制全功率闪光，改为 AE 预闪测光后由 AE 控制闪光功率；自动闪光改为两段式：先用 `AUTO_FLASH` 判断，判定需要补光后再用 `ALWAYS_FLASH` 重新测光并拍照，暗处会真正闪光且不过曝；拍照提示音改为相机 JPEG 开始落盘时播放；闪光灯模式（关/开/自动）持久化，切换前后摄不再重置。
- **v20261106-01**：文件操作可靠性——删除、复制、导出文件夹都有逐项进度；几 GB 视频的复制和 zip 导出改为 64KB 流式，不再整文件进内存；`pending_file` 升级为统一待执行任务表（数据库 v8，`op = import/copy/delete`），删除先删库后删文件、复制先落盘后入库，中断后启动自愈；遮罩只显示 `n/N` 和进度条，不再显示百分比。

## 开源协议

[MIT License](./LICENSE) © 2025 zjywchenhui

## 关联项目

- [路线管理](https://gitee.com/zjywchenhui/road_manage) — 生成巡查相机所需的 GeoJSON 路线文件
