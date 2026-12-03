package com.passvault.core.passkeys

enum class Algorithm(val coseId: Int) { ES256(-7), Ed25519(-8) }

class CosePublicKey(val algorithm: Algorithm, val x: ByteArray, val y: ByteArray? = null) {
    init {
        require(x.size == 32)
        require(if (algorithm == Algorithm.ES256) y?.size == 32 else y == null)
    }

    fun encode(): ByteArray {
        val ec = algorithm == Algorithm.ES256
        val fields = mutableListOf<Pair<Cbor, Cbor>>(
            Cbor.Integer(1) to Cbor.Integer(if (ec) 2 else 1),
            Cbor.Integer(3) to Cbor.Integer(algorithm.coseId),
            Cbor.Integer(-1) to Cbor.Integer(if (ec) 1 else 6),
            Cbor.Integer(-2) to Cbor.Bytes(x),
        )
        y?.let { fields.add(Cbor.Integer(-3) to Cbor.Bytes(it)) }
        return DeterministicCbor.encode(Cbor.Map(fields))
    }

    companion object {
        fun decode(encoded: ByteArray): CosePublicKey {
            val fields = (DeterministicCbor.decode(encoded) as? Cbor.Map)?.entries?.toMap().orEmpty()
            val alg = Algorithm.entries.single { Cbor.Integer(it.coseId) == fields[Cbor.Integer(3)] }
            val key = CosePublicKey(
                alg,
                requireNotNull((fields[Cbor.Integer(-2)] as? Cbor.Bytes)?.value),
                (fields[Cbor.Integer(-3)] as? Cbor.Bytes)?.value,
            )
            require(key.encode().contentEquals(encoded))
            return key
        }
    }
}
