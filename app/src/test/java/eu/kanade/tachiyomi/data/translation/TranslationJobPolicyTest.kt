package eu.kanade.tachiyomi.data.translation

import androidx.work.WorkInfo
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class TranslationJobPolicyTest {

    @Test
    fun `foreground service timeout stop skips immediate retry even with active work`() {
        TranslationJob.shouldRetryAfterStop(
            isStopped = true,
            stopReason = WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT,
            hasActiveWork = true,
        ) shouldBe false
    }

    @Test
    fun `preemption stop retries when active work remains`() {
        TranslationJob.shouldRetryAfterStop(
            isStopped = true,
            stopReason = WorkInfo.STOP_REASON_PREEMPT,
            hasActiveWork = true,
        ) shouldBe true
    }

    @Test
    fun `stopped without active work or not stopped does not retry`() {
        TranslationJob.shouldRetryAfterStop(
            isStopped = true,
            stopReason = WorkInfo.STOP_REASON_PREEMPT,
            hasActiveWork = false,
        ) shouldBe false
        TranslationJob.shouldRetryAfterStop(
            isStopped = false,
            stopReason = WorkInfo.STOP_REASON_NOT_STOPPED,
            hasActiveWork = true,
        ) shouldBe false
    }
}
