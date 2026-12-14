# P3 启动与发布包实验

2026-12-13，基线为 P2 检查点 51ca9b1f。保留采集和对照工具。实验代码及两份生成的规则保存在本地检查点 0a1ae79d，默认发布路径维持 P2。

## 测量

API 29 x86_64 只读模拟器，空数据库，R8 Release 副本用相同的本地测试密钥签名。各组在一次性模拟器中重新安装，调用 ProfileInstallReceiver 后执行 speed-profile 编译并核对状态，预热一次。每次 force-stop 后记录 am start -W 的 TotalTime，间隔 3 秒。最后测一次前台 PSS，回桌面 10 秒后测一次后台 PSS。每组十次冷启动。[原始数据](performance-p3-samples.json) 包含设备指纹和全部 60 次采样。

| 测量顺序 | P2 中位数 ms | 实验中位数 ms | 实验变化 |
|---|---:|---:|---:|
| P2 → 双 DEX | 1180.5 | 1079 | −8.6% |
| 单 DEX → P2 | 1164 | 1184.5 | +1.8% |
| P2 → 单 DEX | 1125.5 | 1144.5 | +1.7% |

实验同时改变首帧清理调度和预编译规则，不能分离各自效果。双 DEX 只测了一个顺序，未签名 APK 从 4,693,581 增至 4,841,095 字节，超过本轮选用的 2% 包体告警线。关闭 DEX 重排后包体与基线一致，两轮都未观察到冷启动改善。单 DEX 后台 PSS 分别为 54,109 和 60,562 KiB，对照为 55,649 和 56,477 KiB，变化方向不一致。没有测量电量、真实设备或首页数据完全可用时间。

## 复测

在独立工作副本和专用测试设备上运行。生成任务会写入 app/src/release/generated/baselineProfiles 并影响后续发布构建。启动采集只走首页，导航采集覆盖新增、月份切换和五档趋势。空库不会走详情。原先的新增按钮和月份选择器失效时会静默跳过，现在找不到必需节点会使测试失败。

~~~powershell
.\gradlew.bat :app:generateReleaseBaselineProfile
.\gradlew.bat :app:assembleRelease
python tools/benchmark_p3.py app/build/outputs/apk/release/app-release-unsigned.apk --profiles app/src/release/generated/baselineProfiles
~~~

对比已安装的同签名测试副本时，将 adb 放入 PATH。分别安装两个版本，每次安装后执行下列准备命令，确认广播结果为 1、编译成功。安装和签名由测试环境管理。脚本会校验设备 APK 哈希，停止应用并重新启动，结束后返回桌面。

~~~powershell
adb -s $serial shell am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE -n com.yang.bloodpressure/androidx.profileinstaller.ProfileInstallReceiver
adb -s $serial shell cmd package compile -f -m speed-profile com.yang.bloodpressure
adb -s $serial shell am start -W -n com.yang.bloodpressure/com.example.bloodpressurerecord.MainActivity
Start-Sleep 5
# 基线设备准备好后执行第一条，换为候选包并重复准备后执行第二条
python tools/benchmark_p3.py before.apk --serial $serial --output before.json
python tools/benchmark_p3.py after.apk --serial $serial --baseline before.json --output after.json
~~~

省略 --serial 可仅检查 APK。默认检查 POI 资源和内置 Profile，指定 --profiles 时另查四条应用路径。对照模式下包体增长超过 2% 或启动中位数增长超过 15% 会返回非零退出码。这些是本轮回归告警阈值，判断收益仍需重复对照。以后应分开测量清理调度与 ART 规则，并在真机上确认。

## 第二轮结项

工作区基线 1c5bfca8。首页连续打卡只查询时间戳，按当前时区转换日期并去重。日期集合移至合并配置、统计与明细之前，避免其他流发射时再次扫描全年。今日记录复用自然周分组。启动时容器设置已就绪则跳过旧外观文件的预读，保留旧版回退。首页用 ReportDrawnWhen 在 loading 结束后报告绘制。未改变数据库结构、历史页字段、提醒、后台任务或视觉布局。

API 29 模拟器，Debug 内存 Room，运行 DefaultBloodPressureRepositoryTest.dashboardRecordedDatesMatchCalendarAcrossDstAndRangeBoundaries。纽约时区，包含同时间记录及区间外两条。两种路径交替顺序各计时六次，逐次比对结果。下表为查询、映射及生成日期集合的中位耗时。

| 合成记录数 | 原路径 ms | 新路径 ms | 倍率 |
|---:|---:|---:|---:|
| 100 | 6.04 | 5.45 | 1.11 |
| 5,000 | 14.87 | 10.35 | 1.44 |
| 50,000 | 414.15 | 107.46 | 3.85 |

Release 按上文同一方法对照，基线使用第一轮保留的 P2 发布构建测试副本。两版空库，每组十次。未签名 APK 均为 4,693,581 字节。测试签名副本均为 4,828,872 字节。

| 顺序 | 旧版首帧 ms | 新版首帧 ms | 新版 Fully drawn ms |
|---|---:|---:|---:|
| 旧 → 新 | 1072 | 1003 | 1274.5 |
| 新 → 旧 | 904.5 | 901.5 | 1187 |

[原始采样](performance-p3-round2.json) 中 p3before 为旧版，p32 为新版，rev 为换序组。主机波动大，无法确定稳定冷启动收益。旧版缺少同口径首页绘制信号。PSS 仅每组各取一次。未单独测量首次交互、Compose 重组、数据库打开时间、真机功耗或长期内存，未另做独立代理审计。单元测试 438 通过、2 跳过，Android 仓储、首页布局和血压色条 22 项通过。优化任务到此结束。
