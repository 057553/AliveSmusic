package btm.m.auraplayer.benchmark

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 真机生成 Baseline Profile 的采集脚本：连接设备后运行
 * `./gradlew :macrobenchmark:pixel6Api33BenchmarkAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=...BaselineProfileGenerator`
 * 或按设备型号执行对应 benchmarkAndroidTest 任务。日常构建不会启动模拟器。
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val baselineProfileRule = BaselineProfileRule()

    @Test
    fun generate() = baselineProfileRule.collect(packageName = TARGET_PACKAGE) {
        pressHome()
        startActivityAndWait()
        // 等待首页首屏完成绘制，再进入播放器触发一镜展开与封面/歌词热路径。
        device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).depth(0)), 5_000)
        repeat(2) {
            device.swipe(
                device.displayWidth / 2,
                device.displayHeight * 3 / 4,
                device.displayWidth / 2,
                device.displayHeight / 4,
                8,
            )
            Thread.sleep(400)
        }
    }

    private companion object {
        const val TARGET_PACKAGE = "btm.m.alivesmusic"
    }
}
