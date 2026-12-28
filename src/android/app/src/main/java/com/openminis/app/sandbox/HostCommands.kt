package com.openminis.app.sandbox

import android.content.Context
import android.system.Os
import java.io.File
import java.util.UUID
import java.nio.file.Files

/** Install no executable in the writable data tree. Links point only to the
 * package manager's read-only native libraries. Script interpreters are
 * invoked explicitly to support Android's W^X policy. */
internal object HostCommands {
    private val assets = listOf("mcp.zip", "open.sh", "ca.pem")
    @Volatile private var cache:File? = null
    fun directory(ctx:Context):File = cache ?: synchronized(this) {
        cache ?: prepare(ctx).also {cache=it}
    }

    internal fun complete(dir: File): Boolean = File(dir, "ready").isFile && assets.all { name ->
        val file = File(dir, name)
        Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) && file.length() > 0
    }

    internal fun installAssets(dir: File, open: (String) -> java.io.InputStream) {
        for (asset in assets) {
            val file = File(dir, asset)
            val source = try { open("phone/$asset") } catch (e: java.io.FileNotFoundException) {
                throw ChrootFailure("CLI-01", "安装包缺少 phone/$asset，请重新安装完整包", e)
            }
            val bytes = source.use { input -> file.outputStream().use { input.copyTo(it, 65536) } }
            if (bytes == 0L || !file.setReadOnly()) throw ChrootFailure("CLI-02", "命令资源安装失败：$asset")
        }
    }
    private fun prepare(ctx:Context):File {
        val lib=File(ctx.applicationInfo.nativeLibraryDir,"libphonecli.so")
        check(lib.isFile && !lib.canWrite()) { "2Agent: native CLI not installed" }
        val parent = File(ctx.filesDir,"host-tools")
        val dir = File(parent,"cli-${com.openminis.app.BuildConfig.VERSION_CODE}-${Integer.toHexString(lib.path.hashCode())}")
        val names = NativeOffloadServer.registeredHandlers + setOf("minis-open","xdg-open","minis-mcp-cli")
        val bin=File(dir,"bin")
        if (complete(dir) && names.all { n -> runCatching { Files.readSymbolicLink(File(bin,n).toPath()).toString()==lib.path }.getOrDefault(false) }) return bin
        check(parent.isDirectory || parent.mkdirs())
        val tmp=File(parent,".cli-${UUID.randomUUID()}")
        check(tmp.mkdir())
        val tmpBin=File(tmp,"bin")
        try {
            check(tmpBin.mkdir())
            installAssets(tmp) { ctx.assets.open(it) }
            names.forEach { n ->
                require(n.matches(Regex("[A-Za-z0-9_-]+")))
                Os.symlink(lib.path,File(tmpBin,n).absolutePath)
            }
            check(File(tmp,"ready").createNewFile())
            if(dir.exists()) check(dir.renameTo(File(parent,".superseded-${UUID.randomUUID()}")))
            check(tmp.renameTo(dir))
            return bin
        } finally {
            // Never recurse into a symlink, a previous install or a user's workspace.
            if (Files.isDirectory(tmp.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isDirectory(tmpBin.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    tmpBin.listFiles()?.forEach { it.delete() }
                }
                tmpBin.delete()
                (assets + "ready").forEach { File(tmp, it).delete() }
                tmp.delete()
            }
        }
    }
}
