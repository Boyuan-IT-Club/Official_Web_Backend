package club.boyuan.official.domain.recruitment.feishu;

import org.springframework.util.StringUtils;

public final class LocationKey {
    public static final String FALLBACK_LOCATION = "未指定地点";

    private LocationKey() {}

    public static String normalize(String location) {
        return StringUtils.hasText(location) ? location.trim() : FALLBACK_LOCATION;
    }
}
