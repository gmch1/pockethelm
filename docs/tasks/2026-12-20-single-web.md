# DSH 单一网页界面与 Via 对照

状态：2.0.10（57）已发布

## 需求与验收

去掉手机原生 DSH 界面和 ACP 通路，保留 SSH 配对、网页连接和 Codex。保留历史本地数据，不主动迁移或发送草稿。在同一测试机对比外部浏览器与 App 的网页加载。

## 实现与验证

- Android 的 DSH 仅使用固定的 pockethelm-dsh-web-v1 入口，移除旧原生会话、ACP 客户端、手机队列、旧版切换和对应测试。保留原有 SSH 与连接设置，升级不会清空旧数据，原生草稿和待核对记录无法从新界面访问。仍在使用 2.0.9 的设备不受开发分支影响，未改线上服务路由。
- 基线 27fcb9ec 与当前未提交改动。含临时探针的 Android 源码清单 source.sha256 的 SHA-256 为 f7349f8b972401856323f0d14d65af98a2fe3bb37bbaa9dcbd0e45522303321f。私有证据在 ~/.local/state/pockethelm/single-web/，含 build.log、compat.txt、system-observed.log、app.raw 与浏览器升级事件记录。临时探针已移到证据目录。
- 离线预览构建 assembleRelease、assembleReleaseAndroidTest、testReleaseUnitTest、lintRelease 成功。JVM 192 通过、0 失败、独立 SSH 用例跳过 1 项。Lint 0 错误、13 警告。应用 com.gmch.codexremote.preview 2.0.9-preview.1，APK SHA-256 5ba0f0f5eab2ef25507c3bbe2fd84ac07119f081faf5df5a7c27fcc562c9a247，最终测试 APK 58acd3a1dacf8b49506e6c1631bed0f1caf221877764988dd1da2486ad53fc93。
- 129 Android 13，小米浏览器 17.6.210824 通过临时 ADB 反向端口直连隔离 DSH 0.3.0-rc.1，独立 HOME，不经 PocketHelm。报告 Chromium 100、页面宽 393，Promise.withResolvers 和 AbortSignal.any 均为 undefined。两次观察均显示工作区、标准模式和发送控件，约 20 秒观察到 6 次连接升级请求，间隔关闭。未复现整页纯白。
- 同机 App 通过测试转发加载相同版本、另一个隔离实例。系统 WebView 104，宽 393，正文 296 字符，17 个按钮，18 秒内仅一次升级请求，至测试关闭。5 项通过，覆盖页面启动、兼容接口、空白重载、引擎切换无旧入口、手动断开。未发送模型消息，未验证用户手机和生产账号。

## Review

### R1 白屏原因表述

外部浏览器能显示布局但重复连接。旧内核的缺失接口确实会引起启动错误，无法单凭内核版本推断用户手机白屏的唯一原因。保留按需兼容。


## 发布或完成

- 另跑切换标签保留连接、长时间后台释放连接 2 项均通过。已清理临时反向转发、预览、测试包与 Via，保留原正式包和测试权限。Via 7.6.2 要求先同意第三方协议，未代为接受，未取得 Via 的直开结果。小米浏览器的结果仅适用于该浏览器。
- 预览产物 artifacts/PocketHelm-DSH-single-web-preview.apk。未提交、未上架。

### 2.0.10 正式发布

- 用户要求上架。复核正式源码与单一网页版预览产物的 main 目录文件一致。工作区基线 27fcb9ec，含未提交、新增和删除的最终 android、scripts、server 文件共 185 项，逐文件 SHA-256 映射摘要 4c8bb9722e2f4c43ab65e58a78fb91e6f242456341e56ef0bd58574fd34cf1c6。证据 ~/.local/state/pockethelm/release-2.0.10/ 下 verified-local.json、build.log、seedPairing.txt、verifyPairing.txt、device.txt。
- 正式包离线 assembleRelease、assembleReleaseAndroidTest、testReleaseUnitTest、lintRelease 通过。192 项 JVM 测试通过，1 项独立 SSH 测试跳过，lint 0 错误、12 警告。com.gmch.codexremote 正式签名 SHA-256 54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5，与商店原包一致，不可调试。2.0.10 测试包 SHA-256 8f600f8a03c95c194d0567a30eb86833ef954deb8deb28395b1f83fd4a843ccd。
- 129 用商店原包 2.0.9（56）和对应测试包写入隔离配对，覆盖升级到 2.0.10（57）后验证配对、设备身份和主机信任保留。两项均通过。发布说明首行提示用户升级前处理原生草稿与待核对消息。
- 正式界面用例 5/5 通过，实际 SSH 跳板经测试转发显示登录页，验证兼容脚本、空白提示及加载操作、引擎切换无旧入口、Codex 长按补充。未登录生产账号。测试包与临时转发已清理，权限基线已复查。
- 2026-12-20 12:01（北京时间）原条目已更新。回执与说明、推荐版本、v1/v2 签名及完整公开下载核验通过。artifacts/PocketHelm-2.0.10.apk SHA-256 为 b151a1899af079f1421e6d9618a166dfac62f3a7ebe722318e472efb6b4fcf54，与安装测试的正式包一致。
