package dev.freedive

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

private const val SAVED_MODELS_PREFS = "saved_models"
private const val SAVED_ACTIVE_PROVIDER = "active_provider"
private const val SAVED_PROVIDER_PREFIX = "provider_"
private const val SAVED_KEY_ALIAS = "freedive.saved_models.v1"

internal data class SavedProviderModel(
    val provider: ModelProvider,
    val baseUrl: String,
    val model: String,
    val keys: List<String>,
    val noThinking: Boolean,
    val catalogImages: ImageSupport,
    val rateInput: String,
    val rateOutput: String,
    val accountGroups: List<AccountKeyGroup> = emptyList(),
    val autoGeminiTier: Boolean = false
) {
    val rates: TokenRates?
        get() = TokenRates.parse(rateInput, rateOutput)

    val combinedKeys: List<String>
        get() = interleaveAccountKeys(accountGroups, keys)

    fun toPlannerConfig(): PlannerConfig? {
        if (provider == ModelProvider.PHONE || provider == ModelProvider.CHATGPT || provider == ModelProvider.FREE) {
            return null
        }
        val interleaved = combinedKeys
        if (interleaved.size > MAX_BULK_API_KEYS) return null
        if (provider.requiresKey && interleaved.isEmpty()) return null
        val pool = if (interleaved.isNotEmpty()) ApiKeyPool(interleaved) else null
        val config = PlannerConfig(
            baseUrl = baseUrl,
            model = model,
            token = pool?.primary.orEmpty(),
            noThinking = noThinking,
            provider = provider,
            catalogImages = catalogImages,
            keyPool = pool,
            autoGeminiTier = provider == ModelProvider.GEMINI && autoGeminiTier
        )
        return config.takeIf { it.isValid }
    }

    fun toSession(): ModelSession? = toPlannerConfig()?.let { ModelSession(it, rates) }
}

internal interface SavedBlobCipher {
    fun encrypt(plaintext: ByteArray): String?
    fun decrypt(blob: String): ByteArray?
}

private object AndroidKeystoreCipher : SavedBlobCipher {
    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(SAVED_KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                SAVED_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    override fun encrypt(plaintext: ByteArray): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val data = Base64.encodeToString(cipher.doFinal(plaintext), Base64.NO_WRAP)
        "$iv:$data"
    } catch (_: Exception) {
        null
    }

    override fun decrypt(blob: String): ByteArray? {
        return try {
            val parts = blob.split(":", limit = 2)
            if (parts.size != 2) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP))
        } catch (_: Exception) {
            null
        }
    }
}

// Persists per-provider API key pools, Gmail account groups, and selected models encrypted via Android Keystore.
internal object SavedModelStore {
    private val cache = mutableMapOf<ModelProvider, SavedProviderModel>()
    @Volatile internal var cipher: SavedBlobCipher = AndroidKeystoreCipher

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(SAVED_MODELS_PREFS, Context.MODE_PRIVATE)

    private fun prefKey(provider: ModelProvider) = SAVED_PROVIDER_PREFIX + provider.name

    private fun encode(entry: SavedProviderModel): String {
        val groupsJson = JSONArray()
        for (group in entry.accountGroups) {
            if (group.keys.isEmpty()) continue
            groupsJson.put(
                JSONObject()
                    .put("label", group.label)
                    .put("keys", group.keys.joinToString("\n"))
            )
        }
        return JSONObject()
            .put("provider", entry.provider.name)
            .put("baseUrl", entry.baseUrl)
            .put("model", entry.model)
            .put("keys", entry.keys.joinToString("\n"))
            .put("accountGroups", groupsJson)
            .put("noThinking", entry.noThinking)
            .put("catalogImages", entry.catalogImages.name)
            .put("rateIn", entry.rateInput)
            .put("rateOut", entry.rateOutput)
            .put("autoGeminiTier", entry.autoGeminiTier)
            .toString()
    }

    private fun decode(provider: ModelProvider, raw: String): SavedProviderModel? {
        return try {
            val json = checkedObject(raw)
            if (json.optString("provider") != provider.name) return null
            val rawKeys = json.optString("keys")
            val keys = parseBulkApiKeys(rawKeys)
            val groups = mutableListOf<AccountKeyGroup>()
            val groupsArray = json.optJSONArray("accountGroups")
            if (groupsArray != null) {
                for (i in 0 until groupsArray.length()) {
                    val obj = groupsArray.optJSONObject(i) ?: continue
                    val label = obj.optString("label")
                    val gKeys = parseBulkApiKeys(obj.optString("keys"))
                    if (gKeys.isNotEmpty() && gKeys.all(::isValidApiKey)) {
                        groups.add(AccountKeyGroup(label, gKeys))
                    }
                }
            }
            val combined = interleaveAccountKeys(groups, keys)
            if (combined.size > MAX_BULK_API_KEYS || keys.any { !isValidApiKey(it) }) return null
            val images = runCatching { ImageSupport.valueOf(json.optString("catalogImages")) }
                .getOrDefault(ImageSupport.UNKNOWN)
            val autoTier = if (json.has("autoGeminiTier")) {
                json.optBoolean("autoGeminiTier", provider == ModelProvider.GEMINI)
            } else {
                provider == ModelProvider.GEMINI
            }
            SavedProviderModel(
                provider = provider,
                baseUrl = json.optString("baseUrl"),
                model = json.optString("model"),
                keys = keys,
                noThinking = json.optBoolean("noThinking", false),
                catalogImages = images,
                rateInput = json.optString("rateIn"),
                rateOutput = json.optString("rateOut"),
                accountGroups = groups,
                autoGeminiTier = autoTier
            )
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun save(
        context: Context,
        config: PlannerConfig,
        rates: TokenRates?,
        setActive: Boolean = true,
        accountGroups: List<AccountKeyGroup> = emptyList(),
        extraKeys: List<String>? = null
    ): Boolean {
        val provider = config.provider
        if (config.account != null || provider == ModelProvider.PHONE ||
            provider == ModelProvider.CHATGPT || provider == ModelProvider.FREE
        ) return false
        val cleanedGroups = accountGroups.filter { it.keys.isNotEmpty() }
        val ungrouped = extraKeys?.filter(::isValidApiKey) ?: if (cleanedGroups.isNotEmpty()) {
            emptyList()
        } else {
            config.keyPool?.let { parseBulkApiKeys(it.joinLines()) }
                ?: listOfNotNull(config.token.takeIf { it.isNotEmpty() })
        }
        val entry = SavedProviderModel(
            provider = provider,
            baseUrl = config.baseUrl,
            model = config.model,
            keys = ungrouped,
            noThinking = config.noThinking,
            catalogImages = config.catalogImages,
            rateInput = rates?.input?.toPlainString().orEmpty(),
            rateOutput = rates?.output?.toPlainString().orEmpty(),
            accountGroups = cleanedGroups,
            autoGeminiTier = provider == ModelProvider.GEMINI && config.autoGeminiTier
        )
        cache[provider] = entry
        val encrypted = cipher.encrypt(encode(entry).toByteArray(Charsets.UTF_8)) ?: return false
        prefs(context).edit {
            putString(prefKey(provider), encrypted)
            if (setActive) putString(SAVED_ACTIVE_PROVIDER, provider.name)
        }
        return true
    }

    @Synchronized
    fun loadProvider(context: Context, provider: ModelProvider): SavedProviderModel? {
        cache[provider]?.let { return it }
        val blob = prefs(context).getString(prefKey(provider), null) ?: return null
        val bytes = cipher.decrypt(blob) ?: return null
        val entry = decode(provider, String(bytes, Charsets.UTF_8)) ?: return null
        cache[provider] = entry
        return entry
    }

    @Synchronized
    fun keyCount(context: Context, provider: ModelProvider): Int =
        loadProvider(context, provider)?.combinedKeys?.size ?: 0

    @Synchronized
    fun activeProvider(context: Context): ModelProvider? {
        val name = prefs(context).getString(SAVED_ACTIVE_PROVIDER, null) ?: return null
        return runCatching { ModelProvider.valueOf(name) }.getOrNull()
    }

    @Synchronized
    fun loadActive(context: Context): SavedProviderModel? {
        val provider = activeProvider(context) ?: return null
        return loadProvider(context, provider)
    }

    @Synchronized
    fun restoreIfNeeded(context: Context): ModelSession? {
        ModelSession.current?.let { return it }
        val session = loadActive(context)?.toSession() ?: return null
        ModelSession.current = session
        return session
    }

    @Synchronized
    fun clearProvider(context: Context, provider: ModelProvider) {
        cache.remove(provider)
        val store = prefs(context)
        val active = store.getString(SAVED_ACTIVE_PROVIDER, null)
        store.edit {
            remove(prefKey(provider))
            if (active == provider.name) remove(SAVED_ACTIVE_PROVIDER)
        }
    }

    @Synchronized
    internal fun resetCacheForTests() {
        cache.clear()
    }
}
