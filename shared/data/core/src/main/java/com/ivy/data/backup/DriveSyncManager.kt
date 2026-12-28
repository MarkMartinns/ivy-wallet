package com.ivy.data.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.ivy.base.legacy.SharedPrefs
import com.ivy.base.threading.DispatchersProvider
import com.ivy.data.DataObserver
import com.ivy.data.DataWriteEvent
import com.ivy.data.db.dao.write.WriteAccountDao
import com.ivy.data.db.dao.write.WriteBudgetDao
import com.ivy.data.db.dao.write.WriteCategoryDao
import com.ivy.data.db.dao.write.WriteLoanDao
import com.ivy.data.db.dao.write.WriteLoanRecordDao
import com.ivy.data.db.dao.write.WritePlannedPaymentRuleDao
import com.ivy.data.db.dao.write.WriteTagAssociationDao
import com.ivy.data.db.dao.write.WriteTagDao
import com.ivy.data.db.dao.write.WriteTransactionDao
import com.ivy.data.db.entity.CategoryEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sincronização do Ivy Wallet com um ficheiro JSON escolhido pelo utilizador
 * através do Storage Access Framework (ex.: um ficheiro no Google Drive),
 * seguindo a mesma lógica do Minhas Finanças:
 *
 * Formato do ficheiro (UTF-8):
 * {"updatedAt": <epochMillis>, "source": "ivy-app",
 *  "resetAt": <epochMillis, opcional>,
 *  "data": { ...IvyWalletCompleteData... }}
 *
 * - Ao abrir, o ficheiro remoto é analisado e fundido ANTES de qualquer
 *   reescrita: registos só no remoto entram no app (upsert por UUID),
 *   registos só locais são mantidos; para o mesmo id, se o ficheiro for
 *   mais recente do que a última sincronização, vence a versão do ficheiro.
 * - Qualquer exportação funde primeiro o remoto, para nunca apagar
 *   edições feitas diretamente no JSON (ex.: pela assistente Ana).
 * - Só reescreve se houver alterações locais novas ou fusão por persistir
 *   (controlado por hash do estado sincronizado).
 * - resetAt maior do que o último aplicado: apaga os dados locais,
 *   recria categorias seed sem contas (ou importa o data que acompanha o
 *   reset), exporta o estado limpo mantendo o resetAt e ignora registos
 *   anteriores ao reset. Fora de um reset, nunca apaga registos do JSON.
 */
@Singleton
class DriveSyncManager @Inject constructor(
    private val backupDataUseCase: BackupDataUseCase,
    private val sharedPrefs: SharedPrefs,
    private val dataObserver: DataObserver,
    private val dispatchersProvider: DispatchersProvider,
    private val transactionWriter: WriteTransactionDao,
    private val accountWriter: WriteAccountDao,
    private val categoryWriter: WriteCategoryDao,
    private val budgetWriter: WriteBudgetDao,
    private val loanWriter: WriteLoanDao,
    private val loanRecordWriter: WriteLoanRecordDao,
    private val plannedPaymentWriter: WritePlannedPaymentRuleDao,
    private val tagWriter: WriteTagDao,
    private val tagAssociationWriter: WriteTagAssociationDao,
    @ApplicationContext private val context: Context,
) {
    enum class SetFileResult { IMPORTED, EXPORTED, FAILED }

    enum class SyncNowResult { SUCCESS, NOT_CONFIGURED, FAILED }

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + dispatchersProvider.io)

    fun isConfigured(): Boolean = syncUri() != null

    private fun syncUri(): Uri? =
        sharedPrefs.getString(KEY_URI, null)?.let { Uri.parse(it) }

    /**
     * Guarda o ficheiro escolhido no seletor (login ou definições).
     * Se já tiver dados, funde-os com o estado local; se estiver
     * vazio/inválido, exporta o estado atual para lá.
     */
    suspend fun setSyncFile(uri: Uri): SetFileResult = mutex.withLock {
        withContext(dispatchersProvider.io) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: Exception) {
                Timber.e(e, "DriveSync: sem permissão persistente para $uri")
            }
            sharedPrefs.putString(KEY_URI, uri.toString())

            val remote = readRemote(uri)
            when {
                remote != null && remote.resetAt > lastResetAt() -> {
                    applyResetLocked(uri, remote)
                    SetFileResult.IMPORTED
                }
                remote != null && remote.hasData -> {
                    importRemote(remote)
                    // Persiste a fusão (registos locais + remotos) no ficheiro.
                    exportLocked(uri, force = true)
                    SetFileResult.IMPORTED
                }
                exportLocked(uri, force = true) -> SetFileResult.EXPORTED
                else -> SetFileResult.FAILED
            }
        }
    }

    /** Chamado ao abrir/resumir o app. Erros são silenciosos. */
    fun syncOnOpenAsync() {
        if (!isConfigured()) return
        scope.launch {
            mutex.withLock {
                try {
                    val uri = syncUri() ?: return@withLock
                    val remote = readRemote(uri)
                    when {
                        remote == null -> exportLocked(uri, force = false)
                        remote.resetAt > lastResetAt() -> applyResetLocked(uri, remote)
                        remote.updatedAt > lastUpdatedAt() && remote.hasData ->
                            importRemote(remote)
                        !remote.hasData -> exportLocked(uri, force = false)
                        else -> Unit // já aplicado; nada a fazer
                    }
                } catch (e: Exception) {
                    Timber.e(e, "DriveSync: falha na sincronização ao abrir")
                }
            }
        }
    }

    /**
     * Sincronização manual com o app aberto (botão de sync):
     * funde o remoto primeiro e exporta alterações locais fundindo o remoto.
     */
    suspend fun syncNow(): SyncNowResult = mutex.withLock {
        withContext(dispatchersProvider.io) {
            val uri = syncUri() ?: return@withContext SyncNowResult.NOT_CONFIGURED
            try {
                val remote = readRemote(uri)
                when {
                    remote == null -> {
                        // Ficheiro vazio/inválido: repõe com o estado local.
                        if (exportLocked(uri, force = true)) {
                            SyncNowResult.SUCCESS
                        } else {
                            SyncNowResult.FAILED
                        }
                    }
                    remote.resetAt > lastResetAt() -> {
                        applyResetLocked(uri, remote)
                        SyncNowResult.SUCCESS
                    }
                    // exportLocked funde o remoto antes de escrever e só
                    // escreve se houver alterações locais ou fusão por persistir.
                    exportLocked(uri, force = false) -> SyncNowResult.SUCCESS
                    else -> SyncNowResult.FAILED
                }
            } catch (e: Exception) {
                Timber.e(e, "DriveSync: falha na sincronização manual")
                SyncNowResult.FAILED
            }
        }
    }

    /** Chamado ao pausar o app. Funde o remoto antes de escrever. */
    fun exportIfChangedAsync() {
        if (!isConfigured()) return
        scope.launch {
            mutex.withLock {
                try {
                    val uri = syncUri() ?: return@withLock
                    if (!exportLocked(uri, force = false)) {
                        withContext(dispatchersProvider.main) {
                            Toast.makeText(
                                context,
                                "Não foi possível guardar no Google Drive",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                } catch (e: Exception) {
                    Timber.e(e, "DriveSync: falha ao exportar")
                }
            }
        }
    }

    private fun lastUpdatedAt(): Long = sharedPrefs.getLong(KEY_LAST_UPDATED_AT, 0L)
    private fun lastResetAt(): Long = sharedPrefs.getLong(KEY_LAST_RESET_AT, 0L)

    private data class RemoteFile(
        val updatedAt: Long,
        val resetAt: Long,
        val dataJson: String,
        val hasData: Boolean,
    )

    private fun readRemote(uri: Uri): RemoteFile? {
        return try {
            val text = context.contentResolver.openInputStream(uri)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                ?.trim()
                ?: return null
            if (text.isEmpty()) return null
            val wrapper = JSONObject(text)
            val data = wrapper.optJSONObject("data") ?: return null
            val hasData = listOf(
                "accounts", "categories", "transactions", "budgets",
                "loans", "plannedPaymentRules", "tags"
            ).any { (data.optJSONArray(it)?.length() ?: 0) > 0 }
            RemoteFile(
                updatedAt = wrapper.optLong("updatedAt", 0L),
                resetAt = wrapper.optLong("resetAt", 0L),
                dataJson = data.toString(),
                hasData = hasData,
            )
        } catch (e: Exception) {
            Timber.e(e, "DriveSync: falha ao ler o ficheiro de sincronização")
            null
        }
    }

    /** Fusão por UUID (upsert): remoto entra, local-only fica. */
    private suspend fun importRemote(remote: RemoteFile) {
        backupDataUseCase.importJson(remote.dataJson)
        sharedPrefs.putLong(KEY_LAST_UPDATED_AT, remote.updatedAt)
        sharedPrefs.putString(KEY_LAST_HASH, hash(backupDataUseCase.generateJsonBackup()))
        dataObserver.post(DataWriteEvent.AllDataChange)
        Timber.i("DriveSync: dados fundidos do remoto (updatedAt=${remote.updatedAt})")
    }

    private suspend fun applyResetLocked(uri: Uri, remote: RemoteFile) {
        Timber.i("DriveSync: a aplicar reset (resetAt=${remote.resetAt})")
        transactionWriter.deleteAll()
        tagAssociationWriter.deleteAll()
        tagWriter.deleteAll()
        loanRecordWriter.deleteAll()
        loanWriter.deleteAll()
        plannedPaymentWriter.deleteAll()
        budgetWriter.deleteAll()
        accountWriter.deleteAll()
        categoryWriter.deleteAll()

        if (remote.hasData && remote.updatedAt >= remote.resetAt) {
            // Dados que acompanham o reset (ex.: contas/categorias novas).
            backupDataUseCase.importJson(remote.dataJson)
        } else {
            categoryWriter.saveMany(seedCategories())
        }

        sharedPrefs.putLong(KEY_LAST_RESET_AT, remote.resetAt)
        sharedPrefs.putLong(KEY_LAST_UPDATED_AT, maxOf(remote.updatedAt, remote.resetAt))
        sharedPrefs.putString(KEY_LAST_HASH, "")
        dataObserver.post(DataWriteEvent.AllDataChange)
        // Exporta o estado limpo mantendo o resetAt no ficheiro.
        exportLocked(uri, force = true)
    }

    private fun seedCategories(): List<CategoryEntity> {
        val seeds = listOf(
            Triple("Alimentação", 0xFF4CAF50.toInt(), "fooddrink"),
            Triple("Contas e serviços", 0xFFF44336.toInt(), "bills"),
            Triple("Transporte", 0xFFFFC107.toInt(), "transport"),
            Triple("Supermercado", 0xFF8BC34A.toInt(), "groceries"),
            Triple("Lazer", 0xFFFF9800.toInt(), "game"),
            Triple("Compras", 0xFF673AB7.toInt(), "shopping"),
            Triple("Saúde", 0xFF9C27B0.toInt(), "health"),
            Triple("Casa", 0xFF009688.toInt(), "house"),
            Triple("Restaurantes", 0xFFFF5722.toInt(), "restaurant"),
            Triple("Trabalho", 0xFF2196F3.toInt(), "work"),
        )
        return seeds.mapIndexed { index, (name, color, icon) ->
            CategoryEntity(
                name = name,
                color = color,
                icon = icon,
                orderNum = index.toDouble(),
                id = UUID.randomUUID(),
            )
        }
    }

    /**
     * Exportação com fusão prévia: se o remoto tiver edições novas
     * (updatedAt maior), importa-as primeiro e só depois escreve o
     * estado fundido, preservando os registos do remoto.
     * Devolve true se escreveu ou se não havia nada para escrever.
     */
    private suspend fun exportLocked(uri: Uri, force: Boolean): Boolean {
        return try {
            val localHashBefore = hash(backupDataUseCase.generateJsonBackup())
            val localChanged =
                localHashBefore != sharedPrefs.getString(KEY_LAST_HASH, null)

            val remote = readRemote(uri)
            if (remote != null && remote.resetAt > lastResetAt()) {
                applyResetLocked(uri, remote)
                return true
            }
            if (remote != null && remote.hasData && remote.updatedAt > lastUpdatedAt()) {
                importRemote(remote)
                if (!localChanged && !force) {
                    // Só havia edições do remoto; já estão aplicadas.
                    return true
                }
                // Havia alterações dos dois lados: escreve a fusão.
            } else if (!force && !localChanged) {
                return true
            }

            val dataJson = backupDataUseCase.generateJsonBackup()
            val now = System.currentTimeMillis()
            val wrapper = JSONObject()
                .put("updatedAt", now)
                .put("source", "ivy-app")
                .put("data", JSONObject(dataJson))
            if (lastResetAt() > 0L) {
                wrapper.put("resetAt", lastResetAt())
            }
            val written = context.contentResolver.openOutputStream(uri, "wt")
                ?.use { out ->
                    out.write(wrapper.toString().toByteArray(Charsets.UTF_8))
                    true
                } ?: false
            if (written) {
                sharedPrefs.putLong(KEY_LAST_UPDATED_AT, now)
                sharedPrefs.putString(KEY_LAST_HASH, hash(dataJson))
                Timber.i("DriveSync: estado fundido exportado (updatedAt=$now)")
            }
            written
        } catch (e: Exception) {
            Timber.e(e, "DriveSync: falha ao escrever o ficheiro de sincronização")
            false
        }
    }

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val KEY_URI = "drive_sync_uri"
        const val KEY_LAST_UPDATED_AT = "drive_sync_last_updated_at"
        const val KEY_LAST_RESET_AT = "drive_sync_last_reset_at"
        const val KEY_LAST_HASH = "drive_sync_last_hash"
    }
}
