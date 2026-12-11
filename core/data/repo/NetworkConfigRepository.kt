package core.data.repo

import android.util.Log
import androidx.annotation.VisibleForTesting
import core.common.DispatcherProvider
import core.database.dao.NetworkConfigDao
import core.database.entity.NetworkConfigEntity
import core.security.CredentialCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * 网络配置Repo。密码在写入口统一加密、在读取路径统一解密；
 * DAO 层仍保持 TEXT 列不变，旧明文数据无 enc:v1: 前缀可继续读取。
 *
 * 解密失败时保留原存值并标记 decryptFailed，由 UI 警示并阻断覆盖保存。
 */
class NetworkConfigRepository(
    private val dao: NetworkConfigDao,
    private val dispatcherProvider: DispatcherProvider,
    private val credentialCipher: CredentialCipher
) {
    companion object {
        private const val TAG = "NetworkConfigRepository"
    }
    fun observeAll(): Flow<List<NetworkConfigEntity>> =
        dao.observeAll()
            .map { entities -> entities.map { it.withDecryptedPassword() } }
            .flowOn(dispatcherProvider.io)

    // 仅加密切到 IO；DAO 调用保持在调用方上下文，以便参与 Room 事务（事务线程约束）
    suspend fun add(entity: NetworkConfigEntity): Long {
        val encrypted = withContext(dispatcherProvider.io) { entity.withEncryptedPassword() }
        return dao.insert(encrypted)
    }

    suspend fun update(entity: NetworkConfigEntity) {
        val encrypted = withContext(dispatcherProvider.io) { entity.withEncryptedPassword() }
        dao.update(encrypted)
    }

    suspend fun delete(id: Long) = withContext(dispatcherProvider.io) { dao.delete(id) }

    suspend fun getAll(): List<NetworkConfigEntity> = withContext(dispatcherProvider.io) {
        val all = ArrayList<NetworkConfigEntity>(64)
        var afterId = 0L
        val pageSize = 100
        while (true) {
            val page = dao.getAfterId(afterId = afterId, limit = pageSize)
            if (page.isEmpty()) break
            all.addAll(page.map { it.withDecryptedPassword() })
            afterId = page.last().id
        }
        all
    }

    suspend fun getById(id: Long): NetworkConfigEntity? = withContext(dispatcherProvider.io) {
        dao.getById(id)?.withDecryptedPassword()
    }

    suspend fun clearAll() = dao.clearAll()

    /**
     * 一次性迁移：把历史明文密码（无 enc:v1: 前缀）重加密写回。幂等。
     */
    suspend fun migrateLegacyPlaintextIfNeeded() =
        migrateLegacyPlaintextIfNeeded(
            isEncrypted = credentialCipher::hasEncryptedPrefix,
            encrypt = { credentialCipher.encrypt(it) }
        )

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    suspend fun migrateLegacyPlaintextIfNeeded(
        isEncrypted: (String) -> Boolean,
        encrypt: suspend (String) -> String
    ) = withContext(dispatcherProvider.io) {
        var afterId = 0L
        val pageSize = 100
        while (true) {
            coroutineContext.ensureActive()
            val page = dao.getAfterId(afterId = afterId, limit = pageSize)
            if (page.isEmpty()) break
            page.forEach { entity ->
                coroutineContext.ensureActive()
                try {
                    val stored = entity.password
                    if (stored.isBlank() || isEncrypted(stored)) return@forEach
                    val encrypted = encrypt(stored)
                    val updated = dao.updatePasswordIfUnchanged(
                        id = entity.id,
                        expectedStored = stored,
                        encrypted = encrypted
                    )
                    if (updated > 0) {
                        Log.d(TAG, "credential_migrated id=${entity.id}")
                    } else {
                        // 读取后用户已改密码/行已变化：不重试，等待下次幂等迁移。
                        Log.d(TAG, "credential_migration_skipped id=${entity.id}")
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (error: Exception) {
                    // 只记录类别与 ID，不输出凭据或完整行。
                    Log.w(TAG, "credential_migration_failed id=${entity.id} err=${error.javaClass.simpleName}")
                }
            }
            afterId = page.last().id
        }
    }

    private fun NetworkConfigEntity.withEncryptedPassword(): NetworkConfigEntity =
        // 已是密文（如导入的备份）直接保留，避免二次加密导致永久不可解
        if (credentialCipher.isEncrypted(password)) this
        else copy(password = credentialCipher.encrypt(password))

    private fun NetworkConfigEntity.withDecryptedPassword(): NetworkConfigEntity {
        val decrypted = runCatching { credentialCipher.decrypt(password) }
        return if (decrypted.isSuccess) {
            copy(password = decrypted.getOrThrow())
        } else {
            Log.w(TAG, "credential_decrypt_failed id=$id host=$host err=${decrypted.exceptionOrNull()?.javaClass?.simpleName}")
            this.apply { decryptFailed = true }
        }
    }
}
