package gr.uoa.di.madgik.statstool.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConfigModeTest {

    private static MockEnvironment withPaths() {
        return new MockEnvironment()
            .withProperty(ConfigMode.MAPPINGS_PATH, "file:/config/mappings.json")
            .withProperty(ConfigMode.NAMED_QUERIES_PATH, "file:/config/namedqueries.properties");
    }

    @Test
    void defaultsToTheDatabase() {
        assertFalse(ConfigMode.isFileMode(new MockEnvironment()));
    }

    @Test
    void fileSourceWithBothPathsSelectsFiles() {
        assertTrue(ConfigMode.isFileMode(withPaths().withProperty(ConfigMode.SOURCE, "file")));
        assertTrue(ConfigMode.isFileMode(withPaths().withProperty(ConfigMode.SOURCE, " FILE ")));
    }

    @Test
    void fileSourceWithAMissingPathFailsNamingIt() {
        MockEnvironment env = new MockEnvironment()
            .withProperty(ConfigMode.SOURCE, "file")
            .withProperty(ConfigMode.MAPPINGS_PATH, "file:/config/mappings.json");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> ConfigMode.isFileMode(env));
        assertTrue(e.getMessage().contains("'" + ConfigMode.NAMED_QUERIES_PATH + "' is not set"), e.getMessage());
    }

    @Test
    void unknownSourceFails() {
        MockEnvironment env = new MockEnvironment().withProperty(ConfigMode.SOURCE, "files");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> ConfigMode.isFileMode(env));
        assertTrue(e.getMessage().contains("'files'"), e.getMessage());
    }

    @Test
    void pathsWithoutFileSourceAreIgnoredAndReported() {
        MockEnvironment env = withPaths();
        assertFalse(ConfigMode.isFileMode(env));
        assertEquals(List.of(ConfigMode.MAPPINGS_PATH, ConfigMode.NAMED_QUERIES_PATH), ConfigMode.ignoredPathKeys(env));
        assertEquals(List.of(), ConfigMode.ignoredPathKeys(withPaths().withProperty(ConfigMode.SOURCE, "file")));
    }
}
