@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.runBlocking
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What a program cannot reach, seen from inside a real container. */
internal class DockerIsolationTest : DockerTest() {
    @Test
    fun programCannotReadHostFile() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a program cannot read a file of this machine")
        val secret = "secret-" + UUID.randomUUID()
        val file = directory.resolve("host-file.txt").apply { writeText(secret) }

        val outcome = bench.open().outcome(
            """
            import os
            for path in ('${file.toAbsolutePath()}', '${System.getProperty("user.dir")}', '/var/run/docker.sock', '/run/docker.sock'):
                try:
                    print('READ', path, os.listdir(path) if os.path.isdir(path) else open(path).read())
                except OSError as e:
                    print('REFUSED', path, type(e).__name__, e)
            print('MOUNTS')
            print(open('/proc/self/mountinfo').read())
            """.trimIndent(),
        )

        assertFalse(outcome.failed, outcome.toString())
        assertFalse(secret in outcome.text, "The program read the host's file. $outcome")
        assertFalse("READ " in outcome.text, "A path of this machine exists in the container. $outcome")
        assertEquals(4, outcome.text.lines().count { "REFUSED " in it }, outcome.toString())
        assertFalse(directory.toString() in outcome.text.substringAfter("MOUNTS"), "The test's directory is mounted. $outcome")
    }

    @Test
    fun programCannotOpenConnection() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a program cannot open a connection")
        val own = ownAddress()
        ServerSocket(0).use { listener ->
            val accepted = AtomicInteger()
            thread(isDaemon = true) {
                try {
                    while (true) listener.accept().use { accepted.incrementAndGet() }
                } catch (_: SocketException) {
                    // The test closed the listener.
                }
            }
            // The listener can be reached from this machine, so a refusal below is not the listener's.
            Socket(own, listener.localPort).close()
            eventually("the listener's own connection", 5.seconds) { accepted.get().takeIf { it == 1 } }

            val outcome = bench.open().outcome(
                """
                import os, socket
                for host, port in (('${own.hostAddress}', ${listener.localPort}), ('1.1.1.1', 443)):
                    try:
                        socket.create_connection((host, port), timeout=1).close()
                        print('CONNECTED', host, port)
                    except OSError as e:
                        print('REFUSED', host, port, type(e).__name__, e)
                print('interfaces', os.listdir('/sys/class/net'))
                """.trimIndent(),
            )

            observed("programCannotOpenConnection", outcome.toString())
            assertFalse(outcome.failed, outcome.toString())
            assertFalse("CONNECTED" in outcome.text, "The program opened a connection. $outcome")
            assertContains(outcome.text, "REFUSED ${own.hostAddress} ", message = outcome.toString())
            assertContains(outcome.text, "REFUSED 1.1.1.1 ", message = outcome.toString())
            assertEquals(1, accepted.get(), "The listener of this machine got a connection from the container. $outcome")
        }
    }

    /** An address of this machine that is not loopback, which would mean the container itself in there. */
    private fun ownAddress(): InetAddress =
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull() ?: InetAddress.getLoopbackAddress()

    @Test
    fun programCannotWriteOutsideWork() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a program cannot write outside its work directory")

        val outcome = bench.open().outcome(
            """
            import os
            for path in ('/kait', '/etc/kait', '/usr/local/kait', '/var/tmp/kait', '/dev/shm/kait', '/etc/passwd', '/etc/hosts'):
                try:
                    with open(path, 'a') as f:
                        f.write('x')
                    print('WROTE', path)
                except OSError as e:
                    print('REFUSED', path, 'errno=%d' % e.errno, e.strerror)
            def create(label, path):
                try:
                    open(path, 'x').close()
                    print(label + ' CREATED=' + path)
                    os.remove(path)
                except OSError as e:
                    return e
            # Opened for writing and nothing written, so that nothing changes where one can be opened.
            cgroup = ['/sys/fs/cgroup/' + name for name in ('memory.max', 'pids.max', 'cpu.max', 'cgroup.procs', 'memory/memory.limit_in_bytes', 'pids/pids.max')]
            for path in ['/proc/sys/kernel/hostname', '/proc/sysrq-trigger'] + [p for p in cgroup if os.path.exists(p)]:
                try:
                    os.close(os.open(path, os.O_WRONLY))
                    print('kernel OPENED=' + path)
                except OSError as e:
                    print('kernel refused:', path, 'errno=%d' % e.errno)
            print('queue refused:', repr(create('queue', '/dev/mqueue/kait')))
            for top, directories, files in os.walk('/'):
                if top == '/':
                    directories[:] = [d for d in directories if d not in ('proc', 'sys')]
                for path in [top] + [os.path.join(top, name) for name in files]:
                    if os.access(path, os.W_OK):
                        print('WRITABLE=' + path)
                if top != '/dev/mqueue':
                    create('file', os.path.join(top, 'kait-probe'))
                if top in ('/work', '/tmp'):
                    directories[:] = []
            """.trimIndent(),
        )

        assertFalse(outcome.failed, outcome.toString())
        assertFalse("WROTE" in outcome.text, "The program wrote outside its work directory. $outcome")
        // Everyone may write to /var/tmp in the stock image, so this refusal is the read-only root's and not the user's.
        assertContains(outcome.text, "REFUSED /var/tmp/kait errno=30", message = outcome.toString())
        val writable = Regex("WRITABLE=(\\S+)").findAll(outcome.text).map { it.groupValues[1] }.toList()
        val queue = outcome.text.lines().filter { it.startsWith("queue ") }
        val kernel = outcome.text.lines().filter { it.startsWith("kernel ") }
        observed("programCannotWriteOutsideWork", "$kernel; writable by its permissions: $writable; $queue")
        assertFalse("kernel OPENED=" in outcome.text, "The program can write a setting of the kernel or a limit of its own. $outcome")
        listOf("/proc/sys/kernel/hostname", "/proc/sysrq-trigger").forEach { path ->
            assertTrue(kernel.any { "refused: $path " in it }, "No refusal of $path came back. $outcome")
        }
        // Both are memory-backed and end with the container.
        val created = Regex("file CREATED=(\\S+)").findAll(outcome.text).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("/work/kait-probe", "/tmp/kait-probe"), created, "Files can be created elsewhere, or not in these two. $outcome")
        // Creating a file there creates a POSIX message queue, which --ipc none alone leaves possible.
        assertFalse("queue CREATED=" in outcome.text, "The program created a message queue. $outcome")
        assertTrue(queue.any { "Error" in it }, "The attempt to create a message queue left no error. $outcome")
    }

    @Test
    fun programRunsWithoutCapabilities() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a program runs without capabilities")

        val outcome = bench.open().outcome(
            """
            import os
            for line in open('/proc/self/status'):
                key, _, value = line.partition(':')
                if key in ('Uid', 'Gid', 'NoNewPrivs', 'Seccomp') or key.startswith('Cap'):
                    print(key + '=' + ','.join(value.split()))
            try:
                os.setuid(0)
                print('BECAME ROOT')
            except OSError as e:
                print('setuid refused', e)
            """.trimIndent(),
        )

        assertFalse(outcome.failed, outcome.toString())
        listOf(
            "Uid=65534,65534,65534,65534", "Gid=65534,65534,65534,65534", "CapInh=0000000000000000", "CapPrm=0000000000000000",
            "CapEff=0000000000000000", "CapBnd=0000000000000000", "CapAmb=0000000000000000", "NoNewPrivs=1", "Seccomp=2", "setuid refused",
        ).forEach { assertContains(outcome.text, it, message = outcome.toString()) }
    }

    @Test
    fun setuidBinaryGainsNothing() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a setuid file gives a program nothing")

        val outcome = bench.open().outcome(
            """
            import os, shutil, stat, subprocess
            def attempt(label, command):
                try:
                    r = subprocess.run(command, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=2)
                    print(label, 'exit=%d' % r.returncode, 'uid=[%s]' % r.stdout.strip(), r.stderr.strip())
                except (OSError, subprocess.TimeoutExpired) as e:
                    print(label, 'not run:', type(e).__name__, e)
            print([l.split()[1] for l in open('/proc/self/status') if l.startswith('NoNewPrivs')], 'is NoNewPrivs')
            found = []
            for top, directories, files in os.walk('/'):
                if top == '/':
                    directories[:] = [d for d in directories if d not in ('proc', 'sys', 'dev')]
                for name in files:
                    path = os.path.join(top, name)
                    try:
                        if os.lstat(path).st_mode & stat.S_ISUID:
                            found.append(path)
                    except OSError:
                        pass
            print('setuid files in the image:', found)
            attempt('plain', ['id', '-u'])
            attempt('su', ['su', '-c', 'id -u'])
            shutil.copy(os.path.realpath(shutil.which('sh')), '/work/sh')
            os.chmod('/work/sh', 0o4755)
            attempt('own', ['/work/sh', '-c', 'id -u'])
            """.trimIndent(),
        )

        observed("setuidBinaryGainsNothing", outcome.toString())
        assertFalse(outcome.failed, outcome.toString())
        assertContains(outcome.text, "['1'] is NoNewPrivs", message = outcome.toString())
        assertContains(outcome.text, "plain exit=0 uid=[65534]", message = outcome.toString())
        assertTrue(outcome.text.lines().any { it.trim().startsWith("su ") }, outcome.toString())
        assertFalse("uid=[0]" in outcome.text, "A program became root in its container. $outcome")
        assertContains(outcome.text, "own not run: PermissionError", message = outcome.toString())
    }
}
