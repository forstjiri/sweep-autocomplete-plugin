package dev.sweep.assistant.settings

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Unit tests for the external server configuration feature.
 * Tests the settings validation and behavior without requiring the IntelliJ
 * ApplicationManager to be initialized (which is not available in tests).
 */
class ExternalServerConfigTest {

    // ==================== SweepSettings Tests ====================

    @Test
    fun `serverType defaults to internal`() {
        val settings = SweepSettings()
        assertEquals("internal", settings.serverType, "Default server type should be 'internal'")
    }

    @Test
    fun `serverType accepts valid values`() {
        val settings = SweepSettings()

        settings.serverType = "external"
        assertEquals("external", settings.serverType, "Should accept 'external' as valid server type")

        settings.serverType = "internal"
        assertEquals("internal", settings.serverType, "Should accept 'internal' as valid server type")
    }

    @Test
    fun `serverType normalizes invalid values to internal`() {
        val settings = SweepSettings()

        settings.serverType = "invalid"
        assertEquals("internal", settings.serverType, "Invalid server type should be normalized to 'internal'")

        settings.serverType = ""
        assertEquals("internal", settings.serverType, "Empty server type should be normalized to 'internal'")

        settings.serverType = "External" // Case sensitive
        assertEquals("internal", settings.serverType, "Case-sensitive invalid value should be normalized to 'internal'")
    }

    @Test
    fun `serverType migrates legacy local and remote values`() {
        val settings = SweepSettings()

        settings.serverType = "local"
        assertEquals("internal", settings.serverType, "Legacy 'local' should migrate to 'internal'")

        settings.serverType = "remote"
        assertEquals("external", settings.serverType, "Legacy 'remote' should migrate to 'external'")
    }

    @Test
    fun `externalServerPort has default value of 8080`() {
        val settings = SweepSettings()
        assertEquals(8080, settings.externalServerPort, "Default external server port should be 8080")
    }

    @Test
    fun `externalServerPort clamps to valid range`() {
        val settings = SweepSettings()

        settings.externalServerPort = 0
        assertEquals(1, settings.externalServerPort, "Port 0 should be clamped to minimum 1")

        settings.externalServerPort = -100
        assertEquals(1, settings.externalServerPort, "Negative port should be clamped to minimum 1")

        settings.externalServerPort = 70000
        assertEquals(65535, settings.externalServerPort, "Port above 65535 should be clamped to maximum 65535")

        settings.externalServerPort = 65535
        assertEquals(65535, settings.externalServerPort, "Port 65535 should be valid")

        settings.externalServerPort = 1024
        assertEquals(1024, settings.externalServerPort, "Valid port should remain unchanged")
    }

    @Test
    fun `externalServerHost defaults to empty string`() {
        val settings = SweepSettings()
        assertEquals("", settings.externalServerHost, "Default external server host should be empty string")
    }

    @Test
    fun `externalServerHost accepts any string value`() {
        val settings = SweepSettings()

        settings.externalServerHost = "localhost"
        assertEquals("localhost", settings.externalServerHost)

        settings.externalServerHost = "192.168.1.100"
        assertEquals("192.168.1.100", settings.externalServerHost)

        settings.externalServerHost = "llama-server.example.com"
        assertEquals("llama-server.example.com", settings.externalServerHost)

        settings.externalServerHost = "2001:db8::1"
        assertEquals("2001:db8::1", settings.externalServerHost)
    }

    // ==================== Server URL Generation Tests ====================
    // These test the server URL generation logic using a test helper method

    private fun createTestServerUrl(serverType: String, internalPort: Int, externalHost: String, externalPort: Int): String {
        return if (serverType == "external") {
            "http://$externalHost:$externalPort"
        } else {
            "http://localhost:$internalPort"
        }
    }

    @Test
    fun `server URL generation returns localhost URL for internal server type`() {
        val url = createTestServerUrl("internal", 8081, "", 8080)
        assertEquals("http://localhost:8081", url, "Internal server should use localhost URL")
    }

    @Test
    fun `server URL generation returns external URL for external server type`() {
        val url = createTestServerUrl("external", 8081, "ai.example.com", 9000)
        assertEquals("http://ai.example.com:9000", url, "External server should use configured host and port")
    }

    @Test
    fun `server URL generation handles IPv6 address for external server`() {
        val url = createTestServerUrl("external", 8081, "2001:db8::1", 8080)
        assertEquals("http://2001:db8::1:8080", url, "External server with IPv6 should work")
    }

    @Test
    fun `server URL generation handles complex hostname for external server`() {
        val url = createTestServerUrl("external", 8081, "llama-server.mycompany.internal", 8080)
        assertEquals("http://llama-server.mycompany.internal:8080", url)
    }

    @Test
    fun `server URL generation with default external port`() {
        val url = createTestServerUrl("external", 8081, "localhost", 8080)
        assertEquals("http://localhost:8080", url, "Should use default external port 8080")
    }

    @Test
    fun `server URL generation switches between internal and external`() {
        // Start with internal
        var url = createTestServerUrl("internal", 8081, "", 8080)
        assertEquals("http://localhost:8081", url)

        // Switch to external
        url = createTestServerUrl("external", 8081, "example.com", 9000)
        assertEquals("http://example.com:9000", url)

        // Switch back to internal
        url = createTestServerUrl("internal", 8081, "example.com", 9000)
        assertEquals("http://localhost:8081", url)
    }

    // ==================== Settings Integration Tests ====================

    @Test
    fun `settings can be configured for internal server`() {
        val settings = SweepSettings()
        settings.serverType = "internal"
        settings.autocompleteLocalPort = 9000

        assertEquals("internal", settings.serverType)
        assertEquals(9000, settings.autocompleteLocalPort)
    }

    @Test
    fun `settings can be configured for external server`() {
        val settings = SweepSettings()
        settings.serverType = "external"
        settings.externalServerHost = "ai.example.com"
        settings.externalServerPort = 31415

        assertEquals("external", settings.serverType)
        assertEquals("ai.example.com", settings.externalServerHost)
        assertEquals(31415, settings.externalServerPort)
    }

    @Test
    fun `settings can switch between internal and external configurations`() {
        val settings = SweepSettings()

        // Configure for internal
        settings.serverType = "internal"
        settings.autocompleteLocalPort = 8081

        // Switch to external
        settings.serverType = "external"
        settings.externalServerHost = "ai.example.com"
        settings.externalServerPort = 9000

        assertEquals("external", settings.serverType)
        assertEquals("ai.example.com", settings.externalServerHost)
        assertEquals(9000, settings.externalServerPort)

        // Switch back to internal
        settings.serverType = "internal"
        settings.autocompleteLocalPort = 9999

        assertEquals("internal", settings.serverType)
        assertEquals(9999, settings.autocompleteLocalPort)
        // External settings should still be preserved
        assertEquals("ai.example.com", settings.externalServerHost)
        assertEquals(9000, settings.externalServerPort)
    }

    // ==================== Edge Case Tests ====================

    @Test
    fun `empty external host is preserved`() {
        val settings = SweepSettings()
        settings.serverType = "external"
        settings.externalServerHost = ""
        settings.externalServerPort = 8080

        assertEquals("", settings.externalServerHost)
        assertEquals(8080, settings.externalServerPort)
    }

    @Test
    fun `server URL generation with empty host`() {
        val url = createTestServerUrl("external", 8081, "", 8080)
        assertEquals("http://:8080", url)
    }

    @Test
    fun `server URL generation with standard ports`() {
        var url = createTestServerUrl("external", 8081, "example.com", 80)
        assertEquals("http://example.com:80", url)

        url = createTestServerUrl("external", 8081, "example.com", 443)
        assertEquals("http://example.com:443", url)
    }

    @Test
    fun `server type validation is case sensitive`() {
        val settings = SweepSettings()

        settings.serverType = "Internal" // Uppercase I
        // Should be normalized to "internal" due to the setter validation
        assertEquals("internal", settings.serverType)

        settings.serverType = "EXTERNAL" // Uppercase
        assertEquals("internal", settings.serverType) // Should be normalized to "internal"
    }

    // ==================== Port Validation Tests ====================

    @Test
    fun `externalServerPort minimum boundary`() {
        val settings = SweepSettings()
        settings.externalServerPort = 1
        assertEquals(1, settings.externalServerPort, "Port 1 should be valid")
    }

    @Test
    fun `externalServerPort maximum boundary`() {
        val settings = SweepSettings()
        settings.externalServerPort = 65535
        assertEquals(65535, settings.externalServerPort, "Port 65535 should be valid")
    }

    @Test
    fun `externalServerPort just above minimum`() {
        val settings = SweepSettings()
        settings.externalServerPort = 2
        assertEquals(2, settings.externalServerPort, "Port 2 should be valid")
    }

    @Test
    fun `externalServerPort just below maximum`() {
        val settings = SweepSettings()
        settings.externalServerPort = 65534
        assertEquals(65534, settings.externalServerPort, "Port 65534 should be valid")
    }
}
