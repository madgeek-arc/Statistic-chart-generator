package gr.uoa.di.madgik.statstool.repositories;

import gr.uoa.di.madgik.statstool.mapping.domain.MappingProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FileConfigSourceTest {

    private static final String MAPPING =
        "{\"entities\":[{\"name\":\"result\",\"from\":\"result\",\"key\":\"id\",\"fields\":[],\"relations\":[]}],\"relations\":[]}";

    @TempDir
    Path dir;

    private FileConfigSource source(String registry, String queries) throws Exception {
        Files.writeString(dir.resolve("mappings.json"), registry);
        Files.writeString(dir.resolve("namedqueries.properties"), queries);
        return new FileConfigSource("file:" + dir.resolve("mappings.json"),
            "file:" + dir.resolve("namedqueries.properties"), new DefaultResourceLoader());
    }

    private String profile(String name, String file) {
        return "{\"name\":\"" + name + "\",\"primary\":false,\"hidden\":false,\"file\":\"file:" + dir.resolve(file) + "\"}";
    }

    @Test
    void loadsProfilesWithTheirMappingFiles() throws Exception {
        Files.writeString(dir.resolve("elastic.json"), MAPPING);
        FileConfigSource source = source("[" + profile("elastic", "elastic.json") + "]", "");

        List<MappingProfile> profiles = source.loadProfiles();

        assertEquals(1, profiles.size());
        assertEquals("elastic", profiles.get(0).getMappingName());
        assertEquals("result", profiles.get(0).getContent().getEntities().get(0).getName());
    }

    @Test
    void profilesNamingTheSameFileShareOneMapping() throws Exception {
        Files.writeString(dir.resolve("indicators.json"), MAPPING);
        FileConfigSource source = source(
            "[" + profile("a", "indicators.json") + "," + profile("b", "indicators.json") + "]", "");

        List<ConfigSource.StoredMapping> mappings = source.loadMappings();

        assertEquals(1, mappings.size());
        assertEquals("indicators", mappings.get(0).name());
        assertEquals(List.of("a", "b"), mappings.get(0).profiles());
        assertNotNull(source.loadMapping("indicators").content());
        assertNull(source.loadMapping("missing"));
    }

    @Test
    void missingMappingFileNamesTheFileAndProfile() throws Exception {
        FileConfigSource source = source("[" + profile("elastic", "absent.json") + "]", "");

        IllegalStateException e = assertThrows(IllegalStateException.class, source::loadProfiles);

        assertTrue(e.getMessage().contains("absent.json"), e.getMessage());
        assertTrue(e.getMessage().contains("'elastic'"), e.getMessage());
    }

    @Test
    void profilePointingToADatabaseMappingFails() throws Exception {
        FileConfigSource source = source("[{\"name\":\"gr_monitor\",\"mapping\":\"monitor\"}]", "");

        IllegalStateException e = assertThrows(IllegalStateException.class, source::loadProfiles);

        assertTrue(e.getMessage().contains("'gr_monitor'"), e.getMessage());
        assertTrue(e.getMessage().contains("'monitor'"), e.getMessage());
    }

    @Test
    void profileWithoutAnyMappingFails() throws Exception {
        FileConfigSource source = source("[{\"name\":\"empty\"}]", "");

        IllegalStateException e = assertThrows(IllegalStateException.class, source::loadProfiles);

        assertTrue(e.getMessage().contains("'empty'"), e.getMessage());
    }

    @Test
    void profileWithInlineMappingLoads() throws Exception {
        FileConfigSource source = source("[{\"name\":\"inline\",\"mappingContent\":" + MAPPING + "}]", "");

        MappingProfile p = source.loadProfiles().get(0);

        assertNull(p.getMappingName());
        assertEquals("result", p.getContent().getEntities().get(0).getName());
    }

    @Test
    void namedQueriesAreSortedAndPlaceholdersResolve() throws Exception {
        FileConfigSource source = source("[]", "z.q=select ${countries}\ncountries='GR','FR'\n");

        Map<String, String> queries = source.loadNamedQueries();
        assertEquals(List.of("countries", "z.q"), List.copyOf(queries.keySet()));

        NamedQueryRepository repo = new NamedQueryRepository();
        repo.configSource = source;
        repo.reload();
        assertEquals("select 'GR','FR'", repo.getQuery("z.q"));
    }

    @Test
    void definesNoDatasources() throws Exception {
        assertTrue(source("[]", "").loadDatasources().isEmpty());
    }

    @Test
    void mappingNameIsTheFileStem() {
        assertEquals("elastic", FileConfigSource.mappingName("file:/usr/local/app/config/elastic.json"));
        assertEquals("indicators", FileConfigSource.mappingName("classpath:indicators.json"));
    }
}
