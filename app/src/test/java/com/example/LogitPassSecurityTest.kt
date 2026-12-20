package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.autofill.AutofillMatcher
import com.example.data.VaultRepository
import com.example.data.local.CredentialDao
import com.example.data.local.CredentialEntity
import com.example.model.Credential
import com.example.security.CryptoManager
import com.example.security.PasswordGenerator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** DAO en memoria para probar el repositorio sin Room. */
private class FakeCredentialDao : CredentialDao {
    val store = linkedMapOf<String, CredentialEntity>()
    private val flow = MutableStateFlow<List<CredentialEntity>>(emptyList())

    private fun publish() {
        flow.value = store.values.toList()
    }

    override fun getAllCredentials(): Flow<List<CredentialEntity>> = flow
    override suspend fun getAllCredentialsList(): List<CredentialEntity> = store.values.toList()
    override suspend fun getCredentialById(id: String): CredentialEntity? = store[id]
    override suspend fun insert(credential: CredentialEntity) {
        store[credential.id] = credential; publish()
    }
    override suspend fun insertAll(credentials: List<CredentialEntity>) {
        credentials.forEach { store[it.id] = it }; publish()
    }
    override suspend fun update(credential: CredentialEntity) {
        store[credential.id] = credential; publish()
    }
    override suspend fun delete(credential: CredentialEntity) {
        store.remove(credential.id); publish()
    }
    override suspend fun deleteById(id: String) {
        store.remove(id); publish()
    }
    override suspend fun deleteAll() {
        store.clear(); publish()
    }
    override suspend fun setFavorite(id: String, isFavorite: Boolean) {
        store[id]?.let { store[id] = it.copy(isFavorite = isFavorite) }; publish()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LogitPassSecurityTest {

    private lateinit var context: Context
    private lateinit var crypto: CryptoManager
    private lateinit var dao: FakeCredentialDao
    private lateinit var repository: VaultRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        crypto = CryptoManager(context)
        crypto.resetVault()
        dao = FakeCredentialDao()
        repository = VaultRepository(dao, crypto)
    }

    @Test
    fun `master password shorter than 8 is rejected for new vaults`() {
        assertFalse(crypto.setupVault("Test", "corta12", false))
        assertFalse(crypto.isVaultInitialized)
        assertTrue(crypto.setupVault("Test", "ochoocho", false))
        assertTrue(crypto.isUnlocked)
    }

    @Test
    fun `spaces in master password are preserved, not trimmed`() {
        assertTrue(crypto.setupVault("Test", "  clave con espacios  ", false))
        crypto.lockVault()
        assertFalse(crypto.unlockWithPassword("clave con espacios"))
        assertTrue(crypto.unlockWithPassword("  clave con espacios  "))
    }

    @Test
    fun `wrong password does not unlock`() {
        assertTrue(crypto.setupVault("Test", "ContrasenaCorrecta1!", false))
        crypto.lockVault()
        assertFalse(crypto.unlockWithPassword("ContrasenaIncorrecta1!"))
        assertFalse(crypto.isUnlocked)
        assertTrue(crypto.unlockWithPassword("ContrasenaCorrecta1!"))
    }

    @Test
    fun `biometric without keystore stays disabled instead of broken-enabled`() {
        // En Robolectric no hay AndroidKeyStore: la envoltura no puede
        // completarse y la biometría debe quedar desactivada, no activada rota.
        assertTrue(crypto.setupVault("Test", "ContrasenaCorrecta1!", true))
        assertFalse(crypto.isBiometricEnabled)
        assertTrue(crypto.isUnlocked)
    }

    @Test
    fun `export is encrypted and import round-trips credentials`() = runBlocking {
        assertTrue(crypto.setupVault("Test", "ContrasenaCorrecta1!", false))
        repository.saveCredential(
            Credential(title = "GitHub", username = "davz", password = "secreto-123", url = "https://github.com")
        )
        repository.saveCredential(
            Credential(title = "Banco", username = "yo", password = "otro-secreto-456", notes = "nota privada")
        )

        val exported = repository.exportVaultJson("clave-exportacion-1")
        assertFalse("la exportación no debe contener secretos en claro", exported.contains("secreto-123"))
        assertFalse(exported.contains("otro-secreto-456"))
        assertFalse(exported.contains("nota privada"))

        // Importar con contraseña incorrecta falla sin tocar la bóveda.
        val before = dao.store.size
        try {
            repository.importVaultJson(exported, "clave-equivocada-1")
            fail("debió lanzar excepción con contraseña de exportación incorrecta")
        } catch (expected: Exception) {
            // esperado
        }
        assertEquals(before, dao.store.size)

        // Nueva bóveda distinta: importar recupera las credenciales.
        crypto.resetVault()
        dao.store.clear()
        assertTrue(crypto.setupVault("Nueva", "OtraContrasenaMaestra2!", false))
        val imported = repository.importVaultJson(exported, "clave-exportacion-1")
        assertEquals(2, imported)
        val credentials = repository.getAllDecryptedCredentialsList()
        assertEquals(setOf("GitHub", "Banco"), credentials.map { it.title }.toSet())
        assertEquals("secreto-123", credentials.first { it.title == "GitHub" }.password)
    }

    @Test
    fun `reencrypt aborts without writing when a field does not decrypt`() = runBlocking {
        assertTrue(crypto.setupVault("Test", "ContrasenaCorrecta1!", false))
        repository.saveCredential(Credential(title = "GitHub", password = "secreto-123"))
        val original = dao.store.values.single()
        // Corromper un campo cifrado.
        dao.store[original.id] = original.copy(encryptedPassword = "AAAAcorruptoAAAA")
        val corruptedSnapshot = dao.store.values.single()

        val oldKey = crypto.getActiveSessionKey()!!
        val (newKey, _) = crypto.deriveKeyFromPassword("NuevaContrasenaMaestra3!")
        try {
            repository.reencryptAllCredentials(oldKey, newKey)
            fail("debió abortar ante un campo indescifrable")
        } catch (expected: Exception) {
            // esperado
        }
        // Nada se escribió: la entidad sigue exactamente como estaba.
        assertEquals(corruptedSnapshot, dao.store.values.single())
    }

    @Test
    fun `password rotation with pending record recovers after interruption`() = runBlocking {
        assertTrue(crypto.setupVault("Test", "ContrasenaCorrecta1!", false))
        repository.saveCredential(Credential(title = "GitHub", password = "secreto-123"))

        val oldKey = crypto.getActiveSessionKey()!!
        val (newKey, newSalt) = crypto.deriveKeyFromPassword("NuevaContrasenaMaestra3!")
        assertTrue(crypto.writePendingRotation(newKey, newSalt))
        repository.reencryptAllCredentials(oldKey, newKey)
        // Simular muerte del proceso antes de promover la configuración.
        crypto.lockVault()

        // La contraseña antigua ya no abre la configuración principal con
        // credenciales legibles; la nueva promueve la pendiente.
        assertTrue(crypto.unlockWithPassword("NuevaContrasenaMaestra3!"))
        assertFalse(crypto.hasPendingRotation)
        val credentials = repository.getAllDecryptedCredentialsList()
        assertEquals("secreto-123", credentials.single().password)
    }

    @Test
    fun `autofill matcher is strict`() {
        // Dominio exacto y subdominio.
        assertTrue(AutofillMatcher.matches("GitHub", "https://github.com/login", "com.android.chrome", "github.com"))
        assertTrue(AutofillMatcher.matches("GitHub", "https://github.com", null, "login.github.com"))
        // Paquete por dominio invertido.
        assertTrue(AutofillMatcher.matches("Lo que sea", "https://github.com", "com.github.android", null))
        // Título exacto contra segmento del paquete.
        assertTrue(AutofillMatcher.matches("GitHub", "", "com.github.android", null))
        // Sin coincidencia: no sugerir.
        assertFalse(AutofillMatcher.matches("GitHub", "https://github.com", "com.banco.app", "banco.es"))
        assertFalse(AutofillMatcher.matches("Git", "https://git.example.com", "com.github.android", null))
        assertFalse(AutofillMatcher.matches("Banco", "", "com.android.chrome", "github.com"))
        // Subcadena no basta.
        assertFalse(AutofillMatcher.matches("Hub", "https://hub.com", "com.github.android", null))
    }

    @Test
    fun `passphrase has at least six words`() {
        val passphrase = PasswordGenerator.generatePassphrase(wordCount = 4)
        assertTrue(passphrase.split("-").size >= 6)
        val longer = PasswordGenerator.generatePassphrase(wordCount = 8)
        assertEquals(8, longer.split("-").size)
        assertNotEquals(passphrase, PasswordGenerator.generatePassphrase(wordCount = 4))
    }

    @Test
    fun `generated password respects length and classes`() {
        val password = PasswordGenerator.generatePassword(
            PasswordGenerator.GeneratorConfig(length = 20)
        )
        assertEquals(20, password.length)
        assertTrue(password.any { it.isUpperCase() })
        assertTrue(password.any { it.isLowerCase() })
        assertTrue(password.any { it.isDigit() })
    }
}
