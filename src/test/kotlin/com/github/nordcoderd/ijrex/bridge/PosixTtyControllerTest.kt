package com.github.nordcoderd.ijrex.bridge

import com.github.nordcoderd.ijrex.idea.RexBridgeCommandBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

class PosixTtyControllerTest {

    @Test
    fun `parses rows and cols from stty size output`() {
        assertEquals(135 to 22, PosixTtyController.parseSttySize("22 135\n"))
        assertEquals(80 to 24, PosixTtyController.parseSttySize("  24   80  "))
        assertNull(PosixTtyController.parseSttySize("stty: /dev/tty: Device not configured"))
        assertNull(PosixTtyController.parseSttySize("0 0"))
    }

    @Test
    fun `reads real PTY dimensions, enters raw mode, and handles SIGWINCH over inherited stdin`() {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        assumeTrue("POSIX PTY test runs on macOS/Linux", os.contains("mac") || os.contains("linux"))

        val javaExe = RexBridgeCommandBuilder.resolveRuntimeJavaExecutable()
        val testCp = RexBridgeCommandBuilder.resolveClassLocation(PosixTtyProbeMain::class.java)
        val cp = listOfNotNull(RexBridgeCommandBuilder.resolveRuntimeClasspath(), testCp).joinToString(java.io.File.pathSeparator)

        // Spawn a Python harness that allocates a real PTY (22x135), runs PosixTtyProbe inside it,
        // then resizes the PTY to 30x110 and sends SIGWINCH.
        val pyScript = """
import fcntl, os, pty, signal, struct, subprocess, termios, time

master, slave = pty.openpty()
fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 22, 135, 0, 0))

p = subprocess.Popen(
    [${pyQuote(javaExe)}, "-Djava.awt.headless=true", "-cp", ${pyQuote(cp)}, "${PosixTtyProbeMain::class.java.name}"],
    stdin=slave, stdout=slave, stderr=slave,
    close_fds=True,
)
os.close(slave)

buf = bytearray()
resized = False
deadline = time.time() + 10
while time.time() < deadline:
    try:
        chunk = os.read(master, 4096)
        if not chunk:
            break
        buf.extend(chunk)
        if not resized and b"READY" in buf:
            fcntl.ioctl(master, termios.TIOCSWINSZ, struct.pack("HHHH", 30, 110, 0, 0))
            os.kill(p.pid, signal.SIGWINCH)
            resized = True
        if b"DONE" in buf:
            break
    except OSError:
        break
p.wait(timeout=5)
os.close(master)
print(buf.decode("utf-8", "replace"))
        """.trimIndent()

        val proc = ProcessBuilder("python3", "-c", pyScript)
            .redirectErrorStream(true)
            .start()
        val finished = proc.waitFor(15, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        val output = proc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)

        assertTrue("PTY probe timed out. Output:\n$output", finished)
        assertTrue("Expected initial size 135x22 in output:\n$output", output.contains("INITIAL:135x22"))
        assertTrue("Expected raw mode (-icanon/-echo) in output:\n$output", output.contains("RAW_OK:true"))
        assertTrue("Expected SIGWINCH resized size 110x30 in output:\n$output", output.contains("RESIZED:110x30"))
    }

    private fun pyQuote(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

object PosixTtyProbeMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val tty = PosixTtyController()
        tty.enterRawMode()
        try {
            val (cols, rows) = tty.currentSize()
            val sttyAll = ProcessBuilder("/bin/stty", "-a")
                .redirectInput(ProcessBuilder.Redirect.INHERIT)
                .redirectErrorStream(true)
                .start()
                .inputStream.bufferedReader().readText()
            val rawOk = sttyAll.contains("-icanon") && sttyAll.contains("-echo")

            val resizedLatch = java.util.concurrent.CountDownLatch(1)
            val resizedStr = java.util.concurrent.atomic.AtomicReference("NONE")
            tty.onResize { c, r ->
                resizedStr.set("${c}x${r}")
                resizedLatch.countDown()
            }

            println("INITIAL:${cols}x${rows}")
            println("RAW_OK:$rawOk")
            println("READY")
            System.out.flush()

            resizedLatch.await(5, TimeUnit.SECONDS)
            println("RESIZED:${resizedStr.get()}")
            println("DONE")
            System.out.flush()
        } finally {
            tty.restoreMode()
        }
    }
}
