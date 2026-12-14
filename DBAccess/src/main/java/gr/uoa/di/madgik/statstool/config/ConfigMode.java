package gr.uoa.di.madgik.statstool.config;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.stream.Stream;

/**
 * Selects where mapping profiles and named queries are read from: statstool.config.source is "db" (the default,
 * the config-db datasource) or "file" (the profile registry and named-queries file, both paths required).
 */
public final class ConfigMode {

    public static final String SOURCE = "statstool.config.source";
    public static final String MAPPINGS_PATH = "statstool.mappings.file.path";
    public static final String NAMED_QUERIES_PATH = "statstool.namedqueries.path";

    private ConfigMode() {}

    public static boolean isFileMode(Environment env) {
        String source = env.getProperty(SOURCE, "db").trim().toLowerCase();
        switch (source) {
            case "db":
                return false;
            case "file":
                for (String key : List.of(MAPPINGS_PATH, NAMED_QUERIES_PATH)) {
                    if (!StringUtils.hasText(env.getProperty(key))) {
                        throw new IllegalStateException(
                            "'" + SOURCE + "' is 'file' but '" + key + "' is not set. Set both '" + MAPPINGS_PATH +
                            "' and '" + NAMED_QUERIES_PATH + "'.");
                    }
                }
                return true;
            default:
                throw new IllegalStateException(
                    "'" + SOURCE + "' must be 'file' or 'db', got '" + env.getProperty(SOURCE) + "'.");
        }
    }

    /** The file path keys that are set but unused because the configuration is read from the database. */
    public static List<String> ignoredPathKeys(Environment env) {
        if (isFileMode(env)) {
            return List.of();
        }
        return Stream.of(MAPPINGS_PATH, NAMED_QUERIES_PATH)
            .filter(key -> StringUtils.hasText(env.getProperty(key)))
            .toList();
    }

    /** Matches when the configuration is read from files. */
    public static class File implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isFileMode(context.getEnvironment());
        }
    }

    /** Matches when the configuration is read from the config-db datasource. */
    public static class Database implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !isFileMode(context.getEnvironment());
        }
    }
}
