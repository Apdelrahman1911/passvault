package com.passvault.provider

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.dao.CredentialDao
import com.passvault.core.database.entity.CredentialRecordEntity
import com.passvault.core.database.entity.PasswordHistoryRecordEntity
import com.passvault.core.database.repository.CredentialRepositoryImpl
import com.passvault.core.domain.model.Credential
import org.koin.dsl.module

internal data class RowVersion(val row: CredentialRecordEntity?, val tags: Set<String>)

internal suspend fun CredentialDao.version(id: String) =
    RowVersion(getById(id), getTagCrossRefsForCredential(id).map { it.tagId }.toSet())

/** The regular repository acquires its session lease first. Check the row inside its final DAO write transaction. */
internal class CheckedDao(
    private val database: VaultDatabase,
    private val id: String,
    private val version: RowVersion,
    private val current: suspend () -> Boolean,
) : CredentialDao by database.credentialDao() {
    override suspend fun updateCredentialWithTagsAndHistory(
        entity: CredentialRecordEntity, tagIds: List<String>, history: PasswordHistoryRecordEntity?,
        requiredVaultFormatVersion: Int?, requireExisting: Boolean,
    ) {
        val dao = database.credentialDao()
        database.useWriterConnection { writer ->
            writer.immediateTransaction {
                check(id == entity.id && dao.version(id) == version && current())
                dao.updateCredentialWithTagsAndHistory(
                    entity, tagIds, history, requiredVaultFormatVersion, requireExisting,
                )
                check(current())
            }
        }
    }
}

internal fun interface ProviderWriter {
    suspend fun save(credential: Credential, version: RowVersion, current: suspend () -> Boolean)
}

internal val providerModule = module {
    single<ProviderWriter> {
        val database = get<VaultDatabase>()
        ProviderWriter { record, version, current ->
            val repository = CredentialRepositoryImpl(
                CheckedDao(database, record.id.value, version, current),
                get(), get(), get(), get(), get(), get(), get(),
            )
            repository.save(record).getOrThrow()
        }
    }
    single<ProviderPort> { RepositoryProviderPort(get(), get(), get(), get(), get(), get(), get()) }
}
