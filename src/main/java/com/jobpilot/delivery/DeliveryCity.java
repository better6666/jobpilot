package com.jobpilot.delivery;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** 搜索用平台城市码，投递前核对岗位上显示的城市名。 */
public record DeliveryCity(String name, String code) {
    private static final DeliveryCity NATIONWIDE = new DeliveryCity("", null);

    static List<DeliveryCity> resolve(PlatformConfig config, PlatformOptions options,
                                      Function<String, String> cityCode) {
        List<String> selections = config.getCities() == null
                ? List.of(Objects.toString(config.getCity(), "")) : config.getCities();
        Map<String, DeliveryCity> resolved = new LinkedHashMap<>();
        for (String raw : selections) {
            String value = Objects.toString(raw, "").strip();
            if (unrestricted(value)) continue;
            PlatformOptions.Option option = options.cities().stream()
                    .filter(item -> value.equals(item.getCode()) || sameCity(value, item.getName()))
                    .findFirst().orElse(null);
            String name = option == null ? value : option.getName();
            if (unrestricted(name)) continue;
            String code = cityCode.apply(name);
            if (code == null || code.isBlank() || (option == null && !name.matches(".*\\p{IsHan}.*"))) {
                throw new IllegalArgumentException("城市「" + value + "」无法识别，请重新选择城市");
            }
            resolved.putIfAbsent(normalize(name), new DeliveryCity(name, code));
        }
        return resolved.isEmpty() ? List.of(NATIONWIDE) : List.copyOf(resolved.values());
    }

    static String reject(List<DeliveryCity> cities, String jobCity) {
        if (cities.getFirst().name().isEmpty()) return null;
        if (jobCity == null || jobCity.isBlank() || unrestricted(jobCity.strip())) {
            return "岗位城市未确认";
        }
        return cities.stream().anyMatch(city -> sameCity(city.name(), jobCity))
                ? null : "城市不符（" + jobCity + "）";
    }

    private static boolean unrestricted(String value) {
        return value.isEmpty() || "不限".equals(value) || "全国".equals(value) || "0".equals(value);
    }

    private static boolean sameCity(String left, String right) {
        return normalize(left).equals(normalize(right));
    }

    private static String normalize(String value) {
        String city = Objects.toString(value, "").strip();
        return city.endsWith("市") ? city.substring(0, city.length() - 1) : city;
    }
}
