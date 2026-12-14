package gr.uoa.di.madgik.statstool.config;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

/**
 * Selects where mapping profiles and named queries are read from. Setting both file paths selects files;
 * setting neither selects the config-db database; setting only one is a configuration error.
 */
public final class ConfigMode {

    public static final String MAPPINGS_PATH = "statstool.mappings.file.path";
    public static final String NAMED_QUERIES_PATH = "statstool.namedqueries.path";

    private ConfigMode() {}

    public static boolean isFileMode(Environment env) {
        boolean mappings = StringUtils.hasText(env.getProperty(MAPPINGS_PATH));
        boolean queries = StringUtils.hasText(env.getProperty(NAMED_QUERIES_PATH));
        if (mappings != queries) {
            String missing = mappings ? NAMED_QUERIES_PATH : MAPPINGS_PATH;
            String present = mappings ? MAPPINGS_PATH : NAMED_QUERIES_PATH;
            throw new IllegalStateException(
                "'" + present + "' is set but '" + missing + "' is not. Set both to read the configuration " +
                "from files, or neither to read it from the config-db datasource.");
        }
        return mappings;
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
