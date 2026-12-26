# 移除系统语音输入

状态为已完成。

## 需求与验收

移除聊天页麦克风和系统识别调用。验证空草稿与输入中均无语音入口，保留新建、停止、附件、引用和普通输入。无发布要求。

## 实现与验证

CodexChat 删除语音入口，ComposerActions 删除 VoiceButton、系统识别请求及回调。ApprovalInteractionTest 验证空草稿没有麦克风且保留新建，运行中输入后可停止，并检查附件和项目引用。保留输入法功能。

基于 ef3c7d1b 及当前工作区。证据目录 ~/.local/state/pockethelm/ux-review/ 下 speech-files 的 SHA-256 为 a852b8a4c0fa5b1d545a256e0a2c62edeebb343275e5f432e2f8d0029d868dbe。speech-build 记录 release 预览构建和 JVM 198 项通过，1 项生产 SSH 测试跳过。speech-device 和 speech-ui 记录 129 Android 13 重装预览包并核验权限，3 项真机测试通过。预览 APK 签名校验通过，SHA-256 为 1323c6d0e7b16d9256521448c8c70afb956d9bb24be188dd0c44d3b020662262。测试包和预览包已清理，正式包保留。

## Review

复查通过。主源码无系统语音识别调用。文件选择和草稿归属检查仍有其他调用，保留。git diff --check 通过。

## 发布或完成

未提交或发布。

## 2.0.19 正式发布

用户随后要求提交上架。已随 2.0.19（66）更新原商店条目，正式包真机回归 52/52 通过，商店下载与实测包一致。详见[发布复核](2026-12-26-architecture-audit.md)。
