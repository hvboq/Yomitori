package eu.kanade.tachiyomi.crash

import android.app.ApplicationExitInfo
import android.os.Process
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class NativeCrashReporterTest {
    @Test
    fun `a process kill alone does not trigger the native crash screen`() {
        NativeCrashReporter.isReportableExit(ApplicationExitInfo.REASON_SIGNALED, Process.SIGNAL_KILL) shouldBe false
        NativeCrashReporter.isReportableExit(ApplicationExitInfo.REASON_CRASH_NATIVE, Process.SIGNAL_KILL) shouldBe true
        NativeCrashReporter.isReportableExit(ApplicationExitInfo.REASON_SIGNALED, 11) shouldBe true // SIGSEGV
        NativeCrashReporter.isReportableExit(ApplicationExitInfo.REASON_LOW_MEMORY, 0) shouldBe false
    }
}
