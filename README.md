# 东风奕派 eπ007 OBD 伴侣 (Android 原生工程)

本工程支持经典蓝牙（SPP）连接 ELM327 / STN 系列 OBD 适配器，通过 UDS `0x22` 服务与 ISO-TP 多帧重组读取新能源车 BMS 电池包数据，并内置**只读安全锁**与**仿真演示模式**。

## 如何使用 GitHub Actions 云端免费编译 APK（免装 Android Studio）

1. 在 GitHub 上新建一个**私有仓库（Private Repository）**。
2. 将本压缩包解压后的所有文件（**务必包含隐藏目录 `.github/workflows/build.yml`**）上传/推送到仓库的 `main` 分支。
3. 打开仓库顶部的 **Actions** 标签页，等待 `Build eπ007 OBD Android APK` 任务运行完成（约 2~3 分钟）。
4. 点击已完成的任务，在页面底部的 **Artifacts** 区域点击 **`ep007-obd-debug-apk`** 下载压缩包，解压即可获得 `app-debug.apk`。

## 实车 DID 配置说明

在 `app/src/main/java/com/ep007/obd/data/BmsRepository.kt` 中，将以下占位符替换为你实车抓包扫出的东风奕派 007 真实 CAN ID 与 DID：
- `bmsTxHeader` / `bmsRxHeader`（默认 `7E4` / `7EC`）
- `didVoltageCurrent`（默认 `220101`）
- `didCellTemps`（默认 `220105`）
