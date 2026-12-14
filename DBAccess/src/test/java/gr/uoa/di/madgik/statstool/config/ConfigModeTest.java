package gr.uoa.di.madgik.statstool.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class ConfigModeTest {

    @Test
    void bothPathsSelectFiles() {
        MockEnvironment env = new MockEnvironment()
            .withProperty(ConfigMode.MAPPINGS_PATH, "file:/config/mappings.json")
            .withProperty(ConfigMode.NAMED_QUERIES_PATH, "file:/config/namedqueries.properties");
        assertTrue(ConfigMode.isFileMode(env));
    }

    @Test
    void noPathsSelectTheDatabase() {
        assertFalse(ConfigMode.isFileMode(new MockEnvironment()));
    }

    @Test
    void onePathAloneFailsNamingTheOther() {
        MockEnvironment env = new MockEnvironment()
            .withProperty(ConfigMode.MAPPINGS_PATH, "file:/config/mappings.json");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> ConfigMode.isFileMode(env));
        assertTrue(e.getMessage().contains("'" + ConfigMode.NAMED_QUERIES_PATH + "' is not"), e.getMessage());
    }
}
