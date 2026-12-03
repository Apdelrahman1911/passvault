package com.passvault.core.passkeys

object AuthenticatorData {
    fun assertion(rpHash: ByteArray, counter: Long, eligible: Boolean, backedUp: Boolean): ByteArray {
        require(rpHash.size == 32 && counter in 0..0xffffffffL && (!backedUp || eligible))
        val flags = 5 or (if (eligible) 8 else 0) or (if (backedUp) 16 else 0)
        return rpHash + flags.toByte() + ByteArray(4) { (counter ushr (24 - it * 8)).toByte() }
    }

    fun registration(rpHash: ByteArray, credentialId: ByteArray, key: CosePublicKey, eligible: Boolean): ByteArray {
        require(credentialId.size in 1..1023)
        val header = assertion(rpHash, 0, eligible, false)
        header[32] = (header[32].toInt() or 0x40).toByte()
        return header + ByteArray(16) + (credentialId.size ushr 8).toByte() +
            credentialId.size.toByte() + credentialId + key.encode()
    }

    private fun cborText(value: String): Cbor.Text = Cbor.Text(value)

    fun attest(authData: ByteArray): ByteArray = DeterministicCbor.encode(
        Cbor.Map(listOf(
            cborText("fmt") to cborText("none"),
            cborText("attStmt") to Cbor.Map(emptyList()),
            cborText("authData") to Cbor.Bytes(authData),
        )),
    )
}
