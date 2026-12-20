package com.example.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.VaultRepository
import com.example.data.local.VaultDatabase
import com.example.model.Credential
import com.example.model.CredentialCategory
import com.example.model.Screen
import com.example.model.VaultStats
import com.example.security.BiometricHelper
import com.example.security.CryptoManager
import com.example.security.PasswordGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VaultViewModel(application: Application) : AndroidViewModel(application) {

    private val cryptoManager = CryptoManager(application)
    private val database = VaultDatabase.getInstance(application)
    private val repository = VaultRepository(database.credentialDao(), cryptoManager)
    private val prefs = application.getSharedPreferences("logitpass_ui_prefs", Context.MODE_PRIVATE)

    private val _isVaultInitialized = MutableStateFlow(cryptoManager.isVaultInitialized)
    val isVaultInitialized: StateFlow<Boolean> = _isVaultInitialized.asStateFlow()

    private val _isUnlocked = MutableStateFlow(cryptoManager.isUnlocked)
    val isUnlocked: StateFlow<Boolean> = _isUnlocked.asStateFlow()

    private val _unlockError = MutableStateFlow<String?>(null)
    val unlockError: StateFlow<String?> = _unlockError.asStateFlow()

    private val _isDerivingKey = MutableStateFlow(false)
    val isDerivingKey: StateFlow<Boolean> = _isDerivingKey.asStateFlow()

    val isBiometricAvailable: Boolean = BiometricHelper.isBiometricAvailable(application)
    val isBiometricEnabled: Boolean get() = cryptoManager.isBiometricEnabled

    private val _currentScreen = MutableStateFlow<Screen>(Screen.VaultList)
    val currentScreen: StateFlow<Screen> = _currentScreen.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedCategory = MutableStateFlow(CredentialCategory.ALL)
    val selectedCategory: StateFlow<CredentialCategory> = _selectedCategory.asStateFlow()

    private val _showOnlyFavorites = MutableStateFlow(false)
    val showOnlyFavorites: StateFlow<Boolean> = _showOnlyFavorites.asStateFlow()

    private val _isDarkMode = MutableStateFlow(prefs.getBoolean("pref_dark_mode", false))
    val isDarkMode: StateFlow<Boolean> = _isDarkMode.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _editingCredential = MutableStateFlow<Credential?>(null)

    // Auto-bloqueo: 5 minutos sin actividad o 1 minuto en segundo plano.
    private var autoLockJob: Job? = null
    private var backgroundedAtMillis: Long = 0L
    private var clipboardClearJob: Job? = null
    val editingCredential: StateFlow<Credential?> = _editingCredential.asStateFlow()

    // Configuración del generador de contraseñas
    private val _generatorConfig = MutableStateFlow(PasswordGenerator.GeneratorConfig())
    val generatorConfig: StateFlow<PasswordGenerator.GeneratorConfig> = _generatorConfig.asStateFlow()

    private val _generatedPassword = MutableStateFlow(
        PasswordGenerator.generatePassword(PasswordGenerator.GeneratorConfig())
    )
    val generatedPassword: StateFlow<String> = _generatedPassword.asStateFlow()

    val allCredentialsFlow = repository.getDecryptedCredentialsFlow(_isUnlocked)

    suspend fun loadCredentialsDirectly(): List<Credential> {
        return repository.getAllDecryptedCredentialsList()
    }

    val filteredCredentials: StateFlow<List<Credential>> = combine(
        allCredentialsFlow,
        _searchQuery,
        _selectedCategory,
        _showOnlyFavorites
    ) { credentials, query, category, onlyFavorites ->
        credentials.filter { item ->
            val matchesCategory = (category == CredentialCategory.ALL) || (item.category == category)
            val matchesFavorite = !onlyFavorites || item.isFavorite
            val matchesQuery = query.isBlank() ||
                    item.title.contains(query, ignoreCase = true) ||
                    item.username.contains(query, ignoreCase = true) ||
                    item.url.contains(query, ignoreCase = true) ||
                    item.notes.contains(query, ignoreCase = true)
            matchesCategory && matchesFavorite && matchesQuery
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val vaultStats: StateFlow<VaultStats> = allCredentialsFlow.combine(_searchQuery) { credentials, _ ->
        val total = credentials.size
        var weak = 0
        var reused = 0
        var favs = 0

        val passwordsCount = mutableMapOf<String, Int>()
        for (item in credentials) {
            if (item.isFavorite) favs++
            if (item.password.isNotEmpty()) {
                val strength = PasswordGenerator.evaluateStrength(item.password)
                if (strength.level == PasswordGenerator.StrengthLevel.VERY_WEAK ||
                    strength.level == PasswordGenerator.StrengthLevel.WEAK
                ) {
                    weak++
                }
                passwordsCount[item.password] = (passwordsCount[item.password] ?: 0) + 1
            }
        }

        reused = passwordsCount.values.count { it > 1 }

        val score = if (total == 0) 100 else {
            val penaltyWeak = (weak * 25) / total
            val penaltyReused = (reused * 25) / total
            (100 - penaltyWeak - penaltyReused).coerceIn(10, 100)
        }

        VaultStats(
            totalCount = total,
            weakCount = weak,
            reusedCount = reused,
            favoritesCount = favs,
            securityScore = score
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), VaultStats())

    fun setupVault(name: String, masterPassword: String, enableBiometric: Boolean) {
        // Sin recortar espacios: la contraseña se guarda tal cual se escribe.
        if (masterPassword.length < CryptoManager.MIN_MASTER_PASSWORD_LENGTH) {
            _unlockError.value =
                "La contraseña maestra debe tener al menos ${CryptoManager.MIN_MASTER_PASSWORD_LENGTH} caracteres"
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _isDerivingKey.value = true
            val success = cryptoManager.setupVault(name, masterPassword, enableBiometric)
            withContext(Dispatchers.Main) {
                _isDerivingKey.value = false
                if (success) {
                    _isVaultInitialized.value = true
                    _isUnlocked.value = true
                    _unlockError.value = null
                    _currentScreen.value = Screen.VaultList
                    scheduleAutoLock()
                    if (enableBiometric && !cryptoManager.isBiometricEnabled) {
                        _statusMessage.value =
                            "Bóveda creada. Activa la biometría en Ajustes para terminar de configurarla"
                    }
                } else {
                    _unlockError.value = "Error al inicializar la bóveda"
                }
            }
        }
    }

    fun unlockWithPassword(masterPassword: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _isDerivingKey.value = true
            var success = cryptoManager.unlockWithPassword(masterPassword)
            var rotationPendingMessage: String? = null
            if (success && cryptoManager.hasPendingRotation) {
                // Rotación interrumpida: si las credenciales descifran con la
                // clave actual, la rotación nunca llegó a la base de datos y el
                // registro pendiente sobra. Si no descifran, la base de datos ya
                // usa la contraseña nueva y hay que desbloquear con ella.
                if (repository.credentialsDecryptableWithSessionKey()) {
                    cryptoManager.clearPendingRotation()
                } else {
                    cryptoManager.lockVault()
                    success = false
                    rotationPendingMessage =
                        "La contraseña maestra cambió: desbloquea con tu nueva contraseña"
                }
            }
            withContext(Dispatchers.Main) {
                _isDerivingKey.value = false
                if (success) {
                    _isUnlocked.value = true
                    _unlockError.value = null
                    _currentScreen.value = Screen.VaultList
                    scheduleAutoLock()
                } else {
                    _isUnlocked.value = false
                    _unlockError.value = rotationPendingMessage ?: "Contraseña maestra incorrecta"
                }
            }
        }
    }

    fun resetVault() {
        viewModelScope.launch(Dispatchers.IO) {
            cryptoManager.resetVault()
            database.credentialDao().deleteAll()
            withContext(Dispatchers.Main) {
                _isVaultInitialized.value = false
                _isUnlocked.value = false
                _unlockError.value = null
                _currentScreen.value = Screen.VaultList
                _statusMessage.value = "Bóveda restablecida. Ahora puedes crear una nueva."
            }
        }
    }

    fun unlockWithBiometric() {
        viewModelScope.launch(Dispatchers.IO) {
            val success = cryptoManager.unlockWithBiometric()
            withContext(Dispatchers.Main) {
                if (success) {
                    _isUnlocked.value = true
                    _unlockError.value = null
                    _currentScreen.value = Screen.VaultList
                    scheduleAutoLock()
                    if (!cryptoManager.isBiometricEnabled) {
                        // La envoltura antigua no se pudo migrar o la clave
                        // Keystore se invalidó: reactivar desde Ajustes.
                        _statusMessage.value =
                            "Biometría desactivada por seguridad: actívala de nuevo en Ajustes"
                    }
                } else {
                    _unlockError.value = "No se pudo autenticar con biometría"
                }
            }
        }
    }

    fun lockVault() {
        autoLockJob?.cancel()
        cryptoManager.lockVault()
        _isUnlocked.value = false
        _currentScreen.value = Screen.VaultList
        _editingCredential.value = null
    }

    /** Llamar en cada interacción del usuario para reiniciar el auto-bloqueo. */
    fun onUserActivity() {
        if (_isUnlocked.value) scheduleAutoLock()
    }

    fun onAppBackgrounded() {
        backgroundedAtMillis = System.currentTimeMillis()
    }

    fun onAppForegrounded() {
        if (!_isUnlocked.value) return
        val awayMillis = System.currentTimeMillis() - backgroundedAtMillis
        if (backgroundedAtMillis > 0L && awayMillis > BACKGROUND_LOCK_MILLIS) {
            lockVault()
        } else {
            scheduleAutoLock()
        }
        backgroundedAtMillis = 0L
    }

    private fun scheduleAutoLock() {
        autoLockJob?.cancel()
        autoLockJob = viewModelScope.launch {
            delay(AUTO_LOCK_MILLIS)
            if (_isUnlocked.value) lockVault()
        }
    }

    fun clearUnlockError() {
        _unlockError.value = null
    }

    fun navigateTo(screen: Screen) {
        if (screen is Screen.CredentialDetail) {
            loadCredentialForEdit(screen.credentialId)
        }
        _currentScreen.value = screen
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun selectCategory(category: CredentialCategory) {
        _selectedCategory.value = category
    }

    fun toggleFavoritesOnly() {
        _showOnlyFavorites.value = !_showOnlyFavorites.value
    }

    fun toggleFavorite(id: String, isFavorite: Boolean) {
        viewModelScope.launch {
            repository.toggleFavorite(id, !isFavorite)
        }
    }

    fun loadCredentialForEdit(credentialId: String?) {
        if (credentialId == null) {
            _editingCredential.value = Credential(title = "")
        } else {
            viewModelScope.launch {
                val cred = repository.getDecryptedCredentialById(credentialId)
                _editingCredential.value = cred ?: Credential(title = "")
            }
        }
    }

    fun saveCredential(credential: Credential) {
        if (credential.title.isBlank()) {
            _statusMessage.value = "El título del servicio no puede estar vacío"
            return
        }
        viewModelScope.launch {
            try {
                repository.saveCredential(credential)
                _statusMessage.value = "Credencial guardada con cifrado AES-256"
                _currentScreen.value = Screen.VaultList
                _editingCredential.value = null
            } catch (e: Exception) {
                _statusMessage.value = "Error al guardar: ${e.localizedMessage}"
            }
        }
    }

    fun deleteCredential(id: String) {
        viewModelScope.launch {
            repository.deleteCredential(id)
            _statusMessage.value = "Credencial eliminada"
            _currentScreen.value = Screen.VaultList
            _editingCredential.value = null
        }
    }

    fun updateGeneratorConfig(newConfig: PasswordGenerator.GeneratorConfig) {
        _generatorConfig.value = newConfig
        _generatedPassword.value = PasswordGenerator.generatePassword(newConfig)
    }

    fun regeneratePassword() {
        _generatedPassword.value = PasswordGenerator.generatePassword(_generatorConfig.value)
    }

    fun generatePassphrase(words: Int = 6) {
        _generatedPassword.value = PasswordGenerator.generatePassphrase(wordCount = words)
    }

    fun copyToClipboard(context: Context, label: String, text: String, isSensitive: Boolean = true) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, text)
        if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        clipboard.setPrimaryClip(clip)
        _statusMessage.value = "$label copiado al portapapeles"

        if (isSensitive) {
            // Limpiar el portapapeles a los 30 segundos si sigue conteniendo
            // exactamente lo copiado (no borrar algo copiado después).
            clipboardClearJob?.cancel()
            val appContext = context.applicationContext
            clipboardClearJob = viewModelScope.launch {
                delay(CLIPBOARD_CLEAR_MILLIS)
                try {
                    val manager = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val current = manager.primaryClip
                    val currentText = current?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(appContext)?.toString()
                    if (currentText == text) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            manager.clearPrimaryClip()
                        } else {
                            manager.setPrimaryClip(ClipData.newPlainText("", ""))
                        }
                    }
                } catch (e: Exception) {
                    // Sin acceso al portapapeles en segundo plano: nada que limpiar.
                }
            }
        }
    }

    /**
     * Cambia la contraseña maestra de forma segura:
     * 1. Verifica la actual y deriva la nueva en IO (PBKDF2 nunca en el hilo UI).
     * 2. Registra la configuración nueva como pendiente (recuperable si el
     *    proceso muere a mitad).
     * 3. Recifra la base de datos de forma estricta y atómica; si algo no
     *    descifra, no se escribe nada y la bóveda queda como estaba.
     * 4. Promueve la configuración nueva; si eso falla, se recifra de vuelta
     *    y se restaura la configuración anterior.
     * Devuelve false solo si la nueva contraseña no cumple el mínimo.
     */
    fun changeMasterPassword(oldPass: String, newPass: String): Boolean {
        if (newPass.length < CryptoManager.MIN_MASTER_PASSWORD_LENGTH) {
            _statusMessage.value =
                "La nueva contraseña debe tener al menos ${CryptoManager.MIN_MASTER_PASSWORD_LENGTH} caracteres"
            return false
        }

        viewModelScope.launch(Dispatchers.IO) {
            val snapshot = cryptoManager.snapshotConfig()
            val previousSessionKey = cryptoManager.getActiveSessionKey()

            if (!cryptoManager.unlockWithPassword(oldPass)) {
                withContext(Dispatchers.Main) {
                    _statusMessage.value = "Contraseña actual incorrecta"
                }
                return@launch
            }
            val oldKey = cryptoManager.getActiveSessionKey()
            if (oldKey == null) {
                withContext(Dispatchers.Main) {
                    _statusMessage.value = "Bóveda bloqueada"
                }
                return@launch
            }

            try {
                val (newKey, newSalt) = cryptoManager.deriveKeyFromPassword(newPass)
                if (!cryptoManager.writePendingRotation(newKey, newSalt)) {
                    throw IllegalStateException("No se pudo preparar el cambio de contraseña")
                }
                repository.reencryptAllCredentials(oldKey, newKey)
                if (!cryptoManager.updateVaultKey(newKey, newSalt)) {
                    // La base de datos ya usa la clave nueva: revertir todo.
                    try {
                        repository.reencryptAllCredentials(newKey, oldKey)
                        cryptoManager.restoreConfig(snapshot, oldKey)
                    } catch (rollbackError: Exception) {
                        // Queda el registro pendiente: desbloquear con la nueva
                        // contraseña promueve la configuración y recupera la bóveda.
                        cryptoManager.lockVault()
                        withContext(Dispatchers.Main) {
                            _isUnlocked.value = false
                            _statusMessage.value =
                                "Cambio interrumpido: desbloquea con tu nueva contraseña maestra"
                        }
                        return@launch
                    }
                    withContext(Dispatchers.Main) {
                        _statusMessage.value =
                            "No se pudo actualizar la contraseña; la bóveda no ha cambiado"
                    }
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    _isUnlocked.value = true
                    scheduleAutoLock()
                    _statusMessage.value = if (snapshot.biometricEnabled && !cryptoManager.isBiometricEnabled) {
                        "Contraseña actualizada. Activa la biometría de nuevo en Ajustes"
                    } else {
                        "Contraseña maestra actualizada y credenciales recifradas"
                    }
                }
            } catch (e: Exception) {
                // Recifrado abortado antes de escribir: configuración intacta.
                cryptoManager.clearPendingRotation()
                if (previousSessionKey != null) {
                    cryptoManager.setActiveSessionKey(previousSessionKey)
                }
                withContext(Dispatchers.Main) {
                    _statusMessage.value =
                        "No se pudo cambiar la contraseña; la bóveda no ha cambiado"
                }
            }
        }
        return true
    }

    fun toggleBiometricSetting(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = cryptoManager.setBiometricEnabled(enabled)
            withContext(Dispatchers.Main) {
                _statusMessage.value = when {
                    enabled && ok -> "Desbloqueo biométrico activado"
                    enabled && !ok -> "No se pudo activar la biometría: autentícate e inténtalo de nuevo"
                    else -> "Desbloqueo biométrico desactivado"
                }
            }
        }
    }

    fun toggleDarkMode() {
        val next = !_isDarkMode.value
        _isDarkMode.value = next
        prefs.edit().putBoolean("pref_dark_mode", next).apply()
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    companion object {
        private const val AUTO_LOCK_MILLIS = 5 * 60 * 1000L
        private const val BACKGROUND_LOCK_MILLIS = 60 * 1000L
        private const val CLIPBOARD_CLEAR_MILLIS = 30 * 1000L
    }
}
