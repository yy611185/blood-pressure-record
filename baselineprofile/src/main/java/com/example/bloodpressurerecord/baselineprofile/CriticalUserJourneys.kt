package com.example.bloodpressurerecord.baselineprofile

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Until

internal const val TARGET_PACKAGE = "com.yang.bloodpressure"
private const val UI_TIMEOUT_MILLIS = 5_000L

internal fun MacrobenchmarkScope.startDashboard() {
    pressHome()
    startActivityAndWait()
    requireNode(By.desc("记一次血压"))
}

internal fun MacrobenchmarkScope.runCoreJourneys() {
    tap(By.desc("记一次血压"))
    device.pressBack()
    tap(By.text("历史"))
    repeat(12) { tap(By.desc("上一个月")) }
    tap(By.desc("下一个月"))

    // Detail coverage is optional on a clean benchmark device.
    device.findObject(By.descContains("次测量，可选择"))?.let { day ->
        day.click()
        device.waitForIdle()
        device.findObject(By.descContains("mmHg"))?.let { reading ->
            reading.click()
            device.waitForIdle()
            device.pressBack()
        }
    }
    tap(By.text("趋势"))
    listOf("7天", "30天", "180天", "365天", "全部").forEach { tap(By.text(it)) }
}

private fun MacrobenchmarkScope.requireNode(selector: BySelector) =
    checkNotNull(device.wait(Until.findObject(selector), UI_TIMEOUT_MILLIS)) {
        "Missing benchmark target: $selector"
    }

private fun MacrobenchmarkScope.tap(selector: BySelector) {
    requireNode(selector).click()
    device.waitForIdle()
}
