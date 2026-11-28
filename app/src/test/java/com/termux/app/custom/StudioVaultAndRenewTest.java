package com.termux.app.custom;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class StudioVaultAndRenewTest {

    @Test
    public void renewProtocolParsesAllTargetsAndDistinguishesMassRenewalCaps() {
        assertEquals(StudioRenewProtocol.Target.SESSION, StudioRenewProtocol.parseTarget("session"));
        assertEquals(StudioRenewProtocol.Target.SESSION, StudioRenewProtocol.parseTarget("SESSION"));
        assertEquals(StudioRenewProtocol.Target.DEBIAN, StudioRenewProtocol.parseTarget("debian"));
        assertEquals(StudioRenewProtocol.Target.UBUNTU, StudioRenewProtocol.parseTarget("ubuntu"));
        assertEquals(StudioRenewProtocol.Target.ALPINE, StudioRenewProtocol.parseTarget("alpine"));
        assertEquals(StudioRenewProtocol.Target.AI, StudioRenewProtocol.parseTarget("ai"));
        assertEquals(StudioRenewProtocol.Target.FILESYSTEM, StudioRenewProtocol.parseTarget("filesystem"));
        assertEquals(StudioRenewProtocol.Target.FILESYSTEM, StudioRenewProtocol.parseTarget("fs"));
        assertEquals(StudioRenewProtocol.Target.SETTINGS, StudioRenewProtocol.parseTarget("settings"));

        // Lowercase "termux" renews Termux shell only; EXACT ALL-CAPS "TERMUX" triggers Mass Renewal
        assertEquals(StudioRenewProtocol.Target.TERMUX, StudioRenewProtocol.parseTarget("termux"));
        assertEquals(StudioRenewProtocol.Target.TERMUX, StudioRenewProtocol.parseTarget("Termux"));
        assertEquals(StudioRenewProtocol.Target.MASS_TERMUX, StudioRenewProtocol.parseTarget("TERMUX"));

        assertNull(StudioRenewProtocol.parseTarget(""));
        assertNull(StudioRenewProtocol.parseTarget("   "));
        assertNull(StudioRenewProtocol.parseTarget("unknown_target"));
        assertTrue(StudioRenewProtocol.usageText().contains("TERMUX"));
    }

    @Test
    public void vaultEntryTypesMapToExpectedFoldersAndIcons() {
        assertEquals(NativeSecretSafeStore.FOLDER_PASSWORDS, NativeSecretSafeStore.EntryType.PASSWORD.defaultFolder());
        assertEquals(NativeSecretSafeStore.FOLDER_PINS, NativeSecretSafeStore.EntryType.PIN.defaultFolder());
        assertEquals(NativeSecretSafeStore.FOLDER_KEYS, NativeSecretSafeStore.EntryType.KEY.defaultFolder());
        assertEquals(NativeSecretSafeStore.FOLDER_API_KEYS, NativeSecretSafeStore.EntryType.API_KEY.defaultFolder());
        assertEquals(NativeSecretSafeStore.FOLDER_SCRIPTS, NativeSecretSafeStore.EntryType.SCRIPT.defaultFolder());
        assertEquals(NativeSecretSafeStore.FOLDER_FILES, NativeSecretSafeStore.EntryType.FILE.defaultFolder());

        assertEquals(NativeSecretSafeStore.EntryType.API_KEY, NativeSecretSafeStore.EntryType.fromString("API_KEY"));
        assertEquals(NativeSecretSafeStore.EntryType.SCRIPT, NativeSecretSafeStore.EntryType.fromString("script"));
        assertEquals(NativeSecretSafeStore.EntryType.KEY, NativeSecretSafeStore.EntryType.fromString("nonexistent"));

        assertEquals(StudioVaultIcons.Kind.API_KEY, StudioVaultIcons.forEntryType(NativeSecretSafeStore.EntryType.API_KEY));
        assertEquals(StudioVaultIcons.Kind.SCRIPT, StudioVaultIcons.forEntryType(NativeSecretSafeStore.EntryType.SCRIPT));
        assertEquals(StudioVaultIcons.Kind.FILE, StudioVaultIcons.forEntryType(NativeSecretSafeStore.EntryType.FILE));
        assertEquals(StudioVaultIcons.Kind.PIN, StudioVaultIcons.forFolder(NativeSecretSafeStore.FOLDER_PINS));
    }

    @Test
    public void safeEntryDisplayPathAndCustomPinFlagsWork() {
        NativeSecretSafeStore.SafeEntry scriptEntry = new NativeSecretSafeStore.SafeEntry(
            "id-1", NativeSecretSafeStore.EntryType.SCRIPT, "deploy.sh", "#!/bin/sh\necho hi",
            "/data/data/com.termux/files/home/deploy.sh", "abcd1234", 123456L,
            NativeSecretSafeStore.FOLDER_SCRIPTS, "~/deploy.sh", "text/x-shellscript",
            false, false, "hashval", "saltval", "PBKDF2WithHmacSHA512");

        assertEquals("~/deploy.sh", scriptEntry.getDisplayPath());
        assertTrue(scriptEntry.hasCustomPin());
        assertArrayEquals("#!/bin/sh\necho hi".getBytes(StandardCharsets.UTF_8),
            NativeSecretSafeStore.decodeEntryBytes(scriptEntry));

        NativeSecretSafeStore.SafeEntry apiEntry = new NativeSecretSafeStore.SafeEntry(
            "id-2", NativeSecretSafeStore.EntryType.API_KEY, "OpenAI", "sk-test-123",
            "api:openai", "ef01", 123456L);

        assertEquals("vault://API Keys/OpenAI", apiEntry.getDisplayPath());
        assertFalse(apiEntry.hasCustomPin());
        assertNotNull(NativeSecretSafeStore.sha256Short("secret-value"));
        assertEquals(24, NativeSecretSafeStore.sha256Short("secret-value").length());
    }
}
