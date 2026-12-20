package com.example.security

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.security.keystore.UserNotAuthenticatedException
import android.util.Base64
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * Gestor criptográfico de LogitPass.
 *
 * - AES-256-GCM (IV de 96 bits, etiqueta de 128 bits) para credenciales y canary.
 * - PBKDF2WithHmacSHA256 con 600.000 iteraciones y salt de 32 bytes para la clave maestra.
 * - Desbloqueo biométrico: la clave maestra se envuelve con una clave AES de Android
 *   Keystore (no exportable) que exige autenticación del usuario reciente
 *   (biometría fuerte o credencial del dispositivo). Nunca se guarda material de
 *   envoltura en texto plano; el esquema antiguo ("device_entropy") se migra al
 *   primer desbloqueo biométrico correcto y se borra.
 * - Compatibilidad: bóvedas creadas con iteraciones antiguas (100k/6M) o con
 *   espacios al principio/final de la contraseña siguen desbloqueando, sin
 *   reescribir la configuración (reescribirla sin recifrar dejaba las
 *   credenciales ilegibles). Las bóvedas nuevas exigen 8+ caracteres y la
 *   contraseña se usa tal cual, sin recortar espacios.
 * - Rotación de contraseña con registro "pendiente": si el proceso muere entre
 *   recifrar la base de datos y promover la nueva configuración, desbloquear
 *   con la contraseña nueva promueve la configuración pendiente.
 */
class CryptoManager(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("logitpass_crypto_prefs", Context.MODE_PRIVATE)
    private val secureRandom = SecureRandom()
    private val securityConfigFile = File(context.filesDir, "logitpass_vault_config.json")

    companion object {
        @Volatile
        private var activeSessionKey: SecretKey? = null

        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_ALGORITHM = "AES"
        private const val DERIVATION_ALGORITHM = "PBKDF2WithHmacSHA256"
        const val ITERATION_COUNT = 600_000
        const val MIN_MASTER_PASSWORD_LENGTH = 8
        private const val KEY_LENGTH_BITS = 256
        private const val IV_LENGTH_BYTES = 12
        private const val TAG_LENGTH_BITS = 128
        private const val SALT_LENGTH_BYTES = 32

        private const val PREF_IS_INITIALIZED = "pref_is_initialized"
        private const val PREF_SALT = "pref_salt"
        private const val PREF_ITERATIONS = "pref_iterations"
        private const val PREF_CANARY_ENCRYPTED = "pref_canary_encrypted"
        private const val PREF_KEY_VERIFIER = "pref_key_verifier"
        private const val PREF_VAULT_NAME = "pref_vault_name"
        private const val PREF_BIOMETRIC_ENABLED = "pref_biometric_enabled"
        private const val PREF_BIOMETRIC_WRAPPED_KEY = "pref_biometric_wrapped_key"
        private const val PREF_BIOMETRIC_IV = "pref_biometric_iv"
        private const val PREF_BIOMETRIC_SCHEME = "pref_biometric_scheme"
        private const val PREF_LEGACY_DEVICE_ENTROPY = "device_entropy"
        private const val PREF_FAILED_ATTEMPTS = "pref_failed_attempts"
        private const val PREF_PENDING_SALT = "pref_pending_salt"
        private const val PREF_PENDING_CANARY = "pref_pending_canary"
        private const val PREF_PENDING_VERIFIER = "pref_pending_verifier"

        private const val SCHEME_KEYSTORE_V2 = "keystore_v2"
        private const val KEYSTORE_ALIAS = "logitpass_biometric_wrapping_key_v2"
        private const val AUTH_VALIDITY_SECONDS = 30

        private const val STABLE_CANARY_TOKEN = "LOGIT_PASS_VERIFIED_SECURE_TOKEN_V6"
    }

    init {
        syncStorage()
    }

    /**
     * Sincroniza SharedPreferences y el fichero interno de configuración para que
     * una actualización de la app no pierda la configuración de la bóveda.
     * El fichero nunca contiene material de envoltura biométrica en claro: solo
     * la clave ya envuelta por Keystore y su IV.
     */
    @Synchronized
    private fun syncStorage() {
        try {
            val hasPrefSalt = prefs.getString(PREF_SALT, null) != null
            val hasFile = securityConfigFile.exists() && securityConfigFile.length() > 0

            if (!hasPrefSalt && hasFile) {
                val json = JSONObject(securityConfigFile.readText(Charsets.UTF_8))
                prefs.edit()
                    .putBoolean(PREF_IS_INITIALIZED, true)
                    .putString(PREF_SALT, json.optString("salt", ""))
                    .putInt(PREF_ITERATIONS, json.optInt("iterations", ITERATION_COUNT))
                    .putString(PREF_CANARY_ENCRYPTED, json.optString("canary", ""))
                    .putString(PREF_KEY_VERIFIER, json.optString("verifier", ""))
                    .putString(PREF_VAULT_NAME, json.optString("vault_name", "Bóveda Principal"))
                    .putBoolean(PREF_BIOMETRIC_ENABLED, json.optBoolean("biometric", false))
                    .putString(PREF_BIOMETRIC_WRAPPED_KEY, json.optString("bio_key", null))
                    .putString(PREF_BIOMETRIC_IV, json.optString("bio_iv", null))
                    .putString(PREF_BIOMETRIC_SCHEME, json.optString("bio_scheme", null))
                    .commit()
            } else if (hasPrefSalt && !hasFile) {
                persistToFile()
            }
        } catch (e: Exception) {
            // Configuración ilegible: no se inventa nada; la bóveda pedirá contraseña
            // y fallará de forma segura si los datos no cuadran.
        }
    }

    /** Escribe la configuración actual de preferencias en el fichero interno. */
    @Synchronized
    private fun persistToFile() {
        try {
            val json = JSONObject().apply {
                put("salt", prefs.getString(PREF_SALT, "") ?: "")
                put("iterations", prefs.getInt(PREF_ITERATIONS, ITERATION_COUNT))
                put("canary", prefs.getString(PREF_CANARY_ENCRYPTED, "") ?: "")
                put("verifier", prefs.getString(PREF_KEY_VERIFIER, "") ?: "")
                put("vault_name", vaultName)
                put("biometric", isBiometricEnabled)
                prefs.getString(PREF_BIOMETRIC_WRAPPED_KEY, null)?.let { put("bio_key", it) }
                prefs.getString(PREF_BIOMETRIC_IV, null)?.let { put("bio_iv", it) }
                prefs.getString(PREF_BIOMETRIC_SCHEME, null)?.let { put("bio_scheme", it) }
                put("updated_at", System.currentTimeMillis())
            }
            securityConfigFile.writeText(json.toString(), Charsets.UTF_8)
        } catch (e: Exception) {
            // Las preferencias ya están confirmadas con commit(); el fichero es respaldo.
        }
    }

    val isVaultInitialized: Boolean
        get() {
            syncStorage()
            return prefs.getBoolean(PREF_IS_INITIALIZED, false) &&
                    prefs.getString(PREF_SALT, null) != null
        }

    val isUnlocked: Boolean
        get() = activeSessionKey != null

    val isBiometricEnabled: Boolean
        get() = prefs.getBoolean(PREF_BIOMETRIC_ENABLED, false)

    val vaultName: String
        get() = prefs.getString(PREF_VAULT_NAME, "Bóveda Principal") ?: "Bóveda Principal"

    /** true si hay una rotación de contraseña interrumpida por recuperar. */
    val hasPendingRotation: Boolean
        get() = prefs.getString(PREF_PENDING_SALT, null) != null

    fun getActiveSessionKey(): SecretKey? = activeSessionKey

    fun setActiveSessionKey(key: SecretKey) {
        activeSessionKey = key
    }

    fun generateSalt(): ByteArray = ByteArray(SALT_LENGTH_BYTES).apply { secureRandom.nextBytes(this) }

    /**
     * Inicializa la bóveda. La contraseña se usa tal cual (sin recortar) y debe
     * tener al menos [MIN_MASTER_PASSWORD_LENGTH] caracteres.
     * La biometría solo queda activada si la envoltura Keystore se completa
     * (requiere autenticación reciente); si no, queda desactivada y puede
     * activarse después desde Ajustes, nunca "activada pero rota".
     */
    fun setupVault(vaultName: String, masterPassword: String, enableBiometric: Boolean): Boolean {
        if (masterPassword.length < MIN_MASTER_PASSWORD_LENGTH) return false

        return try {
            val salt = generateSalt()
            val derivedKey = deriveKey(masterPassword.toCharArray(), salt, ITERATION_COUNT)
            val canaryEncrypted = encryptInternal(STABLE_CANARY_TOKEN.toByteArray(Charsets.UTF_8), derivedKey)
            val keyVerifier = computeKeyVerifier(derivedKey, salt)
            val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
            val vName = vaultName.trim().ifBlank { "Bóveda Principal" }

            var bioKey: String? = null
            var bioIv: String? = null
            if (enableBiometric) {
                val wrapped = wrapKeyForBiometric(derivedKey)
                if (wrapped != null) {
                    bioKey = wrapped.first
                    bioIv = wrapped.second
                }
            }
            val biometricActive = bioKey != null && bioIv != null

            val editor = prefs.edit()
                .putBoolean(PREF_IS_INITIALIZED, true)
                .putString(PREF_VAULT_NAME, vName)
                .putString(PREF_SALT, saltB64)
                .putInt(PREF_ITERATIONS, ITERATION_COUNT)
                .putString(PREF_CANARY_ENCRYPTED, canaryEncrypted)
                .putString(PREF_KEY_VERIFIER, keyVerifier)
                .putBoolean(PREF_BIOMETRIC_ENABLED, biometricActive)
                .remove(PREF_LEGACY_DEVICE_ENTROPY)
                .remove(PREF_PENDING_SALT)
                .remove(PREF_PENDING_CANARY)
                .remove(PREF_PENDING_VERIFIER)
                .putInt(PREF_FAILED_ATTEMPTS, 0)

            if (biometricActive) {
                editor.putString(PREF_BIOMETRIC_WRAPPED_KEY, bioKey)
                editor.putString(PREF_BIOMETRIC_IV, bioIv)
                editor.putString(PREF_BIOMETRIC_SCHEME, SCHEME_KEYSTORE_V2)
            } else {
                editor.remove(PREF_BIOMETRIC_WRAPPED_KEY)
                editor.remove(PREF_BIOMETRIC_IV)
                editor.remove(PREF_BIOMETRIC_SCHEME)
            }

            if (!editor.commit()) return false
            persistToFile()
            activeSessionKey = derivedKey
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Desbloqueo con contraseña maestra. Prueba primero las iteraciones
     * guardadas y la variante con espacios recortados por compatibilidad con
     * bóvedas antiguas. Sin iteraciones guardadas se prueban las históricas
     * (600k, 100k, 6M). Nunca reescribe la configuración
     * al desbloquear: la clave de sesión es la que descifra las credenciales
     * existentes tal como están.
     * Intentos fallidos repetidos se espacian con una espera creciente.
     */
    fun unlockWithPassword(masterPasswordRaw: String): Boolean {
        syncStorage()
        applyUnlockThrottle()

        val candidates = linkedSetOf<String>()
        if (masterPasswordRaw.isNotEmpty()) candidates.add(masterPasswordRaw)
        val trimmed = masterPasswordRaw.trim()
        if (trimmed.isNotEmpty()) candidates.add(trimmed)

        // 1) Configuración principal.
        val mainKey = tryUnlockWithConfig(
            candidates = candidates,
            saltBase64 = prefs.getString(PREF_SALT, null),
            canaryEncrypted = prefs.getString(PREF_CANARY_ENCRYPTED, null),
            storedVerifier = prefs.getString(PREF_KEY_VERIFIER, null),
            storedIterations = if (prefs.contains(PREF_ITERATIONS)) {
                prefs.getInt(PREF_ITERATIONS, ITERATION_COUNT)
            } else {
                null
            }
        )
        if (mainKey != null) {
            activeSessionKey = mainKey
            resetFailedAttempts()
            return true
        }

        // 2) Rotación interrumpida: la base de datos ya se recifró con la clave
        // nueva pero la configuración principal aún es la antigua. Si la
        // contraseña introducida es la nueva, se promueve la pendiente.
        if (hasPendingRotation) {
            val pendingKey = tryUnlockWithConfig(
                candidates = candidates,
                saltBase64 = prefs.getString(PREF_PENDING_SALT, null),
                canaryEncrypted = prefs.getString(PREF_PENDING_CANARY, null),
                storedVerifier = prefs.getString(PREF_PENDING_VERIFIER, null),
                storedIterations = ITERATION_COUNT
            )
            if (pendingKey != null) {
                promotePendingRotation(pendingKey)
                activeSessionKey = pendingKey
                resetFailedAttempts()
                return true
            }
        }

        registerFailedAttempt()
        return false
    }

    private fun tryUnlockWithConfig(
        candidates: Set<String>,
        saltBase64: String?,
        canaryEncrypted: String?,
        storedVerifier: String?,
        storedIterations: Int?
    ): SecretKey? {
        if (saltBase64.isNullOrBlank()) return null
        val salt = try {
            Base64.decode(saltBase64, Base64.NO_WRAP)
        } catch (e: Exception) {
            return null
        }

        // Si las iteraciones guardadas constan, son las que se usaron al crear
        // la bóveda: probar solo esas hace que una contraseña incorrecta
        // cueste una derivación, no cuatro (la de 6M tardaba muchísimo).
        // Solo sin dato guardado se prueban las iteraciones históricas.
        val iterationCandidates = if (storedIterations != null && storedIterations > 0) {
            linkedSetOf(storedIterations)
        } else {
            linkedSetOf(ITERATION_COUNT, 100_000, 6_000_000)
        }

        for (candidate in candidates) {
            for (iter in iterationCandidates) {
                try {
                    val derivedKey = deriveKey(candidate.toCharArray(), salt, iter)
                    if (verifyKey(derivedKey, salt, canaryEncrypted, storedVerifier)) {
                        return derivedKey
                    }
                } catch (e: Exception) {
                    // Siguiente candidato.
                }
            }
        }
        return null
    }

    private fun verifyKey(
        key: SecretKey,
        salt: ByteArray,
        canaryEncrypted: String?,
        storedVerifier: String?
    ): Boolean {
        // La etiqueta AES-GCM válida ya prueba que la clave es la correcta.
        if (!canaryEncrypted.isNullOrBlank()) {
            val decrypted = decryptInternal(canaryEncrypted, key)
            if (decrypted != null && decrypted.isNotEmpty()) return true
        }
        if (!storedVerifier.isNullOrBlank()) {
            val expected = try {
                Base64.decode(storedVerifier, Base64.NO_WRAP)
            } catch (e: Exception) {
                return false
            }
            val actual = MessageDigest.getInstance("SHA-256").apply {
                update(key.encoded)
                update(salt)
            }.digest()
            if (MessageDigest.isEqual(expected, actual)) return true
        }
        return false
    }

    private fun applyUnlockThrottle() {
        val fails = prefs.getInt(PREF_FAILED_ATTEMPTS, 0)
        if (fails < 3) return
        val delaySeconds = minOf(1L shl minOf(fails - 3, 5), 30L)
        try {
            Thread.sleep(delaySeconds * 1000)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun registerFailedAttempt() {
        val fails = prefs.getInt(PREF_FAILED_ATTEMPTS, 0)
        prefs.edit().putInt(PREF_FAILED_ATTEMPTS, fails + 1).apply()
    }

    private fun resetFailedAttempts() {
        if (prefs.getInt(PREF_FAILED_ATTEMPTS, 0) != 0) {
            prefs.edit().putInt(PREF_FAILED_ATTEMPTS, 0).apply()
        }
    }

    /**
     * Desbloqueo biométrico. Debe llamarse justo después de un BiometricPrompt
     * correcto: la clave Keystore exige autenticación reciente.
     * Si la envoltura es del esquema antiguo, se migra a Keystore en este
     * momento (la ventana de autenticación está abierta) y se borra el
     * material antiguo; si la migración no es posible, la biometría se
     * desactiva en vez de dejar el esquema inseguro.
     */
    fun unlockWithBiometric(): Boolean {
        return try {
            syncStorage()
            if (!isBiometricEnabled) return false
            val wrappedKeyB64 = prefs.getString(PREF_BIOMETRIC_WRAPPED_KEY, null) ?: return false
            val ivB64 = prefs.getString(PREF_BIOMETRIC_IV, null) ?: return false
            val scheme = prefs.getString(PREF_BIOMETRIC_SCHEME, null)

            val key = if (scheme == SCHEME_KEYSTORE_V2) {
                unwrapKeyFromKeystore(wrappedKeyB64, ivB64)
            } else {
                unwrapKeyLegacy(wrappedKeyB64, ivB64)
            } ?: return false

            val saltBase64 = prefs.getString(PREF_SALT, null)
            val salt = saltBase64?.let {
                try { Base64.decode(it, Base64.NO_WRAP) } catch (e: Exception) { null }
            } ?: return false

            val verified = verifyKey(
                key = key,
                salt = salt,
                canaryEncrypted = prefs.getString(PREF_CANARY_ENCRYPTED, null),
                storedVerifier = prefs.getString(PREF_KEY_VERIFIER, null)
            )
            if (!verified) return false

            if (scheme != SCHEME_KEYSTORE_V2) {
                migrateBiometricToKeystore(key)
            }

            activeSessionKey = key
            resetFailedAttempts()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun migrateBiometricToKeystore(masterKey: SecretKey) {
        val wrapped = wrapKeyForBiometric(masterKey)
        val editor = prefs.edit().remove(PREF_LEGACY_DEVICE_ENTROPY)
        if (wrapped != null) {
            editor.putString(PREF_BIOMETRIC_WRAPPED_KEY, wrapped.first)
                .putString(PREF_BIOMETRIC_IV, wrapped.second)
                .putString(PREF_BIOMETRIC_SCHEME, SCHEME_KEYSTORE_V2)
                .putBoolean(PREF_BIOMETRIC_ENABLED, true)
        } else {
            // Sin migración posible no se conserva el esquema antiguo inseguro.
            editor.remove(PREF_BIOMETRIC_WRAPPED_KEY)
                .remove(PREF_BIOMETRIC_IV)
                .remove(PREF_BIOMETRIC_SCHEME)
                .putBoolean(PREF_BIOMETRIC_ENABLED, false)
        }
        editor.commit()
        persistToFile()
    }

    /**
     * Activa o desactiva la biometría. Al activar exige sesión desbloqueada y
     * autenticación reciente (la pantalla muestra el BiometricPrompt antes);
     * devuelve false si la envoltura no se pudo completar, dejando la
     * biometría desactivada en vez de activada pero inútil.
     */
    fun setBiometricEnabled(enabled: Boolean): Boolean {
        if (!enabled) {
            val ok = prefs.edit()
                .putBoolean(PREF_BIOMETRIC_ENABLED, false)
                .remove(PREF_BIOMETRIC_WRAPPED_KEY)
                .remove(PREF_BIOMETRIC_IV)
                .remove(PREF_BIOMETRIC_SCHEME)
                .remove(PREF_LEGACY_DEVICE_ENTROPY)
                .commit()
            if (ok) persistToFile()
            return ok
        }

        val sessionKey = activeSessionKey ?: return false
        val wrapped = wrapKeyForBiometric(sessionKey) ?: run {
            prefs.edit()
                .putBoolean(PREF_BIOMETRIC_ENABLED, false)
                .remove(PREF_BIOMETRIC_WRAPPED_KEY)
                .remove(PREF_BIOMETRIC_IV)
                .remove(PREF_BIOMETRIC_SCHEME)
                .remove(PREF_LEGACY_DEVICE_ENTROPY)
                .commit()
            persistToFile()
            return false
        }

        val ok = prefs.edit()
            .putBoolean(PREF_BIOMETRIC_ENABLED, true)
            .putString(PREF_BIOMETRIC_WRAPPED_KEY, wrapped.first)
            .putString(PREF_BIOMETRIC_IV, wrapped.second)
            .putString(PREF_BIOMETRIC_SCHEME, SCHEME_KEYSTORE_V2)
            .remove(PREF_LEGACY_DEVICE_ENTROPY)
            .commit()
        if (ok) persistToFile()
        return ok
    }

    fun lockVault() {
        activeSessionKey = null
    }

    /** Restablece la bóveda: borra configuración, envoltura y clave Keystore. */
    fun resetVault() {
        activeSessionKey = null
        prefs.edit().clear().commit()
        if (securityConfigFile.exists()) {
            securityConfigFile.delete()
        }
        deleteKeystoreKey()
    }

    /** Deriva una clave desde una contraseña con salt nuevo (rotación). Sin recortar. */
    fun deriveKeyFromPassword(password: String): Pair<SecretKey, ByteArray> {
        val salt = generateSalt()
        val key = deriveKey(password.toCharArray(), salt, ITERATION_COUNT)
        return Pair(key, salt)
    }

    /** Deriva una clave con salt e iteraciones dados (exportación cifrada). */
    fun deriveKeyWithSalt(password: String, salt: ByteArray, iterations: Int): SecretKey =
        deriveKey(password.toCharArray(), salt, iterations)

    /**
     * Registra la configuración de la clave nueva como "pendiente" antes de
     * recifrar la base de datos, para poder recuperarse si el proceso muere
     * a mitad de la rotación.
     */
    fun writePendingRotation(newKey: SecretKey, newSalt: ByteArray): Boolean {
        return try {
            val canaryEncrypted = encryptInternal(STABLE_CANARY_TOKEN.toByteArray(Charsets.UTF_8), newKey)
            val keyVerifier = computeKeyVerifier(newKey, newSalt)
            prefs.edit()
                .putString(PREF_PENDING_SALT, Base64.encodeToString(newSalt, Base64.NO_WRAP))
                .putString(PREF_PENDING_CANARY, canaryEncrypted)
                .putString(PREF_PENDING_VERIFIER, keyVerifier)
                .commit()
        } catch (e: Exception) {
            false
        }
    }

    fun clearPendingRotation() {
        prefs.edit()
            .remove(PREF_PENDING_SALT)
            .remove(PREF_PENDING_CANARY)
            .remove(PREF_PENDING_VERIFIER)
            .commit()
    }

    private fun promotePendingRotation(pendingKey: SecretKey) {
        val saltB64 = prefs.getString(PREF_PENDING_SALT, null) ?: return
        val canary = prefs.getString(PREF_PENDING_CANARY, null) ?: return
        val verifier = prefs.getString(PREF_PENDING_VERIFIER, null) ?: return

        // La envoltura biométrica antigua envuelve la clave anterior: ya no vale.
        val editor = prefs.edit()
            .putString(PREF_SALT, saltB64)
            .putInt(PREF_ITERATIONS, ITERATION_COUNT)
            .putString(PREF_CANARY_ENCRYPTED, canary)
            .putString(PREF_KEY_VERIFIER, verifier)
            .remove(PREF_PENDING_SALT)
            .remove(PREF_PENDING_CANARY)
            .remove(PREF_PENDING_VERIFIER)

        val rewrapped = if (isBiometricEnabled) wrapKeyForBiometric(pendingKey) else null
        if (rewrapped != null) {
            editor.putString(PREF_BIOMETRIC_WRAPPED_KEY, rewrapped.first)
                .putString(PREF_BIOMETRIC_IV, rewrapped.second)
                .putString(PREF_BIOMETRIC_SCHEME, SCHEME_KEYSTORE_V2)
                .putBoolean(PREF_BIOMETRIC_ENABLED, true)
        } else if (isBiometricEnabled) {
            editor.remove(PREF_BIOMETRIC_WRAPPED_KEY)
                .remove(PREF_BIOMETRIC_IV)
                .remove(PREF_BIOMETRIC_SCHEME)
                .remove(PREF_LEGACY_DEVICE_ENTROPY)
                .putBoolean(PREF_BIOMETRIC_ENABLED, false)
        }
        editor.commit()
        persistToFile()
    }

    /** Foto de la configuración actual para poder revertir una rotación fallida. */
    data class VaultConfigSnapshot(
        val salt: String?,
        val iterations: Int,
        val canary: String?,
        val verifier: String?,
        val biometricEnabled: Boolean,
        val bioWrappedKey: String?,
        val bioIv: String?,
        val bioScheme: String?
    )

    fun snapshotConfig(): VaultConfigSnapshot = VaultConfigSnapshot(
        salt = prefs.getString(PREF_SALT, null),
        iterations = prefs.getInt(PREF_ITERATIONS, ITERATION_COUNT),
        canary = prefs.getString(PREF_CANARY_ENCRYPTED, null),
        verifier = prefs.getString(PREF_KEY_VERIFIER, null),
        biometricEnabled = isBiometricEnabled,
        bioWrappedKey = prefs.getString(PREF_BIOMETRIC_WRAPPED_KEY, null),
        bioIv = prefs.getString(PREF_BIOMETRIC_IV, null),
        bioScheme = prefs.getString(PREF_BIOMETRIC_SCHEME, null)
    )

    fun restoreConfig(snapshot: VaultConfigSnapshot, sessionKey: SecretKey?) {
        val editor = prefs.edit()
            .putString(PREF_SALT, snapshot.salt)
            .putInt(PREF_ITERATIONS, snapshot.iterations)
            .putString(PREF_CANARY_ENCRYPTED, snapshot.canary)
            .putString(PREF_KEY_VERIFIER, snapshot.verifier)
            .putBoolean(PREF_BIOMETRIC_ENABLED, snapshot.biometricEnabled)
            .putString(PREF_BIOMETRIC_WRAPPED_KEY, snapshot.bioWrappedKey)
            .putString(PREF_BIOMETRIC_IV, snapshot.bioIv)
            .putString(PREF_BIOMETRIC_SCHEME, snapshot.bioScheme)
            .remove(PREF_PENDING_SALT)
            .remove(PREF_PENDING_CANARY)
            .remove(PREF_PENDING_VERIFIER)
        editor.commit()
        persistToFile()
        activeSessionKey = sessionKey
    }

    /**
     * Promueve la clave nueva a configuración principal tras recifrar la base
     * de datos. Si la biometría estaba activada pero no se puede reenvolver la
     * clave nueva (sin autenticación reciente), se desactiva en vez de dejar
     * una envoltura de la clave antigua que nunca desbloquearía.
     */
    fun updateVaultKey(newKey: SecretKey, newSalt: ByteArray): Boolean {
        return try {
            val canaryEncrypted = encryptInternal(STABLE_CANARY_TOKEN.toByteArray(Charsets.UTF_8), newKey)
            val keyVerifier = computeKeyVerifier(newKey, newSalt)
            val saltB64 = Base64.encodeToString(newSalt, Base64.NO_WRAP)

            val editor = prefs.edit()
                .putString(PREF_SALT, saltB64)
                .putInt(PREF_ITERATIONS, ITERATION_COUNT)
                .putString(PREF_CANARY_ENCRYPTED, canaryEncrypted)
                .putString(PREF_KEY_VERIFIER, keyVerifier)
                .remove(PREF_PENDING_SALT)
                .remove(PREF_PENDING_CANARY)
                .remove(PREF_PENDING_VERIFIER)

            if (isBiometricEnabled) {
                val wrapped = wrapKeyForBiometric(newKey)
                if (wrapped != null) {
                    editor.putString(PREF_BIOMETRIC_WRAPPED_KEY, wrapped.first)
                        .putString(PREF_BIOMETRIC_IV, wrapped.second)
                        .putString(PREF_BIOMETRIC_SCHEME, SCHEME_KEYSTORE_V2)
                        .putBoolean(PREF_BIOMETRIC_ENABLED, true)
                } else {
                    editor.remove(PREF_BIOMETRIC_WRAPPED_KEY)
                        .remove(PREF_BIOMETRIC_IV)
                        .remove(PREF_BIOMETRIC_SCHEME)
                        .remove(PREF_LEGACY_DEVICE_ENTROPY)
                        .putBoolean(PREF_BIOMETRIC_ENABLED, false)
                }
            }

            if (!editor.commit()) return false
            persistToFile()
            activeSessionKey = newKey
            true
        } catch (e: Exception) {
            false
        }
    }

    fun encryptString(plainText: String): String {
        if (plainText.isEmpty()) return ""
        val key = activeSessionKey ?: throw IllegalStateException("Bóveda bloqueada: clave de cifrado no disponible en memoria")
        return encryptInternal(plainText.toByteArray(Charsets.UTF_8), key)
    }

    fun decryptString(cipherTextBase64: String): String {
        if (cipherTextBase64.isEmpty()) return ""
        val key = activeSessionKey ?: throw IllegalStateException("Bóveda bloqueada: clave de descifrado no disponible en memoria")
        val decryptedBytes = decryptInternal(cipherTextBase64, key)
            ?: throw SecurityException("No se pudo descifrar el elemento. Clave inválida o datos no conformes.")
        return String(decryptedBytes, Charsets.UTF_8)
    }

    fun encryptStringWithKey(plainText: String, key: SecretKey): String {
        if (plainText.isEmpty()) return ""
        return encryptInternal(plainText.toByteArray(Charsets.UTF_8), key)
    }

    fun decryptStringWithKey(cipherTextBase64: String, key: SecretKey): String {
        if (cipherTextBase64.isEmpty()) return ""
        val decryptedBytes = decryptInternal(cipherTextBase64, key)
            ?: throw SecurityException("Error de descifrado con clave")
        return String(decryptedBytes, Charsets.UTF_8)
    }

    private fun encryptInternal(data: ByteArray, key: SecretKey): String {
        val iv = ByteArray(IV_LENGTH_BYTES).apply { secureRandom.nextBytes(this) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        val cipherBytes = cipher.doFinal(data)
        val combined = ByteBuffer.allocate(IV_LENGTH_BYTES + cipherBytes.size)
            .put(iv)
            .put(cipherBytes)
            .array()
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptInternal(base64Payload: String, key: SecretKey): ByteArray? {
        return try {
            val combined = Base64.decode(base64Payload, Base64.NO_WRAP)
            if (combined.size < IV_LENGTH_BYTES) return null
            val buffer = ByteBuffer.wrap(combined)
            val iv = ByteArray(IV_LENGTH_BYTES)
            buffer.get(iv)
            val cipherBytes = ByteArray(buffer.remaining())
            buffer.get(cipherBytes)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
            cipher.doFinal(cipherBytes)
        } catch (e: Exception) {
            null
        }
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKey {
        val keySpec = PBEKeySpec(password, salt, iterations, KEY_LENGTH_BITS)
        try {
            val factory = SecretKeyFactory.getInstance(DERIVATION_ALGORITHM)
            val keyBytes = factory.generateSecret(keySpec).encoded
            return SecretKeySpec(keyBytes, KEY_ALGORITHM)
        } finally {
            keySpec.clearPassword()
        }
    }

    private fun computeKeyVerifier(key: SecretKey, salt: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(key.encoded)
        digest.update(salt)
        return Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
    }

    // --- Envoltura biométrica con Android Keystore ---

    private fun getOrCreateKeystoreKey(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }

            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            fun buildSpec(strongBox: Boolean): KeyGenParameterSpec {
                val builder = KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_LENGTH_BITS)
                    .setUserAuthenticationRequired(true)
                    .setInvalidatedByBiometricEnrollment(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setUserAuthenticationParameters(
                        AUTH_VALIDITY_SECONDS,
                        KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL
                    )
                } else {
                    @Suppress("DEPRECATION")
                    builder.setUserAuthenticationValidityDurationSeconds(AUTH_VALIDITY_SECONDS)
                }
                if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    builder.setIsStrongBoxBacked(true)
                }
                return builder.build()
            }

            try {
                generator.init(buildSpec(strongBox = true))
                generator.generateKey()
            } catch (e: StrongBoxUnavailableException) {
                generator.init(buildSpec(strongBox = false))
                generator.generateKey()
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun deleteKeystoreKey() {
        try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
                keyStore.deleteEntry(KEYSTORE_ALIAS)
            }
        } catch (e: Exception) {
            // Sin Keystore disponible (p. ej. tests): nada que borrar.
        }
    }

    private fun clearBiometricEnrollment() {
        prefs.edit()
            .putBoolean(PREF_BIOMETRIC_ENABLED, false)
            .remove(PREF_BIOMETRIC_WRAPPED_KEY)
            .remove(PREF_BIOMETRIC_IV)
            .remove(PREF_BIOMETRIC_SCHEME)
            .remove(PREF_LEGACY_DEVICE_ENTROPY)
            .commit()
        persistToFile()
        deleteKeystoreKey()
    }

    private fun wrapKeyForBiometric(masterKey: SecretKey): Pair<String, String>? {
        return try {
            val wrappingKey = getOrCreateKeystoreKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
            val wrapped = cipher.doFinal(masterKey.encoded)
            Pair(
                Base64.encodeToString(wrapped, Base64.NO_WRAP),
                Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            )
        } catch (e: UserNotAuthenticatedException) {
            null
        } catch (e: KeyPermanentlyInvalidatedException) {
            clearBiometricEnrollment()
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun unwrapKeyFromKeystore(wrappedB64: String, ivB64: String): SecretKey? {
        return try {
            val wrappingKey = getOrCreateKeystoreKey() ?: return null
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val wrappedBytes = Base64.decode(wrappedB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(TAG_LENGTH_BITS, iv))
            val rawKeyBytes = cipher.doFinal(wrappedBytes)
            SecretKeySpec(rawKeyBytes, KEY_ALGORITHM)
        } catch (e: UserNotAuthenticatedException) {
            null
        } catch (e: KeyPermanentlyInvalidatedException) {
            // Nueva huella registrada u otro cambio biométrico: la clave ya no
            // sirve; se desactiva la biometría y queda la contraseña maestra.
            clearBiometricEnrollment()
            null
        } catch (e: Exception) {
            null
        }
    }

    /** Esquema antiguo inseguro, solo para migrar una vez y borrarlo. */
    private fun unwrapKeyLegacy(wrappedB64: String, ivB64: String): SecretKey? {
        return try {
            val deviceEntropy = prefs.getString(PREF_LEGACY_DEVICE_ENTROPY, null) ?: return null
            val salt = Base64.decode(deviceEntropy, Base64.NO_WRAP)
            val wrappingKey = SecretKeySpec(salt, KEY_ALGORITHM)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val wrappedBytes = Base64.decode(wrappedB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(TAG_LENGTH_BITS, iv))
            val rawKeyBytes = cipher.doFinal(wrappedBytes)
            SecretKeySpec(rawKeyBytes, KEY_ALGORITHM)
        } catch (e: Exception) {
            null
        }
    }
}
