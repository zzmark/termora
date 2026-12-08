package app.termora.plugin.internal.rdp

import app.termora.Application
import app.termora.ApplicationScope
import app.termora.Disposable
import app.termora.Host
import app.termora.I18n
import app.termora.OptionPane
import org.apache.commons.text.StringEscapeUtils
import org.slf4j.LoggerFactory
import java.awt.Window
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/** Independent macOS client windows, owned by the application rather than a terminal tab. */
internal class FreeRDPClient private constructor() : Disposable {
    companion object {
        private val log = LoggerFactory.getLogger(FreeRDPClient::class.java)

        @Volatile
        private var current: FreeRDPClient? = null

        fun getInstance(): FreeRDPClient = ApplicationScope.forApplicationScope()
            .getOrCreate(FreeRDPClient::class) { FreeRDPClient() }.also { current = it }

        fun hasOpenConnections(): Boolean = current?.sessions?.isNotEmpty() == true

        internal fun executable(
            appPath: String = Application.getAppPath(),
            override: String? = System.getProperty("termora.freerdp.path"),
        ): File {
            val file = when {
                !override.isNullOrBlank() -> File(override)
                appPath.isNotBlank() -> File(
                    File(appPath).parentFile.parentFile,
                    "app/dylib/freerdp/bin/sdl-freerdp",
                )
                else -> File("build/freerdp/macos/bin/sdl-freerdp")
            }
            if (!file.isFile || !file.canExecute()) {
                throw IOException(I18n.getString("termora.rdp.error.freerdp-missing"))
            }
            return file
        }
    }

    private val sessions = ConcurrentHashMap.newKeySet<Session>()
    private val disposed = AtomicBoolean()
    private val shutdownHook = Thread({ dispose() }, "Termora-FreeRDP-Shutdown").also {
        Runtime.getRuntime().addShutdownHook(it)
    }

    fun launch(host: Host, owner: Window) {
        if (disposed.get()) return
        val session = Session(host, owner)
        sessions.add(session)
        if (disposed.get()) {
            sessions.remove(session)
            session.close()
        } else {
            session.thread.start()
        }
    }

    override fun dispose() {
        disposed.set(true)
        sessions.forEach(Session::close)
        sessions.clear()
        if (current === this) current = null
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
    }

    private inner class Session(private val host: Host, private val owner: Window) : AutoCloseable {
        private val stopped = AtomicBoolean()
        private val failureShown = AtomicBoolean()
        private val client = FreeRDPProcess()
        val thread: Thread = Thread.ofVirtual().name("Termora-FreeRDP").unstarted(::run)

        private fun run() {
            try {
                if (stopped.get()) return
                val executable = executable()
                val settings = RDPSettings.fromExtras(host.options.extras)
                // Validate before opening a proxy or prompting for SSH credentials.
                FreeRDPArguments.build(host, settings, host.host, host.port, false)
                RDPConnection.open(host, owner, stopped::get) { error ->
                    reportFailure(error)
                    close()
                }.use { connection ->
                    if (stopped.get()) return
                    val arguments = FreeRDPArguments.build(
                        host, settings, connection.address, connection.port, connection.isForwarded,
                    )
                    var stderrTail = String()
                    val exitCode = client.run(executable, arguments) { stderrTail = it }
                    if (exitCode != 0 && !stopped.get()) {
                        if (stderrTail.isNotBlank()) {
                            log.warn(
                                "FreeRDP client exited with code {} for {}:{}: {}",
                                exitCode,
                                host.host,
                                host.port,
                                stderrTail,
                            )
                        }
                        reportFailure(IOException(I18n.getString("termora.rdp.error.freerdp-exit", exitCode)))
                    }
                }
            } catch (e: Exception) {
                if (!stopped.get()) reportFailure(e)
            } finally {
                client.close()
                sessions.remove(this)
            }
        }

        private fun reportFailure(error: Exception) {
            if (disposed.get() || !failureShown.compareAndSet(false, true)) return
            log.warn("FreeRDP session failed for {}:{}: {}", host.host, host.port, error.message, error)
            SwingUtilities.invokeLater {
                if (disposed.get() || !owner.isDisplayable) return@invokeLater
                OptionPane.showMessageDialog(
                    owner,
                    StringEscapeUtils.escapeHtml4(error.localizedMessage ?: error.javaClass.simpleName),
                    title = I18n.getString("termora.rdp.error.startup"),
                    messageType = JOptionPane.ERROR_MESSAGE,
                )
            }
        }

        override fun close() {
            stopped.set(true)
            client.close()
            thread.interrupt()
        }
    }
}
