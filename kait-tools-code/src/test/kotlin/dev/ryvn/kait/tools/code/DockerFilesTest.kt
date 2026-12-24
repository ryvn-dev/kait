@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.runBlocking
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/** What a run leaves behind for the application's files and for the next run. */
internal class DockerFilesTest : DockerTest() {
    @Test
    fun changedInputFileStaysInTheContainer() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a changed input file stays in the container")
        val text = "region,amount\nNorth,10\n"
        val sheet = directory.resolve("sales.csv").apply { writeText(text) }
        val modified = sheet.getLastModifiedTime()
        val sandbox = bench.open()

        val changed = sandbox.outcome(
            """
            import os
            print('first=%r' % open('/work/in/sales.csv').read())
            with open('/work/in/sales.csv', 'w') as f:
                f.write('rewritten')
            print('second=%r' % open('/work/in/sales.csv').read())
            os.remove('/work/in/sales.csv')
            print('left=%s' % os.listdir('/work/in'))
            """.trimIndent(),
            files = listOf(sheet),
        )

        assertFalse(changed.failed, changed.toString())
        listOf("first='region,amount\\nNorth,10\\n'", "second='rewritten'", "left=[]").forEach {
            assertContains(changed.text, it, message = changed.toString())
        }
        assertEquals(text, sheet.readText(), "The application's file was changed. $changed")
        assertEquals(modified, sheet.getLastModifiedTime(), "The application's file was touched. $changed")

        val next = sandbox.outcome("print('again=%r' % open('/work/in/sales.csv').read())", files = listOf(sheet))
        assertContains(next.text, "again='region,amount\\nNorth,10\\n'", message = next.toString())
    }

    @Test
    fun nothingSurvivesToTheNextCall() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that nothing survives to the next call")
        val sandbox = bench.open()

        val first = sandbox.outcome(
            """
            import socket, subprocess
            for path in ('/work/marker', '/work/out/marker', '/tmp/marker'):
                with open(path, 'w') as f:
                    f.write('x')
            subprocess.Popen(['sleep', '60'], start_new_session=True)
            print('host=%s.' % socket.gethostname())
            """.trimIndent(),
        )
        assertFalse(first.failed, first.toString())
        bench.assertNoContainerLeft(first)

        val second = sandbox.outcome(
            """
            import os, socket
            print('found=%s' % [p for p in ('/work/marker', '/work/out/marker', '/tmp/marker') if os.path.exists(p)])
            commands = [open('/proc/%s/cmdline' % p, 'rb').read() for p in os.listdir('/proc') if p.isdigit()]
            print('sleeping=%d' % sum(c.startswith(b'sleep') for c in commands))
            print('host=%s.' % socket.gethostname())
            """.trimIndent(),
        )
        assertFalse(second.failed, second.toString())
        assertContains(second.text, "found=[]", message = second.toString())
        assertContains(second.text, "sleeping=0", message = second.toString())
        assertNotEquals(host(first), host(second), "Both calls ran in one container.")
        bench.assertNoContainerLeft(second)
    }

    private fun host(outcome: Outcome): String =
        checkNotNull(Regex("host=(\\S+)\\.").find(outcome.text)) { "No host name came back. $outcome" }.groupValues[1]
}
