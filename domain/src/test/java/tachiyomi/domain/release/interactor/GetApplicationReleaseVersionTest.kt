package tachiyomi.domain.release.interactor

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.release.model.Release
import tachiyomi.domain.release.service.ReleaseService

class GetApplicationReleaseVersionTest {

    private lateinit var releaseService: ReleaseService
    private lateinit var getApplicationRelease: GetApplicationRelease

    @BeforeEach
    fun setUp() {
        releaseService = mockk()
        getApplicationRelease = GetApplicationRelease(releaseService)
    }

    @Test
    fun `downgrade with higher minor segment is not treated as a new version`() {
        getApplicationRelease.isNewVersion(
            isPreview = false,
            commitCount = 0,
            versionName = "v2.0.0",
            versionTag = "v1.9.9",
        ) shouldBe false
    }

    @Test
    fun `shorter new version tag compares safely without IndexOutOfBoundsException`() {
        getApplicationRelease.isNewVersion(
            isPreview = false,
            commitCount = 0,
            versionName = "v1.2.3",
            versionTag = "v1.2",
        ) shouldBe false
    }

    @Test
    fun `longer new version tag with higher trailing segment is treated as newer`() {
        getApplicationRelease.isNewVersion(
            isPreview = false,
            commitCount = 0,
            versionName = "v1.2",
            versionTag = "v1.2.1",
        ) shouldBe true
    }

    @Test
    fun `equal semantic versions with different segment counts return false`() {
        getApplicationRelease.isNewVersion(
            isPreview = false,
            commitCount = 0,
            versionName = "v1.2.0",
            versionTag = "v1.2",
        ) shouldBe false
    }

    @Test
    fun `higher minor version returns true`() {
        getApplicationRelease.isNewVersion(
            isPreview = false,
            commitCount = 0,
            versionName = "v1.2.9",
            versionTag = "v1.10.0",
        ) shouldBe true
    }

    @Test
    fun `malformed or empty version tags return false safely`() {
        for (badTag in listOf("", "v", "v1..2", "release-abc", "v1.2.")) {
            getApplicationRelease.isNewVersion(
                isPreview = false,
                commitCount = 0,
                versionName = "v1.2.3",
                versionTag = badTag,
            ) shouldBe false
        }
    }

    @Test
    fun `preview version handles valid and malformed tags safely`() {
        getApplicationRelease.isNewVersion(
            isPreview = true,
            commitCount = 1500,
            versionName = "r1500",
            versionTag = "r2000",
        ) shouldBe true

        getApplicationRelease.isNewVersion(
            isPreview = true,
            commitCount = 1500,
            versionName = "r1500",
            versionTag = "r1000",
        ) shouldBe false

        getApplicationRelease.isNewVersion(
            isPreview = true,
            commitCount = 1500,
            versionName = "r1500",
            versionTag = "r-invalid",
        ) shouldBe false
    }

    @Test
    fun `await returns NoNewUpdate when remote release is older major with higher minor`() = runTest {
        val release = Release(
            version = "v1.9.9",
            info = "older",
            releaseLink = "https://github.com/hvboq/Yomitori/releases/tag/v1.9.9",
            downloadLink = "https://github.com/hvboq/Yomitori/releases/download/v1.9.9/app.apk",
        )
        coEvery { releaseService.latest(any()) } returns release

        val result = getApplicationRelease.await(
            GetApplicationRelease.Arguments(
                isFoss = false,
                isPreview = false,
                commitCount = 0,
                versionName = "v2.0.0",
                repository = "hvboq/Yomitori",
            ),
        )

        result shouldBe GetApplicationRelease.Result.NoNewUpdate
    }
}
