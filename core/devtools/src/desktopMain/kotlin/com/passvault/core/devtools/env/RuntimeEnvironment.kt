package com.passvault.core.devtools.env

import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

data class FieldRef(val vault: String, val item: String, val field: String) {
    companion object {
        fun parse(value: String): FieldRef {
            val pattern = Regex("pv://([A-Za-z0-9_-]+)/([A-Za-z0-9_-]+)/([A-Za-z0-9_-]+)")
            val match = requireNotNull(pattern.matchEntire(value))
            return FieldRef(match.groupValues[1], match.groupValues[2], match.groupValues[3])
        }
    }
}

class RuntimeEnvironment(
    private val resolve: (FieldRef) -> CharArray,
    private val approve: (List<String>, Map<String, FieldRef>) -> Boolean,
    private val resolveInvocation: ((List<String>, Map<String, FieldRef>, Boolean) -> Map<String, CharArray>)? = null,
) {
    fun run(command: List<String>, mappings: List<String>, mask: Boolean = true, output: OutputStream): Int {
        require(command.isNotEmpty() && Path.of(command.first()).isAbsolute())
        val fields = parseMappings(mappings)
        val executable = Path.of(command.first()).toRealPath()
        val attributes = Files.readAttributes(executable, BasicFileAttributes::class.java)
        require(attributes.isRegularFile && Files.isExecutable(executable))
        val arguments = listOf(executable.toString()) + command.drop(1)
        if (resolveInvocation == null) check(approve(arguments.toList(), fields.toMap()))
        val builder = ProcessBuilder(arguments).redirectErrorStream(true)
        val environment = builder.environment().apply { clear() }
        val masks = mutableListOf<ByteArray>()
        val resolved = resolveInvocation?.invoke(arguments.toList(), fields.toMap(), !mask)
        try {
            check(resolved == null || resolved.keys == fields.keys)
            for ((name, ref) in fields) {
                val chars = resolved?.getValue(name) ?: resolve(ref)
                try {
                    require(chars.size in 1..16384 && '\u0000' !in chars)
                    environment[name] = chars.concatToString()
                    if (mask) masks.add(chars.concatToString().encodeToByteArray())
                } finally {
                    chars.fill('\u0000')
                }
            }
            val current = Files.readAttributes(executable, BasicFileAttributes::class.java)
            check(current.fileKey() == attributes.fileKey())
            check(current.lastModifiedTime() == attributes.lastModifiedTime())
            val child = builder.start()
            environment.clear()
            try {
                child.outputStream.close()
                child.inputStream.use { copyMasked(it, output, masks) }
                return child.waitFor()
            } finally {
                if (child.isAlive) child.destroyForcibly()
            }
        } finally {
            environment.clear()
            resolved?.values?.forEach { it.fill('\u0000') }
            masks.forEach { it.fill(0) }
        }
    }

}

private fun parseMappings(mappings: List<String>): Map<String, FieldRef> {
    require(mappings.size in 1..128)
    val fields = mappings.associate {
        val name = it.substringBefore('=')
        requireEnvironmentName(name)
        name to FieldRef.parse(it.substringAfter('=', ""))
    }
    require(fields.size == mappings.size && fields.values.map { it.vault }.distinct().size == 1)
    return fields
}

internal fun requireEnvironmentName(name: String) {
    require(name.matches(Regex("[A-Z_][A-Z0-9_]*")) && !unsafeEnvironmentName.matches(name))
}

private val unsafeEnvironmentName = Regex(
    ".*PATH|LD_.*|DYLD_.*|.*OPTIONS|.*_OPTS|.*PRELOAD.*|BASH_ENV|ENV|IFS|SHELLOPTS|HOME|" +
        "PYTHON.*|PERL.*|RUBY.*|GIT_.*|JDK_.*|JAVA_.*|DOTNET_.*|COMPLUS_.*|COMSPEC|SYSTEMROOT",
)

private fun copyMasked(input: InputStream, output: OutputStream, secrets: List<ByteArray>) {
    if (secrets.isEmpty()) {
        input.copyTo(output)
        return
    }
    val longest = secrets.maxOf { it.size }
    val source = PushbackInputStream(input.buffered(), longest)
    val mask = "[REDACTED]".toByteArray()
    val window = ByteArray(longest)
    try {
        while (true) {
            val first = source.read()
            if (first < 0) break
            val candidates = secrets.filter { it.first().toInt() and 255 == first }
            if (candidates.isEmpty()) {
                output.write(first)
            } else {
                window[0] = first.toByte()
                val count = 1 + source.readNBytes(window, 1, candidates.maxOf { it.size } - 1)
                val matched = candidates.filter { it.size <= count && it.indices.all { i -> window[i] == it[i] } }
                    .maxOfOrNull { it.size }
                if (matched == null) output.write(first) else output.write(mask)
                val used = matched ?: 1
                source.unread(window, used, count - used)
            }
        }
    } finally {
        window.fill(0)
    }
}
