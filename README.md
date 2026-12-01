# OPPO 健康音乐控制去黑名单（LSPosed 模块）

基于 **Xposed API + DexKit**，动态定位 OPPO 健康中的 `MCS_Blacklist`（音乐传输/控制黑名单），在 App 升级后无需手动修改混淆类名即可自动适配。

## 原理说明
1. **自动定位（抗 R8 混淆与版本更新）**：
   - 使用 DexKit 根据稳定字符串特征（`"MCS_Blacklist"`、`"packageName"`、`"sp_music_transfer"`）自动查找目标类、配置解析方法、集合字段以及构造方法签名。
   - 按目标 APK 的大小和修改时间缓存解析结果到 `cache/oppo_health_mcs_blacklist_hook.properties`，仅在 OPPO 健康更新后重新扫描一次。
2. **双保险清除黑名单**：
   - Hook 构造方法：在 R8 水平类合并场景下，通过校验集合内是否包含默认黑名单包名（如 `tv.danmaku.bili`、`com.duowan.kiwi` 等）精准识别黑名单实例，不依赖易变的 `classId`（如当前版本的 `12`），并将其清空。
   - Hook 云端配置解析方法：直接拦截返回，防止异步下发的新黑名单重新写入。
3. **修复无标题/空元数据音乐控件不推送**：
   - 通过 DexKit 定位 `isEmptyMetadata(MediaMetadata)`，强制返回 `false`，避免空元数据导致不回复手表、清空播放状态或丢弃回调。
   - 通过 DexKit 定位 `createPlayInfo(MediaMetadata, packageName, appName, ...)`，当标题为空时自动以应用名称（兜底包名）作为标题填充，确保手表正常展示音乐控制卡片。

## 编译与使用
1. 用 Android Studio 打开本项目，或在命令行执行 `./gradlew assembleRelease`（或 `assembleDebug`）。
2. 安装生成的 APK，在 **LSPosed** 中启用模块并勾选 **OPPO 健康（`com.heytap.health`）**。
3. 强行停止并重新启动 OPPO 健康，可在 LSPosed 日志中看到 `[OppoHealthNoMusicBlacklist]` 相关输出。
