# 液态壁纸 (LiquidWallpaper)

一款面向 **OPPO (ColorOS)** 及其他 Android 设备的原生动态壁纸应用，复刻 OriginOS 7「液态壁纸 / 电子捏捏乐」交互体验。纯离线运行、零 Google Play Services 依赖，支持**自定义图片导入、局部画笔涂抹、多区域左右独立软体晃动、重力/摇晃与触控交互**。

## 核心特性

- **多区域独立软体物理引擎 (`40×64` 网格)**
  - 自动识别涂抹后的独立液化区域（最多 4 个，支持分开涂抹与粘连 8 字形自动谷底切分），实现**左右独立晃动**。
  - 每个独立区域具备独立的二阶谐振器：**平移 + 体积守恒挤压/拉伸 (Squash & Stretch) + 绕质心微旋转**。
  - **单侧触控严格隔离**：多区域间断开拉普拉斯耦合与触控冲量边界，单戳/拖拽一侧时不串扰另一侧。
  - **自适应对称轴**：以各区域共同质心为对称轴，无论壁纸主体构图居中还是偏左/偏右，摇晃手机都能产生自然的左右错峰起伏。
- **OpenGL ES 3.0 实时渲染**
  - 软羽化遮罩包络，保持二次元/插画线条平滑自然，避免生硬折痕。
  - 内置 **果冻捏捏 / 清澈水波 / 液态玻璃** 三套预设，支持自由调节弹性幅度、回弹阻尼、晃动灵敏度、水波纹强度、液态玻璃光影。
  - 智能图片适配：支持 **铺满 (Center Crop)** 与 **完整 (Fit Center + 9-tap 模糊环境底图)**，导入异形比例图片时自动切换，避免裁切主体。
  - 支持 `60Hz / 120Hz` 刷新率切换与 **静止 0 FPS 自动休眠**，兼顾丝滑与省电。
- **沉浸式液态玻璃 UI**
  - 默认全屏沉浸试玩（88%+ 画面露出），支持一键隐藏界面进入 100% 纯净预览。
  - 底部悬浮胶囊 Dock（`选图 / 涂抹 / 调参 / 设置`），涂抹模式实时标注已识别区域圆心编号（`1`、`2`…），且落笔涂抹时界面自动半透明避让。
  - 相册修图式单滑块调参条，边调参数边实时观察壁纸动态反馈。
- **锁屏 + 桌面双支持**
  - 基于原生 Android `WallpaperService` + `EGL14` + `Choreographer` 实现。
  - 桌面支持触摸揉捏与摇晃/倾斜交互；锁屏支持重力与摇晃交互（适配 ColorOS）。

## 技术栈与目录结构

- **语言与框架**：Kotlin 2.0 + Android SDK 35 (`minSdk 26`) + OpenGL ES 3.0 + ViewBinding + Material 3
- **核心模块**：
  - `engine/LiquidPhysicsEngine.kt`：零帧分配 2D 多区域软体弹簧网格、独立谐振器（挤压/拉伸/旋转）与 `72×128` 波动方程水波场
  - `engine/LiquidGlRenderer.kt`：GLES 3.0 全屏着色器、软遮罩采样、折射与高光、环境模糊背景
  - `engine/LiquidSensorController.kt`：线性加速度与重力传感器采集（含死区防抖与降级兼容）
  - `wallpaper/LiquidWallpaperService.kt`：独立渲染线程动态壁纸服务与 0 FPS 自动休眠
  - `ui/LiquidPreviewView.kt`、`ui/MaskBrushController.kt`、`ui/BrushCursorView.kt`：实时预览画布、20 步撤销/重做柔边遮罩画笔与独立区域标注
  - `data/LiquidConfig.kt`、`data/LiquidStorage.kt`：参数配置与原子化壁纸/遮罩本地存储

## 构建与安装

### 环境要求
- JDK 17
- Android SDK (`compileSdk 35`, `build-tools 35.0.0`)
- Gradle 8.9+

### 命令行构建（Windows PowerShell）

```powershell
# 编译 Debug APK
.\scripts\build.ps1 -Task assembleDebug

# 编译并通过 ADB 安装到已连接的手机
.\scripts\build.ps1 -Task assembleDebug -Install
```

或使用标准 Gradle 命令（需在 `local.properties` 配置 `sdk.dir`）：

```bash
gradle assembleDebug
```

编译产物位于 `app/build/outputs/apk/debug/app-debug.apk`。

## 使用说明

1. 打开「液态壁纸」，点击底部 **选图** 导入任意图片（或直接试玩内置液态玻璃背景）。
2. 点击 **涂抹** 划定可晃动区域：
   - 点「清空」后分别涂抹左右两处（或涂成 8 字形），松手后画面会标出 **`1` / `2`** 独立区域圆环。
3. 点击 **调参** 选择「果冻捏捏 / 清澈水波 / 液态玻璃」并微调弹性与阻尼。
4. 点击右上角 **设为壁纸**，在系统预览中同时应用到**桌面和锁屏**即可。

## License

[MIT License](LICENSE)
