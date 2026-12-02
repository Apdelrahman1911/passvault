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
) {
    fun run(command: List<String>, mappings: List<String>, mask: Boolean = true, output: OutputStream): Int {
        require(command.isNotEmpty() && Path.of(command.first()).isAbsolute() && mappings.size in 1..128)
        val fields = mappings.associate {
            val name = it.substringBefore('=')
            require(name.matches(Regex("[A-Z_][A-Z0-9_]*")) && !unsafe.matches(name))
            name to FieldRef.parse(it.substringAfter('=', ""))
        }
        require(fields.size == mappings.size && fields.values.map { it.vault }.distinct().size == 1)
        val executable = Path.of(command.first()).toRealPath()
        val attributes = Files.readAttributes(executable, BasicFileAttributes::class.java)
        require(attributes.isRegularFile && Files.isExecutable(executable))
        val arguments = listOf(executable.toString()) + command.drop(1)
        check(approve(arguments.toList(), fields.toMap()))
        val builder = ProcessBuilder(arguments).redirectErrorStream(true)
        val environment = builder.environment().apply { clear() }
        val masks = mutableListOf<ByteArray>()
        try {
            for ((name, ref) in fields) {
                val chars = resolve(ref)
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
            masks.forEach { it.fill(0) }
        }
    }

    private companion object {
        val unsafe = Regex(
            ".*PATH|LD_.*|DYLD_.*|.*OPTIONS|.*_OPTS|.*PRELOAD.*|BASH_ENV|ENV|IFS|SHELLOPTS|HOME|" +
                "PYTHON.*|PERL.*|RUBY.*|GIT_.*|JDK_.*|JAVA_.*|DOTNET_.*|COMPLUS_.*|COMSPEC|SYSTEMROOT",
        )
    }
}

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
