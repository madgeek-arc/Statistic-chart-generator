package gr.uoa.di.madgik.statstool.repositories;

import gr.uoa.di.madgik.statstool.config.DataSourceProperty;
import gr.uoa.di.madgik.statstool.mapping.domain.Mapping;
import gr.uoa.di.madgik.statstool.mapping.domain.MappingProfile;

import java.util.List;
import java.util.Map;

/** Read access to the dynamic configuration: mapping profiles, shared mappings, named queries, datasources. */
public interface ConfigSource {

    /** A shared mapping and the profiles that point to it. content is null in listings. */
    record StoredMapping(String name, String description, Mapping content, List<String> profiles) {}

    /** Profiles with their effective mapping set as content. */
    List<MappingProfile> loadProfiles();

    List<StoredMapping> loadMappings();

    /** Returns the mapping, or null if there is none with this name. */
    StoredMapping loadMapping(String name);

    /** Named queries as name → query text, ordered by name. */
    Map<String, String> loadNamedQueries();

    /** Datasources defined in the configuration store, in addition to the YAML ones. */
    List<DataSourceProperty> loadDatasources();
}
