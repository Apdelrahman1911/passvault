package com.passvault.core.devtools.git

data class GitDestination(val host: String, val path: String?)

class GitCredential(val username: String, val password: String) {
    init {
        require(listOf(username, password).all { it.isNotEmpty() && it.none(Char::isISOControl) })
    }
    override fun toString() = "[redacted git credential]"
}

interface GitBindings {
    /** Broker must authorize the exact destination, account and operation before returning or mutating a binding. */
    fun get(destination: GitDestination, username: String?): GitCredential?
    fun store(destination: GitDestination, credential: GitCredential)
    fun erase(destination: GitDestination, username: String?)
}

class GitCredentialHelper(private val bindings: GitBindings) {
    fun execute(operation: String, input: String): String {
        val fields = parseFields(input)
        require(fields["protocol"] == "https" && fields.keys.none { it in setOf("url", "authtype", "credential") })
        val host = requireNotNull(fields["host"]).lowercase()
        val labels = host.substringBefore(':').split('.')
        require(labels.all { it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) })
        val port = host.substringAfter(':', "443")
        require(port.toIntOrNull() in 1..65535 && port.toInt().toString() == port)
        val path = fields["path"]
        require(path == null || path.split('/').all {
            it.matches(Regex("[A-Za-z0-9._~-]+")) && it !in setOf(".", "..")
        })
        val destination = GitDestination(host.removeSuffix(":443"), path)
        val user = fields["username"]
        return when (operation) {
            "get" -> bindings.get(destination, user)?.takeIf { user == null || user == it.username }?.let {
                "username=${it.username}\npassword=${it.password}\n\n"
            } ?: ""
            "store" -> {
                bindings.store(destination, GitCredential(requireNotNull(user), requireNotNull(fields["password"])))
                ""
            }
            "erase" -> {
                bindings.erase(destination, user)
                ""
            }
            else -> throw IllegalArgumentException("unknown operation")
        }
    }

    private fun parseFields(input: String): Map<String, String> {
        require(input.encodeToByteArray().size <= 65536)
        val fields = mutableMapOf<String, String>()
        for (line in input.removeSuffix("\n\n").removeSuffix("\n").split('\n')) {
            val key = line.substringBefore('=')
            require('=' in line && key.matches(Regex("[a-zA-Z][a-zA-Z0-9_-]*")) && line.none(Char::isISOControl))
            require(fields.put(key, line.substringAfter('=')) == null)
        }
        return fields
    }
}
