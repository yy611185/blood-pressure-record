# P2 图表、报告和备份

本地对照检查点为 `checkpoint/p1-dac44aa5`。P1 已有趋势索引、原生文字断行和 PDF 预览缓存。本轮沿用这些实现。

## 趋势图

同一图表在可见数据下标、采样预算、选中点和曲线类型都相同时复用上一次采样结果，平移和缩放仍使用当前视口重绘坐标。更换数据源时按索引对象身份失效。大量高风险点和断线端点仍可能突破像素预算，优先保留信息。

主机 JVM 的 `TrendChartIndexP2Test` 使用 100,000 个合成点。200 次相同窗口的血压采样逐次计算共 34.95 ms，复用后共 0.214 ms。另对 200 个不同窗口逐个比较采样下标，每个窗口可见 50,000 个点，采样耗时中位数 0.104 ms，P95 为 0.210 ms，P99 为 0.269 ms。第二轮复测中，相同窗口共耗时 40.41 ms 和 0.244 ms，移动窗口的 P95 为 0.194 ms。这些计时不含 Compose、坐标绘制、GPU 或实际显示，不能据此断言达到 120 FPS。

当各项极值与单次读数完全相同时，六个极值数组复用已有读数数组。100,000 点时按每个 Int 占 4 字节计算，少分配 2,400,000 字节数组内容。测试同时检查真实范围值、脉搏缺测、同一时间多条记录、选中点和高风险点。

## PDF 报告

摘要在填满后停止测量后续备注。最后一条多测量一行，以区分刚好填满和未显示完整。365 条短备注的测试要求摘要只测量 5 个前缀，365 条明细均保留。

预览缓存上限为 16 MiB 且最多 4 页。1200 像素宽的 A4 页面约占 7.8 MiB，通常保留 2 页。缓存之外，当前显示和正在渲染的位图也占用内存。页面渲染与关闭串行执行，取消后尚未交给界面的位图会被回收，缓存淘汰不回收仍可能正在展示的位图。

恢复滚动位置时，若首页已看过但在屏幕外，会重新渲染并验证原文件的首页。新生成的文件必须重新预览。失败时保留页面重试入口，禁用输出。横屏日期弹窗在提交无效范围后滚动至错误提示。

## 备份

仅为旧表记录建立去重映射，读到相同 ID 的正式记录时删除旧记录。分卷只按时间和 ID 排序一次。读数顺序写出时跳过随机访问索引构建。仍保留跨卷一致快照以支持暂停与重试，未验证整个应用的峰值堆变化。

## 验证命令

在横屏 API 29 模拟器运行。测试数据为合成样本。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:connectedDebugAndroidTest `
    '-Pandroid.testInstrumentationRunnerArguments.package=com.example.bloodpressurerecord.data,com.example.bloodpressurerecord.ui.history,com.example.bloodpressurerecord.export.report,com.example.bloodpressurerecord.ui.report' `
    '-Pandroid.testInstrumentationRunnerArguments.denseSessions=50000'
```

图表采样计时在 `app/build/test-results/testDebugUnitTest` 下的 `TrendChartIndexP2Test` XML 中。对照测试检查结果一致性，不把主机耗时设为固定通过阈值。
