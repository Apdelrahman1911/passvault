package com.passvault.desktop.provider

import com.passvault.desktop.security.createOrHardenPrivateDesktopDirectory
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Store the host identity in the OS login keyring. A locked or unavailable keyring cannot authorize pairing. */
internal object HostIdentity {
    private const val ACCOUNT = "noise-xx-host-v1"

    @Synchronized
    fun load(): KeyPair {
        val saved = DesktopBrokerSecrets.read(ACCOUNT)
        if (saved != null) {
            val parts = saved.split('.')
            require(parts.size == 2)
            val factory = KeyFactory.getInstance("X25519")
            val pub = X509EncodedKeySpec(Base64.getDecoder().decode(parts[0]))
            val encoded = Base64.getDecoder().decode(parts[1])
            return try {
                KeyPair(factory.generatePublic(pub), factory.generatePrivate(PKCS8EncodedKeySpec(encoded)))
            } finally {
                encoded.fill(0)
            }
        }
        val pair = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        val encoder = Base64.getEncoder()
        val encoded = pair.private.encoded
        try {
            val publicKey = encoder.encodeToString(pair.public.encoded)
            DesktopBrokerSecrets.create(ACCOUNT, "$publicKey.${encoder.encodeToString(encoded)}")
        } finally {
            encoded.fill(0)
        }
        return pair
    }

}

internal object DesktopBrokerSecrets {
    private const val SERVICE = "com.passvault.native_messaging"

    private val store: Store get() = when {
        com.sun.jna.Platform.isWindows() -> ProtectedWindowsFiles
        com.sun.jna.Platform.isMac() -> Keychain
        else -> SecretService
    }

    fun read(account: String): String? = store.read(account)
    fun create(account: String, value: String) = store.create(account, value)

    @Synchronized
    fun auditKey(): ByteArray {
        val account = "local-api-audit-v1"
        val saved = read(account)
        if (saved != null) return Base64.getDecoder().decode(saved).also { require(it.size == 32) }
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        var stored = false
        return try {
            create(account, Base64.getEncoder().encodeToString(key))
            stored = true
            key
        } finally {
            if (!stored) key.fill(0)
        }
    }

    private interface Store {
        fun read(account: String): String?
        fun create(account: String, value: String)
    }

    private object ProtectedWindowsFiles : Store {
        private fun path(account: String): Path =
            createOrHardenPrivateDesktopDirectory(Path.of(System.getProperty("user.home"), ".passvault"))
                .resolve("$account.dpapi")

        override fun read(account: String): String? {
            val file = path(account)
            if (!Files.exists(file, NOFOLLOW_LINKS)) return null
            require(Files.isRegularFile(file, NOFOLLOW_LINKS))
            val encrypted = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(8193) }
            require(encrypted.size in 1..8192)
            val secret = WindowsBrokerProtection.transform(encrypted, protect = false)
            return try {
                secret.decodeToString(throwOnInvalidSequence = true)
            } finally {
                secret.fill(0)
            }
        }

        override fun create(account: String, value: String) {
            val target = path(account)
            require(!Files.exists(target, NOFOLLOW_LINKS))
            val pending = Files.createTempFile(target.parent, account, ".tmp")
            val secret = value.encodeToByteArray()
            try {
                Files.write(pending, WindowsBrokerProtection.transform(secret, protect = true))
                Files.move(pending, target, ATOMIC_MOVE)
            } finally {
                secret.fill(0)
                Files.deleteIfExists(pending)
            }
        }
    }

    private object Keychain : Store {
        val api: Security by lazy { Native.load("Security", Security::class.java) }
        override fun read(account: String): String? {
            val length = IntByReference()
            val data = PointerByReference()
            val status = api.SecKeychainFindGenericPassword(
                null, SERVICE.length, SERVICE, account.length, account, length, data, null,
            )
            if (status == -25300) return null
            check(status == 0)
            return try {
                require(length.value in 1..512)
                data.value.getByteArray(0, length.value).decodeToString()
            } finally {
                api.SecKeychainItemFreeContent(null, data.value)
            }
        }

        override fun create(account: String, value: String) {
            check(api.SecKeychainAddGenericPassword(
                null, SERVICE.length, SERVICE, account.length, account, value.length, value, null,
            ) == 0)
        }
    }

    private object SecretService : Store {
        val api: Secret by lazy { Native.load("secret-1", Secret::class.java) }
        val schema: Pointer by lazy {
            requireNotNull(api.secret_schema_new("com.passvault.NativeMessaging", 0, "account", 0, null))
        }

        override fun read(account: String): String? {
            val error = PointerByReference()
            val value = api.secret_password_lookup_sync(schema, null, error, "account", account, null)
            checkError(error)
            return value?.let { try { it.getString(0) } finally { api.secret_password_free(it) } }
        }

        override fun create(account: String, value: String) {
            val error = PointerByReference()
            val result = api.secret_password_store_sync(
                schema, "default", "PassVault browser pairing", value, null, error, "account", account, null,
            )
            checkError(error)
            check(result != 0)
        }

        private fun checkError(error: PointerByReference) {
            error.value?.let {
                Native.load("glib-2.0", Glib::class.java).g_error_free(it)
                error("Login keyring unavailable")
            }
        }
    }

    @Suppress("FunctionNaming", "LongParameterList")
    private interface Security : Library {
        fun SecKeychainFindGenericPassword(
            chain: Pointer?, serviceLength: Int, service: String, accountLength: Int, account: String,
            length: IntByReference, data: PointerByReference, item: Pointer?,
        ): Int
        fun SecKeychainAddGenericPassword(
            chain: Pointer?, serviceLength: Int, service: String, accountLength: Int, account: String,
            length: Int, data: String, item: Pointer?,
        ): Int
        fun SecKeychainItemFreeContent(attributes: Pointer?, data: Pointer): Int
    }

    @Suppress("FunctionNaming", "LongParameterList")
    private interface Secret : Library {
        fun secret_schema_new(name: String, flags: Int, vararg attributes: Any?): Pointer?
        fun secret_password_lookup_sync(
            schema: Pointer, cancel: Pointer?, error: PointerByReference, vararg attributes: Any?,
        ): Pointer?
        fun secret_password_store_sync(
            schema: Pointer, collection: String, label: String, value: String, cancel: Pointer?,
            error: PointerByReference, vararg attributes: Any?,
        ): Int
        fun secret_password_free(value: Pointer)
    }

    @Suppress("FunctionNaming")
    private interface Glib : Library {
        fun g_error_free(error: Pointer)
    }
}
