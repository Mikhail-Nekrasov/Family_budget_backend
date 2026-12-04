package fi.haagahelia.accounting.model;

import java.util.Map;
import java.util.TreeMap;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.type.TypeReference;

@Converter
public class GroupCategoryNamesConverter implements AttributeConverter<Map<String, String>, String> {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @Override public String convertToDatabaseColumn(Map<String, String> value) {
        return value == null ? null : JSON.writeValueAsString(new TreeMap<>(value));
    }
    @Override public Map<String, String> convertToEntityAttribute(String value) {
        return value == null ? null : JSON.readValue(value, new TypeReference<Map<String, String>>() {});
    }
}
