package tachiyomi.core.common.preference

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * 字串加解密抽象（避免 core/common 直接依賴 Android Keystore；實作放 app 層的 SecretCipher）。
 * 兩個方法都**不得拋例外**：空字串回空、非空加密失敗回 null（絕不回傳明文）、解密失敗回 null（當作沒可用值）。
 */
interface StringCrypto {
    /** 明文 → 密文字串（落地用）。空字串回空；非空加密失敗回 null。 */
    fun encrypt(plain: String): String?

    /** 密文字串 → 明文。失敗（金鑰失效/竄改/格式錯）回 null。 */
    fun decrypt(encrypted: String): String?
}

/**
 * 透明加密的字串偏好：對外是個普通的 [Preference]<String>（呼叫端拿到/設定的都是**明文**），
 * 但實際落地在 [backing]（一個存密文的字串偏好）裡的是 [crypto] 加密後的字串。
 *
 * 用途：把 BYOK API key 從明文 SharedPreferences 改成 keystore 加密，
 * 而 UI（EditTextPreference）與所有讀 key 的程式碼**完全不必改**——它們看到的仍是明文。
 *
 * 行為對齊 [AndroidPreference]：
 *  - [get]：解密 backing 的密文；解不開（沒設過/金鑰失效/竄改）→ 回 [defaultValue]。
 *  - [trySet]：把明文加密後寫進 backing；空字串直接清空；加密失敗回 false 並保留既有密文與未遷移舊明文。
 *  - [set]：委派 [trySet]，加密失敗時拋例外，絕不寫入明文。
 *  - [isSet]/[delete]/[key]/[defaultValue]：直接委派 backing（密文存不存在＝key 設沒設）。
 *  - [changes]/[stateIn]：backing 的 flow 逐一 map 過 decrypt（解不開的也回 defaultValue），語義同明文偏好的變更流。
 *
 * 一次性遷移：若提供 [legacyPlaintext]（舊的明文 key 偏好）且其值非空、而 backing 尚未設過，
 * 則在**首次 [get] 或 [isSet]** 時把舊明文加密進 backing、並清掉舊明文（不讓明文殘留磁碟）；
 * 若加密失敗則保留舊明文、不寫入 backing，待下次重試。
 */
class EncryptedStringPreference(
    private val backing: Preference<String>,
    private val crypto: StringCrypto,
    private val defaultValue: String,
    private val legacyPlaintext: Preference<String>? = null,
) : Preference<String> {

    /** 遷移只跑一次（程序內）：避免每次 get/isSet 都檢查舊 key。 */
    private var migrated = false

    override fun key(): String = backing.key()

    override fun defaultValue(): String = defaultValue

    override fun get(): String {
        migrateIfNeeded()
        if (!backing.isSet()) return defaultValue
        return crypto.decrypt(backing.get()) ?: defaultValue
    }

    /**
     * Encrypts and stores [value], or clears the stored value when [value] is empty.
     * Returns false without modifying [backing] or [legacyPlaintext] if encryption fails.
     */
    @Synchronized
    fun trySet(value: String): Boolean {
        if (value.isEmpty()) {
            backing.set("")
            clearLegacyPlaintextIfPresent()
            return true
        }
        val encrypted = try {
            crypto.encrypt(value)
        } catch (_: Exception) {
            null
        } ?: return false
        backing.set(encrypted)
        clearLegacyPlaintextIfPresent()
        return true
    }

    override fun set(value: String) {
        check(trySet(value)) { "Failed to encrypt preference ${backing.key()}" }
    }

    override fun isSet(): Boolean {
        migrateIfNeeded()
        return backing.isSet()
    }

    @Synchronized
    override fun delete() {
        legacyPlaintext?.delete()
        backing.delete()
        migrated = true
    }

    override fun changes(): Flow<String> =
        backing.changes().map { enc -> if (enc.isEmpty()) defaultValue else (crypto.decrypt(enc) ?: defaultValue) }

    override fun stateIn(scope: CoroutineScope): StateFlow<String> =
        changes().stateIn(scope, SharingStarted.Eagerly, get())

    /**
     * 一次性：把舊明文 key 加密搬進 backing、清掉舊明文。只在 backing 還沒密文、且舊明文非空時做一次。
     * 加密失敗（回 null 或拋例外）時不寫入 backing、不刪除舊明文，保留原值供日後重試。
     */
    @Synchronized
    private fun migrateIfNeeded() {
        if (migrated) return
        val legacy = legacyPlaintext
        if (legacy == null) {
            migrated = true
            return
        }
        try {
            if (backing.isSet()) {
                if (legacy.isSet()) legacy.delete()
                migrated = true
                return
            }
            if (!legacy.isSet()) {
                migrated = true
                return
            }
            val old = legacy.get()
            if (old.isNotBlank()) {
                val encrypted = crypto.encrypt(old) ?: return
                backing.set(encrypted)
            }
            legacy.delete()
            migrated = true
        } catch (_: Exception) {
            // 遷移是 best-effort：失敗就維持舊明文（下次再試），不寫入明文、不影響當前 get/isSet 的正確性。
            migrated = false
        }
    }

    private fun clearLegacyPlaintextIfPresent() {
        val legacy = legacyPlaintext
        if (legacy != null) {
            try {
                if (legacy.isSet()) {
                    legacy.delete()
                }
            } catch (_: Exception) {
                migrated = false
                return
            }
        }
        migrated = true
    }
}
