package gr.uoa.di.madgik.statstool.repositories;

import com.fasterxml.jackson.databind.ObjectMapper;
import gr.uoa.di.madgik.statstool.config.ConfigMode;
import gr.uoa.di.madgik.statstool.config.DataSourceProperty;
import gr.uoa.di.madgik.statstool.mapping.domain.Mapping;
import gr.uoa.di.madgik.statstool.mapping.domain.MappingProfile;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Repository;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * Reads the configuration from files: a profile registry (JSON array of profiles, each naming its mapping file
 * in "file" or carrying it inline in "mappingContent") and a named-queries properties file. Paths are Spring resource locations (file:, classpath:).
 * Profiles that name the same file share that mapping, listed under the file's name without extension.
 * Files are re-read on every call, so a reload picks up changes.
 */
@Repository
@Conditional(ConfigMode.File.class)
public class FileConfigSource implements ConfigSource {

    private final String mappingsPath;
    private final String namedQueriesPath;
    private final ResourceLoader resourceLoader;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Logger log = LogManager.getLogger(this.getClass());

    public FileConfigSource(@Value("${" + ConfigMode.MAPPINGS_PATH + "}") String mappingsPath,
                            @Value("${" + ConfigMode.NAMED_QUERIES_PATH + "}") String namedQueriesPath,
                            ResourceLoader resourceLoader) {
        this.mappingsPath = mappingsPath;
        this.namedQueriesPath = namedQueriesPath;
        this.resourceLoader = resourceLoader;
        log.info("Configuration source: files (mappings: {}, named queries: {})", mappingsPath, namedQueriesPath);
    }

    @Override
    public List<MappingProfile> loadProfiles() {
        MappingProfile[] profiles;
        try (InputStream in = resourceLoader.getResource(mappingsPath).getInputStream()) {
            profiles = objectMapper.readValue(in, MappingProfile[].class);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read the profile registry '" + mappingsPath + "'", e);
        }
        for (MappingProfile p : profiles) {
            if (p.getFile() == null) {
                if (p.getMappingName() != null) {
                    throw new IllegalStateException("Profile '" + p.getName() + "' points to mapping '" +
                        p.getMappingName() + "', which only exists in the config DB; with file-based configuration " +
                        "give the mapping file in \"file\".");
                }
                if (p.getContent() == null) {
                    throw new IllegalStateException(
                        "Profile '" + p.getName() + "' has neither \"file\" nor \"mappingContent\".");
                }
                continue;
            }
            try (InputStream in = resourceLoader.getResource(p.getFile()).getInputStream()) {
                p.setContent(objectMapper.readValue(in, Mapping.class));
            } catch (Exception e) {
                throw new IllegalStateException(
                    "Cannot read mapping file '" + p.getFile() + "' of profile '" + p.getName() + "'", e);
            }
            p.setMappingName(mappingName(p.getFile()));
        }
        return List.of(profiles);
    }

    @Override
    public List<StoredMapping> loadMappings() {
        return sharedMappings().values().stream()
            .map(m -> new StoredMapping(m.name(), null, null, m.profiles()))
            .toList();
    }

    @Override
    public StoredMapping loadMapping(String name) {
        return sharedMappings().get(name);
    }

    @Override
    public Map<String, String> loadNamedQueries() {
        Properties properties = new Properties();
        try (InputStream in = resourceLoader.getResource(namedQueriesPath).getInputStream()) {
            properties.load(in);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read the named queries file '" + namedQueriesPath + "'", e);
        }
        Map<String, String> sorted = new TreeMap<>();
        properties.stringPropertyNames().forEach(name -> sorted.put(name, properties.getProperty(name)));
        return new LinkedHashMap<>(sorted);
    }

    @Override
    public List<DataSourceProperty> loadDatasources() {
        return List.of();
    }

    /** Shared mappings by name, in registry order, each with its content and the profiles using it. */
    private Map<String, StoredMapping> sharedMappings() {
        Map<String, StoredMapping> byName = new LinkedHashMap<>();
        for (MappingProfile p : loadProfiles()) {
            if (p.getMappingName() == null) {
                continue;
            }
            StoredMapping m = byName.computeIfAbsent(p.getMappingName(),
                name -> new StoredMapping(name, null, p.getContent(), new ArrayList<>()));
            m.profiles().add(p.getName());
        }
        return byName;
    }

    /** The file name without directories and extension, e.g. "file:/config/elastic.json" → "elastic". */
    static String mappingName(String location) {
        String name = location.substring(Math.max(location.lastIndexOf('/'), location.lastIndexOf(':')) + 1);
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
