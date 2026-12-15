# Windows 与 Android 互通验收

从仓库根目录运行。使用已联网到 `AndroidWifi` 的专用 Android Studio 模拟器（API 29 以上，原生英文或中文系统）。应用应没有已加入的群组。测试会切换模拟器的 Wi-Fi 和移动网络，并在 Downloads 中生成一个约 1 MiB 的往返校验文件。可用 `-read-only -no-snapshot-load -no-snapshot-save -no-window` 启动临时实例。手机上的普通使用方法见[项目说明](../../README.md)。

先复用本机 SDK、NDK、Gradle 与 Cargo 缓存构建并安装应用与测试包。将下面的序列号换成专用模拟器的实际值。

```powershell
$serial = 'emulator-5570'
$env:CARGO_NET_OFFLINE = 'true'
cargo build --locked --offline -p core --example android_test_relay
.\android-app\gradlew.bat -p android-app --offline assembleDebug assembleDebugAndroidTest
adb -s $serial install -r android-app/app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r android-app/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

在第一个 PowerShell 窗口启动 Windows 测试对端。它创建 Alpha、Beta 和 Gamma 三个群组。Alpha 包含两台逻辑中继。模拟器的 NAT 通过 UDP 端口重定向接收真实协议公告。保持窗口运行，并记下打印的目录。

```powershell
$run = Join-Path (Resolve-Path target) ("android-interop-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $run | Out-Null
Copy-Item target/debug/examples/android_test_relay.exe $run
adb -s $serial emu redir add udp:39724:37020
Write-Output $run
& "$run/android_test_relay.exe" $run 39724
```

在第二个 PowerShell 窗口使用相同的序列号与目录，按顺序运行以下测试。每次输出都应包含 `OK (1 test)`。第二项复用第一项建立的群组来验证进程重启恢复。

```powershell
$serial = 'emulator-5570'
$run = Read-Host '输入第一个窗口打印的目录'
$peers = Get-Content (Join-Path $run relay.json) -Raw | ConvertFrom-Json
$runner = 'org.lanmesh.android.test/androidx.test.runner.AndroidJUnitRunner'
$testArgs = @('-e', 'isolatedEmulator', 'yes', '-e', 'groupA', $peers.groupA,
    '-e', 'groupB', $peers.groupB, '-e', 'groupC', $peers.groupC, '-e', 'peerA', $peers.peerA,
    '-e', 'portPeerA', $peers.portPeerA, '-e', 'portA', $peers.portA, '-e', 'portB', $peers.portB, '-e', 'portC', $peers.portC)

adb -s $serial shell am instrument -w -r @testArgs -e class 'org.lanmesh.android.InteropTest#windowsRelayAndAndroidClient' $runner
adb -s $serial shell am force-stop org.lanmesh.android
adb -s $serial shell am instrument -w -r @testArgs -e class 'org.lanmesh.android.InteropTest#restoresIdentitiesAndStopsAfterLastGroup' $runner
adb -s $serial shell am instrument -w -r @testArgs -e class org.lanmesh.android.GroupNetworkTest $runner
adb -s $serial shell am instrument -w -r -e class org.lanmesh.android.OfficialUpdatesTest $runner
adb -s $serial shell am instrument -w -r @testArgs -e class org.lanmesh.android.AvatarInteropTest $runner
adb -s $serial shell am instrument -w -r @testArgs -e class org.lanmesh.android.MessageNotificationsTest $runner
adb -s $serial emu redir del udp:39724
```

测试覆盖自动发现、粘贴 Windows 邀请、改名、草稿、私聊未读、回到最新消息、断网重发和退出群组。在一个群离线时统一改名，由另一个观察设备读取两个群的成员列表。重启后复用保存的两个群组身份，再加入第三群核对昵称。

网络策略测试注入公司 Wi-Fi、移动网络、家庭 Wi-Fi 的系统通知，通过两个 TCP 代理统计 JNI 实际拨号次数。更新测试在设备上读取本地清单样本，验证启动限频、手动检查与损坏包拒绝。若在调试应用的私有 cache 目录放入同包名、更高版本的签名 APK，命名为 `wrong.apk`（其他签名）和 `upgrade.apk`（当前调试签名），还会验证签名拒绝和接受。模拟器允许此应用安装未知来源应用时，测试还会打开系统安装确认并取消。

头像测试使用两条 Android Leaf 会话与两台 Windows 测试中继，核对同名成员、群头像清空、PNG 文件字节和上限从 2 降至 1 后的边界。界面测试按头像颜色核对群聊和私聊中的文本、图片与文件气泡。

消息通知测试需要解锁的专用模拟器。测试会授予通知权限，使用真实群聊、私聊和多分片文件，核对头像、摘要、静默通道和锁屏隐藏标志。测试会展开通知栏，分别点击私聊和群聊，验证只清除目标会话的未读消息，并在设置中切换消息提醒和内容预览。

文件测试先用一个约 32 MiB 的临时文件验证暂存中与分片发送中停止，再确认另一份文件可以正常收发。双向补片完成后用系统文件选择器导出，校验 SHA256，并另外检查损坏文件的提示与复制错误。结束后在第一个窗口按 Ctrl+C 停止中继，并关闭专用模拟器。
