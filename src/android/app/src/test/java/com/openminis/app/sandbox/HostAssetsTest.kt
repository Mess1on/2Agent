package com.openminis.app.sandbox

import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class HostAssetsTest {
    private fun fixture(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("host-install-").toFile()
        try { block(dir) } finally {
            dir.listFiles()?.forEach { it.setWritable(true); it.delete() }
            dir.delete()
        }
    }

    @Test fun missingCertFailsWithAssetNameNotGenericRootError() = fixture { dir ->
        val err = assertThrows(ChrootFailure::class.java) {
            HostCommands.installAssets(dir) {
                if (it == "phone/ca.pem") throw FileNotFoundException(it)
                "fixture".byteInputStream()
            }
        }
        assertEquals("CLI-01", err.stage)
        assertTrue(err.message.orEmpty().contains("phone/ca.pem"))
        assertFalse(HostCommands.complete(dir))
    }

    @Test fun emptyCertIsNotAnInstallation() = fixture { dir ->
        val err = assertThrows(ChrootFailure::class.java) {
            HostCommands.installAssets(dir) { (if (it == "phone/ca.pem") "" else "fixture").byteInputStream() }
        }
        assertEquals("CLI-02", err.stage)
        assertFalse(HostCommands.complete(dir))
    }

    @Test fun readyMarkerCannotHideRemovedFiles() = fixture { dir ->
        HostCommands.installAssets(dir) { it.byteInputStream() }
        assertFalse(HostCommands.complete(dir))
        File(dir, "ready").createNewFile()
        assertTrue(HostCommands.complete(dir))
        val ca = File(dir, "ca.pem")
        assertEquals("phone/ca.pem", ca.readText())
        ca.setWritable(true)
        assertTrue(ca.delete())
        assertFalse(HostCommands.complete(dir))
    }
}
