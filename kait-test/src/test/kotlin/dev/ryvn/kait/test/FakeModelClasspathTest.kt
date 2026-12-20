package dev.ryvn.kait.test

import java.io.File
import java.net.JarURLConnection
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertTrue

class FakeModelClasspathTest {

    private fun classBytes(prefix: String): Map<String, ByteArray> {
        val found = mutableMapOf<String, ByteArray>()
        val roots = javaClass.classLoader.getResources("dev/ryvn/kait/test")
        while (roots.hasMoreElements()) {
            val root = roots.nextElement()
            when (root.protocol) {
                "file" -> File(root.toURI()).listFiles()
                    ?.filter { (it.name == "$prefix.class" || it.name.startsWith("$prefix$")) && it.name.endsWith(".class") }
                    ?.forEach { found[it.name] = it.readBytes() }
                "jar" -> {
                    val jar: JarFile = (root.openConnection() as JarURLConnection).jarFile
                    jar.entries().asSequence()
                        .filter {
                            val name = it.name.substringAfterLast('/')
                            (name == "$prefix.class" || name.startsWith("$prefix$")) && name.endsWith(".class")
                        }
                        .forEach { entry ->
                            found[entry.name.substringAfterLast('/')] =
                                jar.getInputStream(entry).use { it.readBytes() }
                        }
                }
            }
        }
        return found
    }

    private fun ByteArray.mentions(text: String): Boolean =
        String(this, Charsets.ISO_8859_1).contains(text)

    @Test
    fun `FakeModel and FakeStep classes reference no JUnit type`() {
        val fake = classBytes("FakeModel") + classBytes("FakeStep")
        assertTrue("FakeModel.class" in fake, fake.keys.toString())
        assertTrue("FakeStep.class" in fake, fake.keys.toString())
        for ((name, bytes) in fake) {
            assertTrue(!bytes.mentions("org/junit"), "$name references JUnit")
        }
        val contract = classBytes("ExecutionStoreContract")
        assertTrue(
            contract.values.any { it.mentions("org/junit") },
            "positive control: ExecutionStoreContract should reference JUnit, found ${contract.keys}",
        )
    }
}
