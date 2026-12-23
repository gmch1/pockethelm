# 手机接续 Web Host 持有的 DeepSeek 会话

状态：已完成，开发机已部署，客户端未上架

## 需求与验收

手机能打开由同一开发机 Web Host 持有的已有会话、看近期文字并在原会话排队。沿用 SSH 配对。保留普通 ACP 的新建、恢复、权限及取消。其他进程的锁不能误接管，断线和失败不能自动重发，手机退出或停止不能中断网页上的其他任务。保留 2.0.7 兼容性。只更新本机 DSH 入口，不上架。

## 实现与验证

- 基于 27fcb9ec，分支 feat/dsh-shared-host。未提交源码及测试（含新增文件，排除任务文档）的逐文件 SHA-256 清单摘要为 ddb6b93056297aadbad47b18bcd4d5bbc55dba9d2c6532b688ebfa42122f26df。私有证据在 ~/.local/state/pockethelm/shared-host/ 的 source.sha256、python.log、build.log、device-first.txt、device.txt。
- scripts/dsh/shared_host.py 在 ACP 明确报告写锁冲突后检查 Unix socket 对端 UID、PID、进程持有的会话锁及历史目录。仅匹配的会话读最近 25 条记录内约 16000 字符，普通 ACP 仍处理新建与未占用的恢复。手机按 followup 发到原会话，通过 run_id 等待最终文字。旧版显示合并文本，新客户端区分用户与助手并替换缓存。其他网页活动需重开刷新，工具过程不实时同步。
- python3 -m unittest discover -s scripts/dsh 共 17 项通过。用隔离目录中的两个真实 ACP 进程加适配层验证其他进程持锁时拒绝、释放后可恢复。模拟 Host 验证单次排队、最终回复、丢失结果不重发和停止隔离。未发送真实付费模型请求，未实测真实模型回复、审批或手机生产账号发送。
- Android 首次构建缺本地签名环境，加载已有签名配置后执行 ./gradlew --offline --max-workers=2 -PpockethelmPreview=true -PpockethelmTestBuildType=release :app:assembleRelease :app:assembleReleaseAndroidTest :app:testReleaseUnitTest。226 项通过、0 失败、1 项独立 SSH 用例跳过。预览 APK 2.0.7-preview.1 SHA-256 为 50da853e40339b2ff7c1df5dce7ee70916ef30124fc2bb5b467af2ac786cee5d，测试包为 254762bf5314108fd313e0685d807c7f9f90cab458c7aa3c98fcd26a052aaa08。
- 129 Android 13 使用 scripts/android/device_test.py --preview --install。首轮锁屏中止，使用管理员入口解锁。首次跑完 24/25，见 R2。修复后重装验证 DshReviewRegressionTest 和 ReadingUiDeviceTest 的占用恢复用例，25/25 通过。界面使用合成状态，验证历史、共享状态和草稿。已清理 com.gmch.codexremote.preview 和测试包，保留正式 2.0.7 与权限基线。

## Review

### R1 共享停止影响其他任务

Web Host 的 cancel 会终止整个会话及队列。适配层不转发共享停止，新客户端隐藏相关按钮，旧客户端收到网页操作提示。模拟验证请求继续跟踪到完成，没有调用 Host cancel。关闭。

### R2 防重发回归用例使用旧提示

DshReviewRegressionTest 第 132 行仍期待“待确认”。首次执行确认零次发送、原单据与草稿保留均通过，改为核对当前完整提示。重跑通过。关闭。

整体 review 通过。git diff --check 通过。

## 发布或完成

2026-12-16 使用 python3 scripts/dsh/install.py --launcher-only --shared-host 更新本机 DSH 入口。已核对部署脚本与源码逐字节相同。实际跳板 SSH 经原路由初始化并列出 47 个会话，当时 23 个由 Web Host 持锁。选其中一个打开，确认返回共享标志与非空历史，关闭手机侧引用后正常退出。未重启 Web Host、改写配对或模型配置。2.0.7 断开重连即可使用兼容入口，手机界面调整未发布。必要时用 --launcher-only --no-shared-host 恢复直连。
