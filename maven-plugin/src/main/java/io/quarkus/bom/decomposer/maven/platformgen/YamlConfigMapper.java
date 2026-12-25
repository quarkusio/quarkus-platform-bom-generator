package io.quarkus.bom.decomposer.maven.platformgen;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Creates Jackson 2 YAML mappers for the configuration files the platform generator reads and writes
 * as JSON node trees.
 * <p>
 * The mappers are configured the way {@code io.quarkus.registry.catalog.CatalogMapperHelper.initMapper()}
 * used to configure them before Quarkus 4, in which {@code CatalogMapperHelper} was ported to Jackson 3
 * and cannot initialize Jackson 2 mappers anymore. The {@code ArtifactCoords} mix-in is not registered,
 * since it is not relevant for node trees.
 */
final class YamlConfigMapper {

    static ObjectMapper newMapper() {
        final ObjectMapper mapper = new ObjectMapper(new YAMLFactory());
        mapper.enable(SerializationFeature.INDENT_OUTPUT);
        mapper.enable(JsonParser.Feature.ALLOW_COMMENTS);
        mapper.enable(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY);
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.KEBAB_CASE);
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        mapper.enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY);
        mapper.configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        mapper.setLocale(Locale.US);
        mapper.setTimeZone(TimeZone.getTimeZone("UTC"));
        return mapper;
    }

    private YamlConfigMapper() {
    }
}
