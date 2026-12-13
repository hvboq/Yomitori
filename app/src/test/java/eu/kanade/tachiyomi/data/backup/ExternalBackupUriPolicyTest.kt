package eu.kanade.tachiyomi.data.backup

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

@OptIn(ExperimentalSerializationApi::class)
class ExternalBackupUriPolicyTest {

    @Test
    fun `rejects null uri, query or fragment spoofing, and unsupported schemes`() = temporary { appDir ->
        val context = mockAppContext(appDir)

        ExternalBackupUriPolicy.isSafeExternalBackupUri(context, null, { MY_UID }) shouldBe false

        val fragmentSpoofed = mockUri(
            scheme = "file",
            path = "/data/user/0/$PACKAGE_NAME/shared_prefs/prefs.xml",
            rawString = "file:///data/user/0/$PACKAGE_NAME/shared_prefs/prefs.xml#.tachibk",
        )
        ExternalBackupUriPolicy.isSafeExternalBackupUri(context, fragmentSpoofed, { MY_UID }) shouldBe false

        val querySpoofed = mockUri(
            scheme = "content",
            authority = "com.external.files",
            path = "/shared_prefs/prefs.xml",
            rawString = "content://com.external.files/shared_prefs/prefs.xml?x=.tachibk",
        )
        ExternalBackupUriPolicy.isSafeExternalBackupUri(context, querySpoofed, { MY_UID }) shouldBe false

        for (badScheme in listOf("http", "https", "javascript", "intent", null)) {
            val uri = mockUri(scheme = badScheme, authority = "example.invalid", path = "/backup.tachibk")
            ExternalBackupUriPolicy.isSafeExternalBackupUri(context, uri, { MY_UID }) shouldBe false
        }
    }

    @Test
    fun `rejects self-owned content providers while allowing external content providers`() = temporary { appDir ->
        val context = mockAppContext(appDir)

        val ownFileProvider = mockUri(
            scheme = "content",
            authority = "$PACKAGE_NAME.provider",
            path = "/int_files/backup.tachibk",
        )
        ExternalBackupUriPolicy.isSafeExternalBackupUri(context, ownFileProvider, { MY_UID }) shouldBe false

        val userPrefixedOwnProvider = mockUri(
            scheme = "content",
            authority = "0@$PACKAGE_NAME.provider",
            path = "/cache_files/backup.tachibk",
        )
        ExternalBackupUriPolicy.isSafeExternalBackupUri(context, userPrefixedOwnProvider, { MY_UID }) shouldBe false

        val sameUidProvider = mockUri(
            scheme = "content",
            authority = "$PACKAGE_NAME.debugprovider",
            path = "/export/backup.tachibk",
        )
        ExternalBackupUriPolicy.isSafeExternalBackupUri(
            context = context,
            uri = sameUidProvider,
            myUidProvider = { MY_UID },
            providerOwnershipResolver = {
                ExternalBackupUriPolicy.ProviderOwnership(packageName = "other.pkg", uid = MY_UID)
            },
        ) shouldBe false

        val samePackageProvider = mockUri(
            scheme = "content",
            authority = "custom.authority",
            path = "/export/backup.tachibk",
        )
        ExternalBackupUriPolicy.isSafeExternalBackupUri(
            context = context,
            uri = samePackageProvider,
            myUidProvider = { MY_UID },
            providerOwnershipResolver = {
                ExternalBackupUriPolicy.ProviderOwnership(packageName = PACKAGE_NAME, uid = OTHER_UID)
            },
        ) shouldBe false

        val blankAuthority = mockUri(scheme = "content", authority = "   ", path = "/backup.tachibk")
        ExternalBackupUriPolicy.isSafeExternalBackupUri(context, blankAuthority, { MY_UID }) shouldBe false

        val externalUnresolved = mockUri(
            scheme = "content",
            authority = "com.android.externalstorage.documents",
            path = "/document/primary:Downloads/backup.tachibk",
        )
        ExternalBackupUriPolicy.isSafeExternalBackupUri(context, externalUnresolved, { MY_UID }) shouldBe true

        val externalResolved = mockUri(
            scheme = "content",
            authority = "com.external.filemanager.provider",
            path = "/files/Backup.TACHIBK",
        )
        ExternalBackupUriPolicy.isSafeExternalBackupUri(
            context = context,
            uri = externalResolved,
            myUidProvider = { MY_UID },
            providerOwnershipResolver = {
                ExternalBackupUriPolicy.ProviderOwnership(packageName = "com.external.filemanager", uid = OTHER_UID)
            },
        ) shouldBe true
    }

    @Test
    fun `rejects restricted file paths, app private directories, and symlinks while allowing external files`() {
        temporary { root ->
            val appDir = File(root, "app-private").apply { mkdirs() }
            val externalDir = File(root, "external-downloads").apply { mkdirs() }
            val context = mockAppContext(appDir)

            val restrictedPaths = listOf(
                "/data/data/$PACKAGE_NAME/files/backup.tachibk",
                "/data/user/0/$PACKAGE_NAME/files/backup.tachibk",
                "/data/user_de/0/$PACKAGE_NAME/backup.tachibk",
                "/proc/self/fd/backup.tachibk",
                "/dev/backup.tachibk",
            )
            for (path in restrictedPaths) {
                val uri = mockUri(scheme = "file", path = path)
                ExternalBackupUriPolicy.isSafeExternalBackupUri(context, uri, { MY_UID }) shouldBe false
            }

            val privateFiles = listOf(
                File(context.dataDir, "root.tachibk"),
                File(context.filesDir, "inner.tachibk"),
                File(context.cacheDir, "cached.tachibk"),
                File(context.noBackupFilesDir, "nobackup.tachibk"),
                File(context.codeCacheDir, "codecache.tachibk"),
            )
            for (privateFile in privateFiles) {
                privateFile.parentFile?.mkdirs()
                privateFile.writeBytes(byteArrayOf(1, 2, 3))
                val uri = mockUri(scheme = "file", path = privateFile.absolutePath)
                ExternalBackupUriPolicy.isSafeExternalBackupUri(context, uri, { MY_UID }) shouldBe false
            }

            val externalBackup = File(externalDir, "safe.tachibk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val externalUri = mockUri(scheme = "file", path = externalBackup.absolutePath)
            ExternalBackupUriPolicy.isSafeExternalBackupUri(context, externalUri, { MY_UID }) shouldBe true

            val symlinkToPrivate = File(externalDir, "link-private.tachibk").toPath()
            Files.createSymbolicLink(symlinkToPrivate, privateFiles.first().toPath())
            val privateLinkUri = mockUri(scheme = "file", path = symlinkToPrivate.toAbsolutePath().toString())
            ExternalBackupUriPolicy.isSafeExternalBackupUri(context, privateLinkUri, { MY_UID }) shouldBe false

            val symlinkToExternal = File(externalDir, "link-external.tachibk").toPath()
            Files.createSymbolicLink(symlinkToExternal, externalBackup.toPath())
            val externalLinkUri = mockUri(scheme = "file", path = symlinkToExternal.toAbsolutePath().toString())
            ExternalBackupUriPolicy.isSafeExternalBackupUri(context, externalLinkUri, { MY_UID }) shouldBe false

            val dirSymlink = File(externalDir, "dir-link").toPath()
            Files.createSymbolicLink(dirSymlink, context.filesDir.toPath())
            val throughDirLink = File(dirSymlink.toFile(), "inner.tachibk")
            val throughDirUri = mockUri(scheme = "file", path = throughDirLink.absolutePath)
            ExternalBackupUriPolicy.isSafeExternalBackupUri(context, throughDirUri, { MY_UID }) shouldBe false
        }
    }

    @Test
    fun `BackupDecoder opens regular file URIs and rejects file symlinks with IOException`() = temporary { root ->
        val regularFile = File(root, "valid.tachibk")
        val payload = ProtoBuf.encodeToByteArray(
            Backup.serializer(),
            Backup(
                backupManga = emptyList(),
                backupPreferences = listOf(BackupPreference("fixture", StringPreferenceValue("ok"))),
            ),
        )
        regularFile.writeBytes(payload)

        val symlinkPath = File(root, "symlink.tachibk").toPath()
        Files.createSymbolicLink(symlinkPath, regularFile.toPath())

        val resolver = mockk<ContentResolver>(relaxed = true)
        val context = mockk<Context>(relaxed = true) {
            every { contentResolver } returns resolver
            every { getString(any()) } answers { "res:${firstArg<Int>()}" }
        }
        val decoder = BackupDecoder(context = context, parser = ProtoBuf)

        val regularUri = mockUri(scheme = "file", path = regularFile.absolutePath)
        decoder.decode(regularUri).backupPreferences.single().key shouldBe "fixture"

        val symlinkUri = mockUri(scheme = "file", path = symlinkPath.toAbsolutePath().toString())
        shouldThrow<IOException> { decoder.decode(symlinkUri) }

        val blankPathUri = mockUri(scheme = "file", path = "")
        shouldThrow<IOException> { decoder.decode(blankPathUri) }
    }

    @Suppress("DEPRECATION")
    private fun mockAppContext(appDir: File): Context {
        val pm = mockk<PackageManager>(relaxed = true) {
            every { resolveContentProvider(any(), any<Int>()) } returns null
        }
        return mockk<Context>(relaxed = true) {
            every { packageName } returns PACKAGE_NAME
            every { packageManager } returns pm
            every { dataDir } returns appDir
            every { filesDir } returns File(appDir, "files").apply { mkdirs() }
            every { cacheDir } returns File(appDir, "cache").apply { mkdirs() }
            every { noBackupFilesDir } returns File(appDir, "no_backup").apply { mkdirs() }
            every { codeCacheDir } returns File(appDir, "code_cache").apply { mkdirs() }
        }
    }

    private fun mockUri(
        scheme: String?,
        authority: String? = null,
        path: String? = null,
        rawString: String = "${scheme.orEmpty()}://${authority.orEmpty()}${path.orEmpty()}",
    ): Uri = mockk {
        every { this@mockk.scheme } returns scheme
        every { this@mockk.authority } returns authority
        every { this@mockk.path } returns path
        every { this@mockk.toString() } returns rawString
    }

    private fun temporary(block: (File) -> Unit) {
        val root = Files.createTempDirectory("external-backup-uri-policy-").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private companion object {
        const val PACKAGE_NAME = "app.yomitori.yakuyomi"
        const val MY_UID = 10_234
        const val OTHER_UID = 10_999
    }
}
