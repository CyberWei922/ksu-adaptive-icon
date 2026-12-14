package io.ksu.iconfix;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Runtime configuration loaded from /data/adb/ksu_adaptive_icon/config.json.
 * Zero external JSON library dependency so it runs identically on Android DEX and JVM tests.
 */
public final class Config {
    public enum Mode {
        AUTO,
        EXCLUDE,
        FORCE_AUTO,
        FORCE_FULL_BLEED,
        FORCE_WHITE_PLATE;

        public static Mode parse(String s) {
            if (s == null) return AUTO;
            switch (s.trim().toLowerCase()) {
                case "exclude": return EXCLUDE;
                case "force":
                case "force_auto": return FORCE_AUTO;
                case "force_full_bleed": return FORCE_FULL_BLEED;
                case "force_white_plate": return FORCE_WHITE_PLATE;
                default: return AUTO;
            }
        }
    }

    public static final class AppOverride {
        public final Mode mode;
        public final float scale;

        public AppOverride(Mode mode, float scale) {
            this.mode = mode == null ? Mode.AUTO : mode;
            this.scale = clampScale(scale);
        }
    }

    public final boolean enabled;
    public final boolean enableFullBleed;
    public final boolean enableWhitePlate;
    public final boolean enableFakeAdaptiveFix;
    public final boolean enableAdaptiveBg;
    public final float defaultFullBleedScale;
    public final float defaultWhitePlateScale;
    public final Map<String, AppOverride> overrides;
    public final int configHash;

    public Config(
            boolean enabled,
            boolean enableFullBleed,
            boolean enableWhitePlate,
            boolean enableFakeAdaptiveFix,
            boolean enableAdaptiveBg,
            float defaultFullBleedScale,
            float defaultWhitePlateScale,
            Map<String, AppOverride> overrides,
            int configHash) {
        this.enabled = enabled;
        this.enableFullBleed = enableFullBleed;
        this.enableWhitePlate = enableWhitePlate;
        this.enableFakeAdaptiveFix = enableFakeAdaptiveFix;
        this.enableAdaptiveBg = enableAdaptiveBg;
        this.defaultFullBleedScale = clampScale(defaultFullBleedScale);
        this.defaultWhitePlateScale = clampScale(defaultWhitePlateScale);
        this.overrides = overrides == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new HashMap<>(overrides));
        this.configHash = configHash;
    }

    public static Config defaults() {
        return new Config(true, true, true, true, true, 1.0f, 1.0f, Collections.emptyMap(), 0);
    }

    public AppOverride getOverride(String packageName) {
        if (packageName == null) return null;
        return overrides.get(packageName);
    }

    public static float clampScale(float s) {
        if (Float.isNaN(s) || Float.isInfinite(s) || s <= 0f) return 1.0f;
        return Math.max(0.65f, Math.min(1.30f, s));
    }

    /**
     * Minimal, fault-tolerant JSON parser for config.json.
     */
    public static Config fromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return defaults();
        }
        try {
            Object parsed = new MiniJson(json).parseValue();
            if (!(parsed instanceof Map<?, ?>)) {
                return defaults();
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> root = (Map<String, Object>) parsed;
            boolean enabled = asBool(root.get("enabled"), true);
            boolean enableFullBleed = asBool(root.get("enableFullBleed"), true);
            boolean enableWhitePlate = asBool(root.get("enableWhitePlate"), true);
            boolean enableFakeAdaptiveFix = asBool(root.get("enableFakeAdaptiveFix"), true);
            boolean enableAdaptiveBg = asBool(root.get("enableAdaptiveBg"), true);
            float fbScale = asFloat(root.get("defaultFullBleedScale"), 1.0f);
            float wpScale = asFloat(root.get("defaultWhitePlateScale"), 1.0f);

            Map<String, AppOverride> overrides = new HashMap<>();
            Object ovObj = root.get("overrides");
            if (ovObj instanceof Map<?, ?>) {
                @SuppressWarnings("unchecked")
                Map<String, Object> ovMap = (Map<String, Object>) ovObj;
                for (Map.Entry<String, Object> entry : ovMap.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?>) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> item = (Map<String, Object>) entry.getValue();
                        Mode mode = Mode.parse(asString(item.get("mode"), "auto"));
                        float scale = asFloat(item.get("scale"), 1.0f);
                        overrides.put(entry.getKey(), new AppOverride(mode, scale));
                    }
                }
            }
            return new Config(
                    enabled,
                    enableFullBleed,
                    enableWhitePlate,
                    enableFakeAdaptiveFix,
                    enableAdaptiveBg,
                    fbScale,
                    wpScale,
                    overrides,
                    json.hashCode());
        } catch (Throwable t) {
            return defaults();
        }
    }

    private static boolean asBool(Object v, boolean def) {
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return def;
    }

    private static float asFloat(Object v, float def) {
        if (v instanceof Number) return ((Number) v).floatValue();
        if (v instanceof String) {
            try { return Float.parseFloat((String) v); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static String asString(Object v, String def) {
        return v instanceof String ? (String) v : def;
    }

    private static final class MiniJson {
        private final String s;
        private int i;

        MiniJson(String s) { this.s = s; }

        Object parseValue() {
            skipWs();
            if (i >= s.length()) return null;
            char c = s.charAt(i);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' && s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (c == 'f' && s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (c == 'n' && s.startsWith("null", i)) { i += 4; return null; }
            return parseNumber();
        }

        private Map<String, Object> parseObject() {
            Map<String, Object> map = new HashMap<>();
            i++; // '{'
            skipWs();
            if (i < s.length() && s.charAt(i) == '}') { i++; return map; }
            while (i < s.length()) {
                skipWs();
                String key = parseString();
                skipWs();
                if (i < s.length() && s.charAt(i) == ':') i++;
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == '}') { i++; break; }
                break;
            }
            return map;
        }

        private java.util.List<Object> parseArray() {
            java.util.List<Object> list = new java.util.ArrayList<>();
            i++; // '['
            skipWs();
            if (i < s.length() && s.charAt(i) == ']') { i++; return list; }
            while (i < s.length()) {
                list.add(parseValue());
                skipWs();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == ']') { i++; break; }
                break;
            }
            return list;
        }

        private String parseString() {
            if (i >= s.length() || s.charAt(i) != '"') return "";
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') break;
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (i + 4 <= s.length()) {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            }
                            break;
                        default: sb.append(e); break;
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private Number parseNumber() {
            int start = i;
            while (i < s.length()) {
                char c = s.charAt(i);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                    i++;
                } else {
                    break;
                }
            }
            String num = s.substring(start, i);
            try {
                if (num.contains(".") || num.contains("e") || num.contains("E")) {
                    return Double.parseDouble(num);
                }
                return Long.parseLong(num);
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        private void skipWs() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i++;
                else break;
            }
        }
    }
}
