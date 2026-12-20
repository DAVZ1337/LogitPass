package com.example.data

import android.util.Base64
import com.example.data.local.CredentialDao
import com.example.data.local.CredentialEntity
import com.example.model.Credential
import com.example.model.CredentialCategory
import com.example.security.CryptoManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class VaultRepository(
    private val dao: CredentialDao,
    private val cryptoManager: CryptoManager
) {

    fun getDecryptedCredentialsFlow(unlockedFlow: Flow<Boolean>? = null): Flow<List<Credential>> {
        val flow = if (unlockedFlow != null) {
            combine(dao.getAllCredentials(), unlockedFlow) { entities, unlocked ->
                if (!unlocked || !cryptoManager.isUnlocked) {
                    emptyList()
                } else {
                    entities.map { decryptEntity(it) }
                }
            }
        } else {
            dao.getAllCredentials().map { entities ->
                if (!cryptoManager.isUnlocked) {
                    emptyList()
                } else {
                    entities.map { decryptEntity(it) }
                }
            }
        }
        return flow.flowOn(Dispatchers.IO)
    }

    suspend fun getAllDecryptedCredentialsList(): List<Credential> = withContext(Dispatchers.IO) {
        if (!cryptoManager.isUnlocked) return@withContext emptyList()
        val entities = dao.getAllCredentialsList()
        entities.map { decryptEntity(it) }
    }

    suspend fun getDecryptedCredentialById(id: String): Credential? = withContext(Dispatchers.IO) {
        if (!cryptoManager.isUnlocked) return@withContext null
        val entity = dao.getCredentialById(id) ?: return@withContext null
        try {
            decryptEntityStrict(entity)
        } catch (e: Exception) {
            // Credencial corrupta o clave distinta: se devuelve null en vez de
            // una credencial con campos vacíos que al guardar sobrescribiría datos.
            null
        }
    }

    suspend fun saveCredential(credential: Credential): String = withContext(Dispatchers.IO) {
        if (!cryptoManager.isUnlocked) {
            throw IllegalStateException("Bóveda bloqueada: clave no disponible")
        }

        val entity = CredentialEntity(
            id = credential.id,
            encryptedTitle = cryptoManager.encryptString(credential.title),
            encryptedUsername = cryptoManager.encryptString(credential.username),
            encryptedPassword = cryptoManager.encryptString(credential.password),
            encryptedUrl = cryptoManager.encryptString(credential.url),
            encryptedNotes = cryptoManager.encryptString(credential.notes),
            encryptedTotpSecret = cryptoManager.encryptString(credential.totpSecret),
            category = credential.category.id,
            isFavorite = credential.isFavorite,
            createdAt = credential.createdAt,
            updatedAt = System.currentTimeMillis()
        )

        dao.insert(entity)
        credential.id
    }

    suspend fun deleteCredential(id: String) = withContext(Dispatchers.IO) {
        dao.deleteById(id)
    }

    suspend fun toggleFavorite(id: String, isFavorite: Boolean) = withContext(Dispatchers.IO) {
        dao.setFavorite(id, isFavorite)
    }

    /**
     * Exportación cifrada real de la bóveda.
     *
     * Formato v2: sobre JSON con KDF (PBKDF2WithHmacSHA256, 600.000
     * iteraciones, salt aleatorio) y carga útil AES-256-GCM cifrada con una
     * clave derivada de [exportPassword]. Sin esa contraseña el fichero no
     * revela ninguna credencial, y puede importarse en otra bóveda/dispositivo
     * con [importVaultJson]. Antes esta función devolvía siempre una lista
     * vacía, lo que hacía perder datos a quien confiara en la exportación.
     */
    suspend fun exportVaultJson(exportPassword: String): String = withContext(Dispatchers.IO) {
        if (!cryptoManager.isUnlocked) throw IllegalStateException("Bóveda bloqueada")
        require(exportPassword.length >= CryptoManager.MIN_MASTER_PASSWORD_LENGTH) {
            "La contraseña de exportación debe tener al menos ${CryptoManager.MIN_MASTER_PASSWORD_LENGTH} caracteres"
        }

        val credentials = dao.getAllCredentialsList().map { decryptEntityStrict(it) }
        val payload = JSONObject().apply {
            put("version", 2)
            put("app", "LogitPass")
            put("exportedAt", System.currentTimeMillis())
            val array = JSONArray()
            for (cred in credentials) {
                array.put(JSONObject().apply {
                    put("id", cred.id)
                    put("title", cred.title)
                    put("username", cred.username)
                    put("password", cred.password)
                    put("url", cred.url)
                    put("notes", cred.notes)
                    put("totpSecret", cred.totpSecret)
                    put("category", cred.category.id)
                    put("isFavorite", cred.isFavorite)
                    put("createdAt", cred.createdAt)
                    put("updatedAt", cred.updatedAt)
                })
            }
            put("credentials", array)
        }

        val salt = cryptoManager.generateSalt()
        val exportKey = cryptoManager.deriveKeyWithSalt(
            exportPassword, salt, CryptoManager.ITERATION_COUNT
        )
        val encryptedPayload = cryptoManager.encryptStringWithKey(payload.toString(), exportKey)

        JSONObject().apply {
            put("app", "LogitPass")
            put("version", 2)
            put("encrypted", true)
            put("kdf", "PBKDF2WithHmacSHA256")
            put("iterations", CryptoManager.ITERATION_COUNT)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("payload", encryptedPayload)
        }.toString(2)
    }

    /**
     * Importa una exportación v2 cifrada en la bóveda desbloqueada actual.
     * Todo se descifra y valida antes de escribir nada; la inserción es una
     * única operación transaccional de Room. Devuelve cuántas credenciales
     * se importaron. Si la contraseña es incorrecta o el fichero está
     * corrupto, lanza excepción sin tocar la bóveda.
     */
    suspend fun importVaultJson(exportJson: String, exportPassword: String): Int =
        withContext(Dispatchers.IO) {
            if (!cryptoManager.isUnlocked) throw IllegalStateException("Bóveda bloqueada")

            val root = JSONObject(exportJson)
            require(root.optString("app") == "LogitPass" && root.optBoolean("encrypted")) {
                "Fichero de exportación no reconocido"
            }
            val iterations = root.optInt("iterations", CryptoManager.ITERATION_COUNT)
            require(iterations in 100_000..2_000_000) { "Parámetros de exportación no válidos" }
            val salt = Base64.decode(root.getString("salt"), Base64.NO_WRAP)
            val exportKey = cryptoManager.deriveKeyWithSalt(exportPassword, salt, iterations)
            // Lanza SecurityException si la contraseña no es correcta (tag GCM).
            val payloadJson = cryptoManager.decryptStringWithKey(root.getString("payload"), exportKey)
            val payload = JSONObject(payloadJson)
            val array = payload.getJSONArray("credentials")

            val now = System.currentTimeMillis()
            val entities = (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                val title = obj.optString("title")
                require(title.isNotBlank()) { "Credencial importada sin título" }
                CredentialEntity(
                    id = obj.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
                    encryptedTitle = cryptoManager.encryptString(title),
                    encryptedUsername = cryptoManager.encryptString(obj.optString("username")),
                    encryptedPassword = cryptoManager.encryptString(obj.optString("password")),
                    encryptedUrl = cryptoManager.encryptString(obj.optString("url")),
                    encryptedNotes = cryptoManager.encryptString(obj.optString("notes")),
                    encryptedTotpSecret = cryptoManager.encryptString(obj.optString("totpSecret")),
                    category = CredentialCategory.fromId(obj.optString("category")).id,
                    isFavorite = obj.optBoolean("isFavorite"),
                    createdAt = obj.optLong("createdAt", now),
                    updatedAt = now
                )
            }

            if (entities.isNotEmpty()) {
                dao.insertAll(entities)
            }
            entities.size
        }

    /**
     * Recifra todas las credenciales de [oldKey] a [newKey].
     *
     * Estricto y atómico: primero se descifra y recifra todo en memoria; si
     * cualquier campo no descifra con la clave antigua se lanza excepción
     * sin haber escrito nada (antes esos campos se guardaban como "" y se
     * perdían). La escritura es un único insertAll transaccional de Room.
     */
    suspend fun reencryptAllCredentials(
        oldKey: javax.crypto.SecretKey,
        newKey: javax.crypto.SecretKey
    ) = withContext(Dispatchers.IO) {
        val entities = dao.getAllCredentialsList()
        val now = System.currentTimeMillis()
        val reencryptedList = entities.map { entity ->
            fun recrypt(cipherText: String): String {
                val plain = cryptoManager.decryptStringWithKey(cipherText, oldKey)
                return cryptoManager.encryptStringWithKey(plain, newKey)
            }
            entity.copy(
                encryptedTitle = recrypt(entity.encryptedTitle),
                encryptedUsername = recrypt(entity.encryptedUsername),
                encryptedPassword = recrypt(entity.encryptedPassword),
                encryptedUrl = recrypt(entity.encryptedUrl),
                encryptedNotes = recrypt(entity.encryptedNotes),
                encryptedTotpSecret = recrypt(entity.encryptedTotpSecret),
                updatedAt = now
            )
        }
        if (reencryptedList.isNotEmpty()) {
            dao.insertAll(reencryptedList)
        }
    }

    /**
     * Comprueba si las credenciales guardadas descifran con la clave de sesión
     * actual. Sirve para detectar una rotación interrumpida: bóveda vacía o
     * todo descifrable devuelve true.
     */
    suspend fun credentialsDecryptableWithSessionKey(): Boolean = withContext(Dispatchers.IO) {
        if (!cryptoManager.isUnlocked) return@withContext false
        val entities = dao.getAllCredentialsList()
        entities.all { entity ->
            try {
                decryptEntityStrict(entity)
                true
            } catch (e: Exception) {
                false
            }
        }
    }

    /** Descifrado para listados: un campo corrupto se muestra vacío, sin tocar datos. */
    fun decryptEntity(entity: CredentialEntity): Credential {
        val title = safeDecrypt(entity.encryptedTitle).ifBlank { "Cuenta sin título" }
        return Credential(
            id = entity.id,
            title = title,
            username = safeDecrypt(entity.encryptedUsername),
            password = safeDecrypt(entity.encryptedPassword),
            url = safeDecrypt(entity.encryptedUrl),
            notes = safeDecrypt(entity.encryptedNotes),
            totpSecret = safeDecrypt(entity.encryptedTotpSecret),
            category = CredentialCategory.fromId(entity.category),
            isFavorite = entity.isFavorite,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt
        )
    }

    /** Descifrado estricto: cualquier fallo lanza excepción. */
    fun decryptEntityStrict(entity: CredentialEntity): Credential {
        return Credential(
            id = entity.id,
            title = cryptoManager.decryptString(entity.encryptedTitle),
            username = cryptoManager.decryptString(entity.encryptedUsername),
            password = cryptoManager.decryptString(entity.encryptedPassword),
            url = cryptoManager.decryptString(entity.encryptedUrl),
            notes = cryptoManager.decryptString(entity.encryptedNotes),
            totpSecret = cryptoManager.decryptString(entity.encryptedTotpSecret),
            category = CredentialCategory.fromId(entity.category),
            isFavorite = entity.isFavorite,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt
        )
    }

    private fun safeDecrypt(cipherText: String): String {
        if (cipherText.isEmpty()) return ""
        return try {
            cryptoManager.decryptString(cipherText)
        } catch (e: Exception) {
            ""
        }
    }
}
