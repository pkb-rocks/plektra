package rocks.pkb.plektra.training

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

class AgeEncryptorTest {

    // Public half of a throwaway key pair; the interop test generates its own pair.
    private val testRecipient = "age12uugjmvru09n47ef260u9kmwrdxtg857ku54d8vxff9cyrg9u9rqstcysa"

    @Test
    fun decodesRecipientToThirtyTwoBytes() {
        assertEquals(32, AgeEncryptor.decodeRecipient(testRecipient).size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRecipientWithBrokenChecksum() {
        AgeEncryptor.decodeRecipient(testRecipient.dropLast(1) + "q")
    }

    @Test
    fun headerFollowsAgeV1Layout() {
        val text = AgeEncryptor(testRecipient).encrypt(ByteArray(10)).toString(Charsets.ISO_8859_1)
        val lines = text.lines()
        assertEquals("age-encryption.org/v1", lines[0])
        assertTrue(lines[1].startsWith("-> X25519 "))
        assertTrue(lines[3].startsWith("--- "))
    }

    @Test
    fun referenceAgeCliDecryptsEmptySingleAndMultiChunkPayloads() {
        val age = ageTool("age")
        val keygen = ageTool("age-keygen")
        // CI installs a pinned age release and sets PLEKTRA_REQUIRE_AGE_CLI, so the test cannot skip there.
        if (System.getenv("PLEKTRA_REQUIRE_AGE_CLI") == "true") {
            assertTrue("age and age-keygen must be installed", age != null && keygen != null)
        }
        assumeTrue("age CLI not installed", age != null && keygen != null)
        // A fresh identity per run, so that no private key is stored in the repository.
        val identityFile = File.createTempFile("age-identity", ".txt").apply { delete(); deleteOnExit() }
        val keygenProcess = ProcessBuilder(keygen!!.path, "-o", identityFile.path).redirectErrorStream(true).start()
        val keygenOutput = keygenProcess.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals("age-keygen exit: $keygenOutput", 0, keygenProcess.waitFor())
        val recipient = identityFile.readLines().first { it.startsWith("# public key: ") }.removePrefix("# public key: ")
        for (size in listOf(0, 1, 64 * 1024, 64 * 1024 + 1, 200_000)) {
            val plaintext = Random(size).nextBytes(size)
            val encrypted = File.createTempFile("age-test", ".age").apply { writeBytes(AgeEncryptor(recipient).encrypt(plaintext)); deleteOnExit() }
            val process = ProcessBuilder(age!!.path, "-d", "-i", identityFile.path, encrypted.path).start()
            val decrypted = process.inputStream.readBytes()
            val error = process.errorStream.readBytes().toString(Charsets.UTF_8)
            assertEquals("age exit for size $size: $error", 0, process.waitFor())
            assertArrayEquals("payload of size $size", plaintext, decrypted)
        }
    }

    /** The reference tool from PATH or a common install location. */
    private fun ageTool(name: String): File? =
        (System.getenv("PATH").orEmpty().split(File.pathSeparator) +
            listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/home/linuxbrew/.linuxbrew/bin"))
            .filter { it.isNotEmpty() }
            .map { File(it, name) }
            .firstOrNull { it.canExecute() }
}
