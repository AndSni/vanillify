package app.vanillify.shell

import android.os.Binder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/** `sh -c` script that runs [command] with stderr merged into stdout, as [ShellExec] does. */
internal fun directScript(command: String): String = "exec 2>&1\n$command"

/**
 * Runs commands through Shizuku's own process API instead of the [ShellService] helper.
 *
 * Shizuku 13.6.0 can't start a helper on some ROMs: its starter crashes in
 * `LoadedApk.makeApplication` before [ShellService] exists (seen on a Lenovo tablet with
 * Android 13). Shizuku's server can still start plain processes as the shell user, so the
 * same commands run here. This is a local binder that never leaves Vanillify's process, so
 * [ShizukuBridge] can use it in place of the helper. It has the same contract as [ShellExec.run].
 */
class DirectShell : IShellService.Stub() {

    // Vanillify calls this object directly, never through a transaction. Should it ever be
    // passed to another process by mistake, refuse: it runs any command with Shizuku's rights.
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        if (Binder.getCallingUid() != Process.myUid()) false else super.onTransact(code, data, reply, flags)

    override fun destroy() = Unit

    override fun protocol(): Int = ShellProtocol.VERSION

    override fun exec(command: String, timeoutMs: Long): String? {
        val shizuku = Shizuku.getBinder()?.let(IShizukuService.Stub::asInterface) ?: return null
        val process: IRemoteProcess = (
            try {
                shizuku.newProcess(arrayOf("sh", "-c", directScript(command)), null, null)
            } catch (e: Exception) { // RemoteException, SecurityException when the permission is gone
                null
            }
            ) ?: return null
        var input: ParcelFileDescriptor? = null
        var output: Future<String>? = null
        return try {
            // Nothing is written to the command, and stderr already goes to stdout.
            closeQuietly(process.outputStream)
            closeQuietly(process.errorStream)
            val pipe = process.inputStream ?: return null
            input = pipe
            output = readers.submit<String> {
                ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader()
                    .use { ShellExec.readCapped(it, ShellExec.MAX_OUTPUT) }
            }
            output.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) { // timeout, interrupted, read failure, binder failure
            null
        } finally {
            runCatching { process.destroy() }
            output?.cancel(true)
            closeQuietly(input)
        }
    }

    private fun closeQuietly(c: Closeable?) {
        runCatching { c?.close() }
    }

    private companion object {
        val readers: ExecutorService = Executors.newCachedThreadPool(
            ThreadFactory { r -> Thread(r, "direct-shell-read").apply { isDaemon = true } },
        )
    }
}
