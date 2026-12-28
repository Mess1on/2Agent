package com.openminis.app.sandbox

import android.content.Context
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.channels.FileChannel
import java.security.MessageDigest

/** Blocking; call from the shell worker, after choosing the Android (not guest) paths.
 * All executable mappings live in the installed nativeLibraryDir. Only data, script
 * sources and symlinks are cached. Never chmod or execute a file copied from assets. */
object AgentRuntime {
    private data class Entry(val digest: String, val source: String, val dst: String)
    private data class Ready(val root: File, val native: File, val dir: File, val files: List<Entry>)
    private var ready: Ready? = null
    private var checkedAt = 0L

    @JvmStatic fun toolDir(context: Context): File = File(prepare(context), "bin")

    /** Only packaged, stdio-only adapters run as the app. No shell, workspace,
     * user environment, credential files or user-supplied argv on this path. */
    internal fun startCore(context: Context, pi: Boolean): Process {
        val base = prepare(context, verify = true)
        val exe = File(base, if (pi) "bin/node" else "bin/python3")
        val script = File(base, if (pi) "cores/pi.mjs" else "cores/freehand.py")
        val args = if (pi) listOf(exe.absolutePath, "--v8-pool-size=1", script.absolutePath)
                   else listOf(exe.absolutePath, script.absolutePath)
        val builder = ProcessBuilder(args).directory(base)
        builder.environment().apply {
            clear()
            put("PATH", "/system/bin")
            put("LANG", "C.UTF-8")
            put("PYTHONDONTWRITEBYTECODE", "1")
            if (pi) {
                put("HOME", base.absolutePath)
                put("TMPDIR", context.cacheDir.absolutePath)
                put("UV_USE_IO_URING", "0")
                put("UV_THREADPOOL_SIZE", "2")
            }
        }
        return SpawnSignalMask.start(builder)
    }

    /** Only on explicit selection, before any request. No command, key or
     * model argument from the conversation enters the shell command. */
    internal fun startPiCompat(context: Context, sessionId: String): Process {
        val base = prepare(context, verify = true)
        fun quoted(relative: String) = "'" + File(base, relative).absolutePath.replace("'", "'\\''") + "'"
        return CoreSandbox.start(context, sessionId,
            "exec ${quoted("bin/node")} ${quoted("cores/pi.mjs")}")
    }

    private fun sha(input: InputStream): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            hash.update(buf, 0, n)
        }
        val hex = "0123456789abcdef"
        return buildString(64) {
            for (b in hash.digest()) {
                append(hex[(b.toInt() and 255) ushr 4]); append(hex[b.toInt() and 15])
            }
        }
    }

    private fun Ready.valid(full: Boolean): Boolean = runCatching {
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return false
        files.all { (digest, src, name) ->
            val f = File(dir, name)
            if (digest == "link") {
                Files.readSymbolicLink(f.toPath()) == File(native, src).toPath()
            } else Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS) && !f.canWrite() &&
                (!full || f.inputStream().use(::sha) == digest)
        }
    }.getOrDefault(false)

    private fun discard(file: File) {
        if (Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) file.listFiles()?.forEach(::discard)
        Files.deleteIfExists(file.toPath())
    }

    @Synchronized private fun prepare(context: Context, verify: Boolean = false): File {
        val root = File(context.noBackupFilesDir, "agent-runtime")
        val native = File(checkNotNull(context.applicationInfo.nativeLibraryDir))
        ready?.let {
            if (it.root == root && it.native == native) {
                val now = System.nanoTime()
                if (!verify && now - checkedAt in 0L..1_000_000_000L) return it.dir
                if (it.valid(verify)) { checkedAt = now; return it.dir }
            }
        }
        val index = context.assets.open("agent-runtime/runtime.txt").bufferedReader().use { it.readText() }
        val files = index.lineSequence().filter { it.isNotBlank() }.map {
            val (digest, src, dst) = it.split(' ')
            require(dst.split('/').all { part -> part.isNotEmpty() && part != "." && part != ".." })
            Entry(digest, src, dst)
        }.toList()
        val version = (native.absolutePath + "\n" + index).byteInputStream().use(::sha)
        val dir = File(root, version)
        val state = Ready(root, native, dir, files)
        val libraries = files.filter { it.digest == "link" }.map { it.source } +
            listOf("libagent_ld.so", "libagent_node.so", "libagent_python3.so")
        for (name in libraries.distinct()) {
            val f = File(native, name)
            check(f.isFile && f.canExecute() && !f.canWrite()) { "Missing read-only native runtime: $name" }
        }
        root.mkdirs()
        check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        FileChannel.open(File(root, "install.lock").toPath(), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use {
                if (!state.valid(true)) {
                    val tmp = File(root, "installing")
                    discard(tmp)
                    check(tmp.mkdir())
                    try {
                        for ((digest, src, dst) in files) {
                            val f = File(tmp, dst)
                            f.parentFile!!.mkdirs()
                            if (digest == "link") {
                                Files.createSymbolicLink(f.toPath(), File(native, src).toPath())
                            } else {
                                context.assets.open(src).use { input ->
                                    f.outputStream().use { output -> input.copyTo(output, 65536) }
                                }
                                check(f.setReadOnly())
                            }
                        }
                        check(state.copy(dir = tmp).valid(true)) { "Agent runtime asset mismatch" }
                        discard(dir)
                        check(tmp.renameTo(dir)) { "Agent runtime publication failed" }
                    } finally { discard(tmp) }
                }
            }
        }
        checkedAt = System.nanoTime()
        ready = state
        return dir
    }
}
