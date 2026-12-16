package com.iris.zeehodash

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher

/**
 * 本机 PXC 身份：RSA-2048 密钥对 + 持久化 phoneId。
 *
 * - 首次使用生成并写入 SharedPreferences（文件 "pxc_identity"），之后加载复用；
 * - 私钥以 PKCS#8 DER Base64 保存，公钥以 X.509 SubjectPublicKeyInfo DER Base64 保存；
 * - 签名/校验针对 HUID 原始 UTF-8 字节做 PKCS#1 v1.5 type 1 原始填充，不是摘要签名。
 * 所有加解密对象每次调用新建，不共享可变状态，可多线程并发调用。
 */
class PxcIdentity(context: Context) {

    /** 持久化的手机 UUID。 */
    val phoneId: String

    /** 公钥 X.509 SubjectPublicKeyInfo DER 的 Base64（NO_WRAP）。 */
    val publicKeyBase64: String

    private val privateKey: PrivateKey
    private val publicKey: PublicKey

    init {
        val ctx = context.applicationContext ?: context
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // 同步初始化，避免并发首启生成两套身份
        val loaded = synchronized(INIT_LOCK) {
            loadStored(prefs) ?: generateAndStore(prefs)
        }
        phoneId = loaded.phoneId
        privateKey = loaded.privateKey
        publicKey = loaded.publicKey
        publicKeyBase64 = Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP)
    }

    /**
     * 对 HUID 的原始 UTF-8 字节做 PKCS#1 v1.5 type 1 填充签名。
     * 优先 `Signature.getInstance("NONEwithRSA")`，不支持时回退私钥 ENCRYPT_MODE 的 PKCS1Padding。
     */
    fun sign(huid: String): ByteArray {
        val message = huid.toByteArray(Charsets.UTF_8)
        require(message.isNotEmpty()) { "HUID 为空，无法签名" }
        val modulusBytes = ((privateKey as? RSAPrivateKey)?.modulus?.bitLength() ?: RSA_BITS).let { (it + 7) / 8 }
        require(message.size <= modulusBytes - 11) {
            "HUID 过长（${message.size} 字节），RSA-2048 原始签名最多 $modulusBytes - 11 字节"
        }
        var firstError: Exception? = null
        try {
            val signer = Signature.getInstance(SIGN_ALGORITHM)
            signer.initSign(privateKey)
            signer.update(message)
            return signer.sign()
        } catch (e: Exception) {
            firstError = e
        }
        try {
            val cipher = Cipher.getInstance(CIPHER_ALGORITHM)
            cipher.init(Cipher.ENCRYPT_MODE, privateKey)
            return cipher.doFinal(message)
        } catch (e: Exception) {
            throw IllegalStateException(
                "RSA 签名失败：${describe(firstError)} / ${describe(e)}", e
            )
        }
    }

    /** 校验 [signature] 是否为本机对 HUID 原始 UTF-8 字节的签名；任何异常均返回 false。 */
    fun verify(signature: ByteArray, huid: String): Boolean {
        val message = huid.toByteArray(Charsets.UTF_8)
        if (message.isEmpty() || signature.isEmpty()) return false
        try {
            val verifier = Signature.getInstance(SIGN_ALGORITHM)
            verifier.initVerify(publicKey)
            verifier.update(message)
            return verifier.verify(signature)
        } catch (e: Exception) {
            // NONEwithRSA 不可用时走 PKCS1Padding 回退校验
        }
        return try {
            val cipher = Cipher.getInstance(CIPHER_ALGORITHM)
            cipher.init(Cipher.DECRYPT_MODE, publicKey)
            val recovered = cipher.doFinal(signature)
            MessageDigest.isEqual(recovered, message)
        } catch (e: Exception) {
            false
        }
    }

    // ---------- 持久化 ----------

    private class StoredIdentity(
        val phoneId: String,
        val privateKey: PrivateKey,
        val publicKey: PublicKey
    )

    /** 读取已保存身份；缺失或损坏返回 null（损坏时上层重新生成并覆盖）。 */
    private fun loadStored(prefs: SharedPreferences): StoredIdentity? {
        val id = prefs.getString(KEY_PHONE_ID, null)
        val privateText = prefs.getString(KEY_PRIVATE_PKCS8, null)
        val publicText = prefs.getString(KEY_PUBLIC_X509, null)
        if (id.isNullOrEmpty() || privateText.isNullOrEmpty() || publicText.isNullOrEmpty()) return null
        return try {
            val factory = KeyFactory.getInstance("RSA")
            val privateKey = factory.generatePrivate(
                PKCS8EncodedKeySpec(Base64.decode(privateText, Base64.DEFAULT))
            )
            val publicKey = factory.generatePublic(
                X509EncodedKeySpec(Base64.decode(publicText, Base64.DEFAULT))
            )
            StoredIdentity(id, privateKey, publicKey)
        } catch (e: Exception) {
            null
        }
    }

    /** 生成 RSA-2048 密钥对与 phoneId 并同步落盘。 */
    private fun generateAndStore(prefs: SharedPreferences): StoredIdentity {
        val keyPair = try {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(RSA_BITS)
            generator.generateKeyPair()
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("生成 RSA-2048 密钥对失败：${describe(e)}", e)
        }
        val stored = StoredIdentity(
            phoneId = UUID.randomUUID().toString(),
            privateKey = keyPair.private,
            publicKey = keyPair.public
        )
        val saved = prefs.edit()
            .putString(KEY_PHONE_ID, stored.phoneId)
            .putString(KEY_PRIVATE_PKCS8, Base64.encodeToString(stored.privateKey.encoded, Base64.NO_WRAP))
            .putString(KEY_PUBLIC_X509, Base64.encodeToString(stored.publicKey.encoded, Base64.NO_WRAP))
            .commit()
        if (!saved) {
            throw IllegalStateException("保存本机 RSA 身份失败（SharedPreferences \"$PREFS_NAME\" 写入未提交）")
        }
        return stored
    }

    private fun describe(error: Throwable?): String {
        if (error == null) return "未知错误"
        val text = error.message
        return if (text.isNullOrBlank()) error.javaClass.simpleName else "${error.javaClass.simpleName}: $text"
    }

    private companion object {
        const val PREFS_NAME = "pxc_identity"
        const val KEY_PHONE_ID = "phoneId"
        const val KEY_PRIVATE_PKCS8 = "privateKeyPkcs8"
        const val KEY_PUBLIC_X509 = "publicKeyX509"
        const val RSA_BITS = 2048
        const val SIGN_ALGORITHM = "NONEwithRSA"
        const val CIPHER_ALGORITHM = "RSA/ECB/PKCS1Padding"
        /** 初始化互斥锁：防止并发构造生成两套身份。 */
        val INIT_LOCK = Any()
    }
}
