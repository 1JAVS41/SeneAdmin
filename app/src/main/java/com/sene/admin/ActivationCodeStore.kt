package com.sene.admin

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Código de activación de la licencia, guardado para firmar las
 * llamadas /sync/... (A13, auditoría 2026-12-06).
 *
 * El código es la llave de la firma HMAC: el servidor guarda solo su
 * SHA-256 (activation_codes.code_hash) y prueba cada código del
 * negocio. La clave compartida del QR (OwnerKeyStore) NO sirve para
 * esto: es la clave de los reportes para Muse y el servidor nunca la ve.
 *
 * El código llega por el pase automático desde SENE VENTAS
 * (QrReceiveActivity, extra "activation_code"). SENE VENTAS SÍ lo manda
 * en el pase automático (QrConnectActivity.kt: `putExtra("activation_code",
 * conn.code)`): al llegar se guarda aquí y las llamadas /sync/... salen
 * firmadas solas, sin tocar nada más. Si en algún pase no viniera, no
 * hay nada guardado y la sincronización sigue sin firmar (modo
 * transición del servidor, que acepta llamadas sin firma).
 *
 * Guardado igual que las demás credenciales: envuelto con AES-GCM y
 * una clave no exportable de Android Keystore. Nunca se muestra en
 * pantalla ni se manda como texto: solo se usa dentro del teléfono
 * para calcular la firma.
 */
object ActivationCodeStore {
    private const val PREFS = "sene_admin_activation_code_v1"
    private const val VALUE = "wrapped_activation_code"
    private const val ALIAS = "SENE_ADMIN_ACTIVATION_CODE_V1"
    private const val IV_SIZE = 12

    /** Alfabeto del código (el mismo del servidor y de GUARDIÁN): 10 caracteres. */
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun isValidCode(value: String): Boolean {
        val clean = value.trim().uppercase()
        return clean.length == 10 && clean.all { it in ALPHABET }
    }

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun wrappingKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return gen.generateKey()
    }

    private fun wrapValue(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val packed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun unwrapValue(blob: String): String? = try {
        val packed = Base64.decode(blob, Base64.NO_WRAP)
        require(packed.size > IV_SIZE + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, packed.copyOfRange(0, IV_SIZE)))
        cipher.doFinal(packed.copyOfRange(IV_SIZE, packed.size)).toString(Charsets.UTF_8)
    } catch (_: Exception) { null }

    fun hasCode(c: Context) = !read(c).isNullOrBlank()

    /**
     * Guarda el código que llegó por el intent ya verificado desde
     * SENE VENTAS (QrReceiveActivity). Al renovar llega un código nuevo
     * y reemplaza al anterior; el servidor acepta cualquiera de los
     * códigos guardados del negocio, así que el reemplazo no rompe
     * nada. False si el valor no tiene forma de código de activación.
     */
    @Synchronized fun saveFromVerifiedIntent(c: Context, value: String): Boolean {
        val clean = value.trim().uppercase()
        if (!isValidCode(clean)) return false
        return try {
            prefs(c).edit().putString(VALUE, wrapValue(clean)).commit()
        } catch (_: Exception) { false }
    }

    fun read(c: Context): String? {
        val blob = prefs(c).getString(VALUE, null) ?: return null
        return unwrapValue(blob)?.takeIf { it.isNotBlank() }
    }
}
