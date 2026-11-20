package chat.tabletop;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

final class Input {
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern QQ_NUMBER = Pattern.compile("[1-9][0-9]{4,10}");

    static String required(String value, int limit, String field) {
        if (value == null || value.isBlank() || value.length() > limit || value.indexOf(0) >= 0) {
            throw ApiException.invalid(field + "须填写，最多 " + limit + " 个字符");
        }
        return value.strip();
    }

    static String email(String value) {
        String normalized = required(value, 254, "邮箱").toLowerCase(Locale.ROOT);
        if (!EMAIL.matcher(normalized).matches()) throw ApiException.invalid("请输入有效邮箱");
        return normalized;
    }

    static String qqNumber(String value) {
        String normalized = value == null ? "" : value.strip();
        if (!QQ_NUMBER.matcher(normalized).matches()) {
            throw ApiException.invalid("QQ 号须为 5–11 位数字，且不能以 0 开头");
        }
        return normalized;
    }

    static String password(String value) {
        if (value == null || value.length() < 10 || value.indexOf(0) >= 0
                || value.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw ApiException.invalid("密码至少 10 个字符，最多 72 字节");
        }
        return value;
    }

    static String imageUrl(String value) {
        if (value == null || value.isBlank()) return null;
        String cleaned = required(value, 1000, "图片地址");
        try {
            URI uri = URI.create(cleaned);
            if (uri.getHost() != null && uri.getUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                return cleaned;
            }
        } catch (IllegalArgumentException ignored) {
            // Use the same validation response for malformed and unsupported URLs.
        }
        throw ApiException.invalid("图片地址须为 HTTP 或 HTTPS 链接");
    }
}
